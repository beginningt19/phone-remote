package com.phoneremote.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import kotlin.math.max
import kotlin.math.min

/**
 * Runs on the phone being shared. Captures the screen (after the person on this
 * phone accepts Android's "Start recording or casting?" prompt), waits for a
 * controller that knows the ID + PIN, and streams the screen to it.
 */
class ShareService : Service(), Mailbox.Listener {

    companion object {
        const val ACTION_START = "com.phoneremote.app.START"
        const val ACTION_STOP = "com.phoneremote.app.STOP"
        const val EXTRA_DATA = "projection_data"
        private const val CHANNEL = "sharing"
        private const val NOTIF_ID = 7
        private const val TAG = "ShareService"

        @Volatile var running = false; private set
        @Volatile var status = ""; private set
        @Volatile var pin = ""; private set
        @Volatile var captureW = 0; private set
        @Volatile var captureH = 0; private set

        /** Connection steps, shown on the Share screen for troubleshooting. */
        val log = DiagLog()

        /** Set by ShareActivity while it is on screen. Always called on the main thread. */
        var uiListener: (() -> Unit)? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var server = Prefs.DEFAULT_SERVER
    private var capturer: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var sessionBox: Mailbox? = null
    private var presenceBox: Mailbox? = null
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var viewerReply: String? = null
    private var viewerName = "the other phone"
    private var offerSent = false
    private var linked = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopEverything()
            ACTION_START -> {
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }
                if (!goForeground() || data == null) {
                    stopEverything()
                } else if (!running) {
                    startSharing(data)
                }
            }
            else -> if (!running) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun goForeground(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW)
        )
        return try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification("Starting…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            note("Could not start the sharing service: ${e.message}")
            false
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, ShareActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Phone Remote is sharing this screen")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop sharing", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun note(s: String) {
        log.add(s)
        uiListener?.invoke()
    }

    private fun setStatus(s: String) {
        status = s
        if (running) {
            val id = Prefs.pretty(Prefs.myId(this))
            val line = "ID $id · PIN $pin\n$s"
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(line))
        }
        uiListener?.invoke()
    }

    // ---------------------------------------------------------------- capture

    private fun startSharing(data: Intent) {
        stopping = false
        log.clear()
        try {
            Rtc.init(this)
            val (w, h) = captureSize()
            captureW = w
            captureH = h
            val stHelper = SurfaceTextureHelper.create("ScreenCapture", Rtc.egl.eglBaseContext)
            val cap = ScreenCapturerAndroid(data, object : MediaProjection.Callback() {
                override fun onStop() {
                    // The person tapped "Stop" in the status bar, or Android ended the capture.
                    main.post {
                        note("Android stopped the screen capture")
                        stopEverything()
                    }
                }
            })
            val src = Rtc.factory.createVideoSource(true)
            cap.initialize(stHelper, applicationContext, src.capturerObserver)
            cap.startCapture(w, h, 30)
            helper = stHelper
            capturer = cap
            source = src
            track = Rtc.factory.createVideoTrack("screen0", src)
            note("Screen capture started (${w}x$h)")
        } catch (e: Exception) {
            Log.e(TAG, "capture failed", e)
            note("Screen capture failed: ${e.message}")
            status = "Couldn't start screen capture: ${e.message}"
            uiListener?.invoke()
            stopEverything()
            return
        }
        pin = Prefs.newPin()
        running = true
        server = Prefs.server(this)
        val id = Prefs.myId(this)
        sessionBox = Mailbox(server, Topics.session(id, pin), this).also { it.connect() }
        presenceBox = Mailbox(server, Topics.presence(id), this).also { it.connect() }
        setStatus("Connecting to the internet…")
    }

    /** Portrait size of the video, about 720 px wide, multiples of 16 for the encoder. */
    private fun captureSize(): Pair<Int, Int> {
        val dm = getSystemService(DisplayManager::class.java)
        val p = Point()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        val short = max(1, min(p.x, p.y))
        val long = max(p.x, p.y)
        val w = (min(720, short) / 16) * 16
        val h = ((long.toLong() * w / short).toInt() / 16) * 16
        return Pair(max(w, 16), max(h, 16))
    }

    // ---------------------------------------------------------------- mailbox

    override fun onOpen(box: Mailbox) {
        if (box === sessionBox) {
            note("Online — ready for the other phone")
            if (pc == null) setStatus("Waiting for the other phone to connect…")
        }
    }

    override fun onProblem(box: Mailbox, message: String) {
        note(message)
        if (pc == null && box === sessionBox) setStatus(message)
    }

    override fun onMessage(box: Mailbox, msg: JSONObject) {
        val from = msg.optString("from")
        if (!Topics.valid(from)) return
        val k = msg.optString("k")
        if (box === presenceBox) {
            if (k == "ping" && from != viewerReply) {
                note("Someone tried this ID with a different PIN")
                Mailbox.post(server, from, JSONObject().put("k", "pong"))
            }
            return
        }
        if (box !== sessionBox) return
        when (k) {
            "hello" -> onHello(from, msg)
            "answer" -> if (from == viewerReply) onAnswer(msg)
            "bye" -> if (from == viewerReply) {
                note("The other phone disconnected")
                endViewer()
                setStatus("The other phone disconnected. Waiting for a new connection…")
            }
        }
    }

    private fun onHello(from: String, msg: JSONObject) {
        val name = msg.optString("name").ifBlank { "the other phone" }
        val current = viewerReply
        if (current != null && current != from && linked) {
            note("Refused $name — already connected to another phone")
            Mailbox.post(
                server, from,
                JSONObject().put("k", "reject").put("reason", "That phone is already being controlled by another phone.")
            )
            return
        }
        note("Request from $name")
        endViewer()
        viewerReply = from
        viewerName = name
        startPeer(from)
    }

    // ----------------------------------------------------------------- WebRTC

    private fun startPeer(reply: String) {
        val t = track ?: return
        linked = false
        offerSent = false
        val conn = Rtc.factory.createPeerConnection(Rtc.config(this, null), object : PcObserver() {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    main.post { if (viewerReply == reply) sendOffer() }
                }
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                main.post { if (viewerReply == reply) onIceState(state) }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                main.post {
                    if (viewerReply == reply) {
                        note("Link: $newState")
                        if (newState == PeerConnection.PeerConnectionState.CONNECTED) onLinked()
                    }
                }
            }
        })
        if (conn == null) {
            note("Couldn't create the connection")
            setStatus("Couldn't create the connection.")
            return
        }
        pc = conn
        conn.addTrack(t, listOf("screen"))
        val channel = conn.createDataChannel("control", DataChannel.Init().apply { ordered = true })
        dc = channel
        channel?.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                val st = try {
                    channel.state()
                } catch (_: Exception) {
                    null
                }
                main.post {
                    if (pc === conn) {
                        note("Control channel: $st")
                        if (st == DataChannel.State.OPEN) onLinked()
                    }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                val text = buffer?.text() ?: return
                main.post { if (pc === conn) onControl(text) }
            }
        })
        conn.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                val d = desc ?: return
                main.post {
                    if (pc !== conn) return@post
                    conn.setLocalDescription(object : SdpAdapter() {
                        override fun onSetSuccess() {
                            main.post {
                                if (pc === conn) {
                                    note("Collecting network paths…")
                                    main.postDelayed({ if (pc === conn) sendOffer() }, 2500)
                                }
                            }
                        }

                        override fun onSetFailure(error: String?) {
                            main.post { note("Couldn't prepare the offer: $error") }
                        }
                    }, d)
                }
            }

            override fun onCreateFailure(error: String?) {
                main.post { note("Couldn't create the offer: $error") }
            }
        }, MediaConstraints())
        setStatus("Connecting to $viewerName…")
    }

    private fun sendOffer() {
        val conn = pc ?: return
        val reply = viewerReply ?: return
        if (offerSent) return
        val d = conn.localDescription ?: return
        offerSent = true
        note("My paths: ${Sdp.paths(d.description)}")
        val msg = JSONObject()
            .put("k", "offer")
            .put("z", Sdp.pack(d.description))
            .put("ice", Rtc.ownTurn(this))
        Mailbox.post(server, reply, msg) { ok ->
            main.post { note(if (ok) "Offer sent to the other phone" else "Offer could NOT be sent (internet?)") }
        }
    }

    private fun onAnswer(msg: JSONObject) {
        val p = pc ?: return
        val sdp = Sdp.unpack(msg.optString("z"))
        if (sdp == null) {
            note("Received a damaged answer")
            return
        }
        note("Answer received — their paths: ${Sdp.paths(sdp)}")
        p.setRemoteDescription(object : SdpAdapter() {
            override fun onSetSuccess() {
                main.post { if (pc === p) note("Linking the phones…") }
            }

            override fun onSetFailure(error: String?) {
                main.post { note("Answer rejected: $error") }
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private fun onIceState(s: PeerConnection.IceConnectionState?) {
        note("Network check: $s")
        when (s) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED -> onLinked()
            PeerConnection.IceConnectionState.DISCONNECTED -> if (linked) setStatus("Connection is unstable…")
            PeerConnection.IceConnectionState.FAILED -> {
                endViewer()
                setStatus("Couldn't link with the other phone. Waiting for a new try…")
            }
            else -> Unit
        }
    }

    private fun onLinked() {
        if (linked) return
        linked = true
        acquireWake()
        setStatus("Connected — $viewerName can see and use this phone.")
    }

    private fun onControl(text: String) {
        val o = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        val svc = ControlService.instance
        if (svc == null) {
            sendToViewer(
                "Remote control is OFF on the other phone — you can only watch. " +
                    "On that phone: Phone Remote → Share this phone → Turn on remote control."
            )
            return
        }
        val problem = try {
            svc.handle(o, captureW, captureH)
        } catch (e: Exception) {
            Log.e(TAG, "control failed", e)
            "That action didn't work: ${e.message}"
        }
        if (problem != null) sendToViewer(problem)
    }

    private fun sendToViewer(message: String) {
        val ch = dc ?: return
        if (ch.state() == DataChannel.State.OPEN) {
            ch.sendText(JSONObject().put("t", "warn").put("m", message).toString())
        }
    }

    private fun endViewer() {
        val d = dc
        val p = pc
        dc = null
        pc = null
        viewerReply = null
        linked = false
        offerSent = false
        try {
            d?.unregisterObserver()
            d?.close()
            d?.dispose()
        } catch (e: Exception) {
            Log.w(TAG, "dc cleanup", e)
        }
        try {
            p?.close()
            p?.dispose()
        } catch (e: Exception) {
            Log.w(TAG, "pc cleanup", e)
        }
        releaseWake()
    }

    // ---------------------------------------------------------------- wakelock

    @Suppress("DEPRECATION")
    private fun acquireWake() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "PhoneRemote:sharing"
        ).apply {
            setReferenceCounted(false)
            acquire(3 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWake() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    // -------------------------------------------------------------------- stop

    private fun stopEverything() {
        if (stopping) return
        stopping = true
        viewerReply?.let { Mailbox.post(server, it, JSONObject().put("k", "bye")) }
        endViewer()
        sessionBox?.close()
        presenceBox?.close()
        sessionBox = null
        presenceBox = null
        try {
            capturer?.stopCapture()
        } catch (e: Exception) {
            Log.w(TAG, "stopCapture", e)
        }
        try {
            capturer?.dispose()
            track?.dispose()
            source?.dispose()
            helper?.dispose()
        } catch (e: Exception) {
            Log.w(TAG, "dispose", e)
        }
        capturer = null
        track = null
        source = null
        helper = null
        running = false
        pin = ""
        if (status.isBlank() || !status.startsWith("Couldn't")) status = "Not sharing."
        uiListener?.invoke()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }
}
