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
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/** Runs on the controlling phone: connects with ID + PIN, shows and drives the other screen. */
class ViewerActivity : AppCompatActivity(), Signaling.Listener {

    private lateinit var connectPanel: View
    private lateinit var remotePanel: View
    private lateinit var inputId: EditText
    private lateinit var inputPin: EditText
    private lateinit var btnConnect: Button
    private lateinit var txtStatus: TextView
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var overlay: TouchOverlay
    private lateinit var overlayMsg: TextView
    private lateinit var keyboardRow: View
    private lateinit var textInput: EditText

    private val main = Handler(Looper.getMainLooper())
    private var signaling: Signaling? = null
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var remoteTrack: VideoTrack? = null
    private var hostPeer: String? = null
    private var pin = ""
    private var helloSent = false
    private var remoteSet = false
    private val pendingCands = ArrayList<IceCandidate>()
    private var showingRemote = false

    private val noAnswer = Runnable {
        if (pc == null && hostPeer != null) {
            fail("No answer from that phone. Check the ID, and that the other phone shows “Waiting for the other phone to connect”.")
        }
    }
    private val hideMsg = Runnable { overlayMsg.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        connectPanel = findViewById(R.id.connectPanel)
        remotePanel = findViewById(R.id.remotePanel)
        inputId = findViewById(R.id.inputId)
        inputPin = findViewById(R.id.inputPin)
        btnConnect = findViewById(R.id.btnConnect)
        txtStatus = findViewById(R.id.txtStatus)
        renderer = findViewById(R.id.renderer)
        overlay = findViewById(R.id.overlay)
        overlayMsg = findViewById(R.id.txtOverlayMsg)
        keyboardRow = findViewById(R.id.keyboardRow)
        textInput = findViewById(R.id.textInput)

        Rtc.init(this)
        renderer.init(Rtc.egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                main.post { showRemote() }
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

    private fun showRemote() {
        if (showingRemote || pc == null) return
        showingRemote = true
        connectPanel.visibility = View.GONE
        remotePanel.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ctl = WindowCompat.getInsetsController(window, window.decorView)
        ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showConnect() {
        showingRemote = false
        remotePanel.visibility = View.GONE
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
        hostPeer = ShareService.peerIdFor(id)
        pin = p
        helloSent = false
        btnConnect.isEnabled = false
        setStatus("Connecting…")
        signaling = Signaling(
            Prefs.server(this), "phoneremote-v" + Prefs.randomDigits(12), Prefs.randomToken(), this
        ).also { it.connect() }
        main.postDelayed(noAnswer, 25_000)
    }

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL

    override fun onReady() {
        val host = hostPeer ?: return
        if (helloSent) return
        helloSent = true
        signaling?.send("OFFER", host, JSONObject().put("k", "hello").put("pin", pin).put("name", deviceName()))
        setStatus("Asking the other phone…")
    }

    override fun onProblem(message: String) {
        if (pc == null && hostPeer != null) setStatus(message)
    }

    override fun onSignal(type: String, src: String, payload: JSONObject) {
        if (src != hostPeer) return
        if (type == "EXPIRE") {
            if (pc == null) {
                fail("That phone isn't sharing right now. On it: Phone Remote → Share this phone → Start sharing.")
            }
            return
        }
        when (payload.optString("k")) {
            "reject" -> fail(payload.optString("reason").ifBlank { "The other phone refused the connection." })
            "offer" -> onOffer(payload)
            "cand" -> {
                val c = candidateFrom(payload.optJSONObject("c") ?: return)
                val p = pc ?: return
                if (remoteSet) p.addIceCandidate(c) else pendingCands.add(c)
            }
            "bye" -> fail("The other phone stopped sharing.")
        }
    }

    private fun onOffer(payload: JSONObject) {
        main.removeCallbacks(noAnswer)
        val host = hostPeer ?: return
        closePeer()
        remoteSet = false
        pendingCands.clear()
        val conn = Rtc.factory.createPeerConnection(
            Rtc.config(this, payload.optJSONArray("ice")),
            object : PcObserver() {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    val c = candidate ?: return
                    main.post {
                        if (hostPeer == host) {
                            signaling?.send("CANDIDATE", host, JSONObject().put("k", "cand").put("c", c.toJson()))
                        }
                    }
                }

                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                    main.post { onPeerState(newState) }
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val t = transceiver?.receiver?.track() as? VideoTrack ?: return
                    main.post {
                        remoteTrack = t
                        t.addSink(renderer)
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
        conn.setRemoteDescription(object : SdpAdapter() {
            override fun onSetSuccess() {
                main.post {
                    if (pc !== conn) return@post
                    remoteSet = true
                    pendingCands.forEach { conn.addIceCandidate(it) }
                    pendingCands.clear()
                    makeAnswer(conn, host)
                }
            }

            override fun onSetFailure(error: String?) {
                main.post { fail("Connection setup failed: $error") }
            }
        }, SessionDescription(SessionDescription.Type.OFFER, payload.optString("sdp")))
    }

    private fun makeAnswer(conn: PeerConnection, host: String) {
        conn.createAnswer(object : SdpAdapter() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                val d = desc ?: return
                main.post {
                    if (pc !== conn) return@post
                    conn.setLocalDescription(SdpAdapter(), d)
                    signaling?.send("ANSWER", host, JSONObject().put("k", "answer").put("sdp", d.description))
                }
            }

            override fun onCreateFailure(error: String?) {
                main.post { fail("Connection setup failed: $error") }
            }
        }, MediaConstraints())
    }

    private fun attachChannel(ch: DataChannel) {
        dc = ch
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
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

    private fun onPeerState(s: PeerConnection.PeerConnectionState?) {
        when (s) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                setStatus("Connected.")
                showRemote()
            }
            PeerConnection.PeerConnectionState.DISCONNECTED -> if (showingRemote) flash("Connection unstable…")
            PeerConnection.PeerConnectionState.FAILED -> fail(
                "Couldn't link the two phones. Try again; if it keeps failing, put one phone on Wi-Fi " +
                    "or add a TURN relay server in Connection settings."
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
        val host = hostPeer
        if (sayBye && host != null) signaling?.send("LEAVE", host, JSONObject().put("k", "bye"))
        closePeer()
        signaling?.close()
        signaling = null
        hostPeer = null
        remoteSet = false
        pendingCands.clear()
    }

    override fun onDestroy() {
        disconnect(true)
        renderer.release()
        super.onDestroy()
    }
}
