package com.phoneremote.app

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/** Runs on the controlling phone: connects with ID + PIN, shows and drives the other screen. */
class ViewerActivity : AppCompatActivity(), Mailbox.Listener {

    private lateinit var connectPanel: View
    private lateinit var inputId: EditText
    private lateinit var inputPin: EditText
    private lateinit var btnConnect: Button
    private lateinit var txtStatus: TextView
    private lateinit var txtLog: TextView
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var overlay: TouchOverlay
    private lateinit var overlayMsg: TextView
    private lateinit var keyboardRow: View
    private lateinit var textInput: EditText

    private val main = Handler(Looper.getMainLooper())
    private val log = DiagLog()
    private var server = Prefs.DEFAULT_SERVER
    private var box: Mailbox? = null
    private var replyTopic: String? = null
    private var sessionTopic: String? = null
    private var presenceTopic: String? = null
    private var helloSent = false
    private var gotOffer = false
    private var answerSent = false
    private var linked = false
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var remoteTrack: VideoTrack? = null
    private var showingRemote = false

    private val pingCheck = Runnable {
        val reply = replyTopic
        val presence = presenceTopic
        if (!gotOffer && reply != null && presence != null) {
            note("No reply yet — checking whether that phone is online…")
            Mailbox.post(server, presence, JSONObject().put("k", "ping").put("from", reply))
        }
    }
    private val noAnswer = Runnable {
        if (!gotOffer && sessionTopic != null) {
            fail(
                "No answer from that phone. Check the ID and PIN, and that the other phone shows " +
                    "“Waiting for the other phone to connect”."
            )
        }
    }
    private val linkTimeout = Runnable {
        if (!linked && pc != null) {
            fail(
                "The phones found each other but couldn't link directly. " +
                    "Send me a screenshot of the connection log on both phones."
            )
        }
    }
    private val hideMsg = Runnable { overlayMsg.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        connectPanel = findViewById(R.id.connectPanel)
        inputId = findViewById(R.id.inputId)
        inputPin = findViewById(R.id.inputPin)
        btnConnect = findViewById(R.id.btnConnect)
        txtStatus = findViewById(R.id.txtStatus)
        txtLog = findViewById(R.id.txtLog)
        renderer = findViewById(R.id.renderer)
        overlay = findViewById(R.id.overlay)
        overlayMsg = findViewById(R.id.txtOverlayMsg)
        keyboardRow = findViewById(R.id.keyboardRow)
        textInput = findViewById(R.id.textInput)

        Rtc.init(this)
        renderer.init(Rtc.egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                main.post {
                    note("Picture received")
                    onLinked()
                }
            }

            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                main.post {
                    if (rotation % 180 == 0) {
                        overlay.frameWidth = videoWidth; overlay.frameHeight = videoHeight
                    } else {
                        overlay.frameWidth = videoHeight; overlay.frameHeight = videoWidth
                    }
                }
            }
        })
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(false)

        overlay.onGesture = { sendControl(it) }

        inputId.setText(Prefs.pretty(Prefs.lastTarget(this)))
        btnConnect.setOnClickListener { connect() }
        inputPin.setOnEditorActionListener { _, _, _ -> connect(); true }

        findViewById<Button>(R.id.btnBack).setOnClickListener { key("back") }
        findViewById<Button>(R.id.btnHome).setOnClickListener { key("home") }
        findViewById<Button>(R.id.btnRecents).setOnClickListener { key("recents") }
        findViewById<Button>(R.id.btnNotif).setOnClickListener { key("notifications") }
        findViewById<Button>(R.id.btnEnd).setOnClickListener { confirmEnd() }
        findViewById<Button>(R.id.btnKeyboard).setOnClickListener { toggleKeyboard() }
        findViewById<Button>(R.id.btnSend).setOnClickListener { sendTyped() }
        findViewById<Button>(R.id.btnBksp).setOnClickListener { sendControl(JSONObject().put("t", "bksp")) }
        findViewById<Button>(R.id.btnEnter).setOnClickListener {
            sendTyped()
            sendControl(JSONObject().put("t", "enter"))
        }
        textInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendTyped(); true
            } else {
                false
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (showingRemote) confirmEnd() else finish()
            }
        })
    }

    // ------------------------------------------------------------------ UI

    private fun setStatus(s: String) {
        txtStatus.text = s
    }

    private fun note(s: String) {
        log.add(s)
        txtLog.text = log.toString()
    }

    private fun onLinked() {
        if (pc == null) return
        if (!linked) {
            linked = true
            main.removeCallbacks(linkTimeout)
            setStatus("Connected.")
        }
        showRemote()
    }

    private fun showRemote() {
        if (showingRemote) return
        showingRemote = true
        connectPanel.visibility = View.GONE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ctl = WindowCompat.getInsetsController(window, window.decorView)
        ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showConnect() {
        showingRemote = false
        keyboardRow.visibility = View.GONE
        connectPanel.visibility = View.VISIBLE
        btnConnect.isEnabled = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun flash(msg: String) {
        overlayMsg.text = msg
        overlayMsg.visibility = View.VISIBLE
        main.removeCallbacks(hideMsg)
        main.postDelayed(hideMsg, 4000)
    }

    private fun toggleKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        if (keyboardRow.visibility == View.VISIBLE) {
            keyboardRow.visibility = View.GONE
            imm.hideSoftInputFromWindow(textInput.windowToken, 0)
        } else {
            keyboardRow.visibility = View.VISIBLE
            textInput.requestFocus()
            imm.showSoftInput(textInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun sendTyped() {
        val s = textInput.text.toString()
        if (s.isEmpty()) return
        sendControl(JSONObject().put("t", "text").put("s", s))
        textInput.setText("")
    }

    private fun key(k: String) = sendControl(JSONObject().put("t", "key").put("k", k))

    private fun confirmEnd() {
        AlertDialog.Builder(this)
            .setMessage("Disconnect from the other phone?")
            .setPositiveButton("Disconnect") { _, _ ->
                disconnect(true)
                showConnect()
                setStatus("Disconnected.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fail(msg: String) {
        note("Stopped: $msg")
        disconnect(false)
        showConnect()
        setStatus(msg)
    }

    // ------------------------------------------------------------ connect

    private fun connect() {
        val id = inputId.text.toString().filter { it.isDigit() }
        val p = inputPin.text.toString().filter { it.isDigit() }
        if (id.length != 9) {
            setStatus("Type the 9-digit ID shown on the other phone.")
            return
        }
        if (p.length != 4) {
            setStatus("Type the 4-digit PIN shown on the other phone.")
            return
        }
        if (id == Prefs.myId(this)) {
            setStatus("That's this phone's own ID. Type the ID shown on the OTHER phone.")
            return
        }
        Prefs.setLastTarget(this, id)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(inputPin.windowToken, 0)

        disconnect(false)
        log.clear()
        server = Prefs.server(this)
        val reply = Topics.random()
        replyTopic = reply
        sessionTopic = Topics.session(id, p)
        presenceTopic = Topics.presence(id)
        helloSent = false
        gotOffer = false
        btnConnect.isEnabled = false
        setStatus("Connecting…")
        note("Connecting to the meeting server ($server)…")
        box = Mailbox(server, reply, this).also { it.connect() }
        main.postDelayed(noAnswer, 25_000)
    }

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL

    override fun onOpen(box: Mailbox) {
        if (box !== this.box || helloSent) return
        val session = sessionTopic ?: return
        val reply = replyTopic ?: return
        helloSent = true
        note("Online — sending the request")
        setStatus("Asking the other phone…")
        Mailbox.post(
            server, session,
            JSONObject().put("k", "hello").put("from", reply).put("name", deviceName())
        ) { ok -> main.post { note(if (ok) "Request delivered to the meeting server" else "Request could NOT be sent (internet?)") } }
        main.postDelayed(pingCheck, 8_000)
    }

    override fun onProblem(box: Mailbox, message: String) {
        if (box !== this.box) return
        note(message)
        if (!gotOffer) setStatus(message)
    }

    override fun onMessage(box: Mailbox, msg: JSONObject) {
        if (box !== this.box) return
        when (msg.optString("k")) {
            "offer" -> onOffer(msg)
            "reject" -> fail(msg.optString("reason").ifBlank { "The other phone refused the connection." })
            "pong" -> if (!gotOffer) {
                fail("That phone is sharing, but the PIN doesn't match. Check the PIN — it changes every time sharing starts.")
            }
            "bye" -> fail("The other phone stopped sharing.")
        }
    }

    private fun onOffer(msg: JSONObject) {
        val sdp = Sdp.unpack(msg.optString("z"))
        if (sdp == null) {
            note("Received a damaged offer")
            return
        }
        gotOffer = true
        main.removeCallbacks(noAnswer)
        main.removeCallbacks(pingCheck)
        note("Offer received — their paths: ${Sdp.paths(sdp)}")
        closePeer()
        answerSent = false
        linked = false
        val conn = Rtc.factory.createPeerConnection(
            Rtc.config(this, msg.optJSONArray("ice")),
            object : PcObserver() {
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) main.post { sendAnswer() }
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    main.post { onIceState(state) }
                }

                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                    main.post {
                        note("Link: $newState")
                        if (newState == PeerConnection.PeerConnectionState.CONNECTED) onLinked()
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val t = transceiver?.receiver?.track() as? VideoTrack ?: return
                    main.post {
                        remoteTrack = t
                        t.addSink(renderer)
                        note("Video track ready")
                    }
                }

                override fun onDataChannel(channel: DataChannel?) {
                    val ch = channel ?: return
                    main.post { attachChannel(ch) }
                }
            },
        )
        if (conn == null) {
            fail("Couldn't create the connection.")
            return
        }
        pc = conn
        setStatus("Connecting the screen…")
        main.postDelayed(linkTimeout, 35_000)
        conn.setRemoteDescription(object : SdpAdapter() {
            override fun onSetSuccess() {
                main.post { if (pc === conn) makeAnswer(conn) }
            }

            override fun onSetFailure(error: String?) {
                main.post { fail("Connection setup failed: $error") }
            }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    private fun makeAnswer(conn: PeerConnection) {
        conn.createAnswer(object : SdpAdapter() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                val d = desc ?: return
                main.post {
                    if (pc !== conn) return@post
                    conn.setLocalDescription(object : SdpAdapter() {
                        override fun onSetSuccess() {
                            main.post {
                                if (pc === conn) {
                                    note("Collecting network paths…")
                                    main.postDelayed({ if (pc === conn) sendAnswer() }, 2500)
                                }
                            }
                        }

                        override fun onSetFailure(error: String?) {
                            main.post { fail("Connection setup failed: $error") }
                        }
                    }, d)
                }
            }

            override fun onCreateFailure(error: String?) {
                main.post { fail("Connection setup failed: $error") }
            }
        }, MediaConstraints())
    }

    private fun sendAnswer() {
        val conn = pc ?: return
        val session = sessionTopic ?: return
        val reply = replyTopic ?: return
        if (answerSent) return
        val d = conn.localDescription ?: return
        answerSent = true
        note("My paths: ${Sdp.paths(d.description)}")
        Mailbox.post(
            server, session,
            JSONObject().put("k", "answer").put("from", reply).put("z", Sdp.pack(d.description))
        ) { ok -> main.post { note(if (ok) "Answer sent — linking…" else "Answer could NOT be sent (internet?)") } }
    }

    private fun attachChannel(ch: DataChannel) {
        dc = ch
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                val st = try {
                    ch.state()
                } catch (_: Exception) {
                    null
                }
                main.post {
                    note("Control channel: $st")
                    if (st == DataChannel.State.OPEN) onLinked()
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                val s = buffer?.text() ?: return
                main.post { onHostMessage(s) }
            }
        })
    }

    private fun onHostMessage(s: String) {
        val o = try {
            JSONObject(s)
        } catch (e: Exception) {
            return
        }
        if (o.optString("t") == "warn") flash(o.optString("m"))
    }

    private fun onIceState(s: PeerConnection.IceConnectionState?) {
        if (pc == null) return
        note("Network check: $s")
        when (s) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED -> onLinked()
            PeerConnection.IceConnectionState.DISCONNECTED -> if (showingRemote) flash("Connection unstable…")
            PeerConnection.IceConnectionState.FAILED -> fail(
                "The phones found each other but couldn't link directly. " +
                    "Send me a screenshot of the connection log on both phones."
            )
            else -> Unit
        }
    }

    private fun sendControl(o: JSONObject) {
        val ch = dc ?: return
        if (ch.state() == DataChannel.State.OPEN) ch.sendText(o.toString())
    }

    // ------------------------------------------------------------- cleanup

    private fun closePeer() {
        remoteTrack?.let {
            try {
                it.removeSink(renderer)
            } catch (_: Exception) {
            }
        }
        remoteTrack = null
        val d = dc
        val p = pc
        dc = null
        pc = null
        try {
            d?.unregisterObserver()
            d?.close()
            d?.dispose()
        } catch (_: Exception) {
        }
        try {
            p?.close()
            p?.dispose()
        } catch (_: Exception) {
        }
        try {
            renderer.clearImage()
        } catch (_: Exception) {
        }
    }

    private fun disconnect(sayBye: Boolean) {
        main.removeCallbacks(noAnswer)
        main.removeCallbacks(pingCheck)
        main.removeCallbacks(linkTimeout)
        val session = sessionTopic
        val reply = replyTopic
        if (sayBye && session != null && reply != null) {
            Mailbox.post(server, session, JSONObject().put("k", "bye").put("from", reply))
        }
        closePeer()
        box?.close()
        box = null
        sessionTopic = null
        presenceTopic = null
        replyTopic = null
        linked = false
    }

    override fun onDestroy() {
        disconnect(true)
        renderer.release()
        super.onDestroy()
    }
}
