package com.phoneremote.app

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shared WebRTC setup used by both the sharing side and the controlling side. */
object Rtc {
    private var ready = false

    lateinit var egl: EglBase
        private set
    lateinit var factory: PeerConnectionFactory
        private set

    fun init(ctx: Context) {
        if (ready) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                .createInitializationOptions()
        )
        egl = EglBase.create()
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        ready = true
    }

    /** TURN server typed into this phone's settings, as JSON so it can be shared with the other phone. */
    fun ownTurn(ctx: Context): JSONArray {
        val arr = JSONArray()
        val url = Prefs.turnUrl(ctx)
        if (url.isNotBlank()) {
            arr.put(
                JSONObject()
                    .put("urls", url)
                    .put("username", Prefs.turnUser(ctx))
                    .put("credential", Prefs.turnPass(ctx))
            )
        }
        return arr
    }

    fun config(ctx: Context, extra: JSONArray?): PeerConnection.RTCConfiguration {
        val servers = mutableListOf(
            PeerConnection.IceServer.builder(
                listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")
            ).createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
        )
        val all = mutableListOf<JSONObject>()
        val own = ownTurn(ctx)
        for (i in 0 until own.length()) own.optJSONObject(i)?.let { all.add(it) }
        if (extra != null) for (i in 0 until extra.length()) extra.optJSONObject(i)?.let { all.add(it) }
        for (o in all) {
            val urls = o.optString("urls")
                .split(',', ' ', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (urls.isEmpty()) continue
            try {
                servers.add(
                    PeerConnection.IceServer.builder(urls)
                        .setUsername(o.optString("username"))
                        .setPassword(o.optString("credential"))
                        .createIceServer()
                )
            } catch (e: Exception) {
                Log.w("Rtc", "bad TURN entry", e)
            }
        }
        return PeerConnection.RTCConfiguration(servers).apply {
            // Gather once, so a link that can't be made is reported as failed instead of waiting forever.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
    }
}

/** Short, timestamped list of connection steps shown on screen for troubleshooting. */
class DiagLog(private val max: Int = 40) {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(s: String) {
        lines.addLast("${fmt.format(Date())}  $s")
        while (lines.size > max) lines.removeFirst()
    }

    @Synchronized
    fun clear() = lines.clear()

    @Synchronized
    override fun toString(): String = lines.joinToString("\n")
}

/** "host 192.168.1.20 udp" from a raw ICE candidate line. */
fun describeCandidate(sdp: String): String {
    val t = sdp.trim().split(Regex("\\s+"))
    val typ = t.indexOf("typ").let { if (it >= 0 && it + 1 < t.size) t[it + 1] else "?" }
    val ip = t.getOrNull(4) ?: "?"
    val proto = t.getOrNull(2) ?: "?"
    return "$typ $ip $proto"
}

fun DataChannel.sendText(s: String): Boolean =
    send(DataChannel.Buffer(ByteBuffer.wrap(s.toByteArray(Charsets.UTF_8)), false))

fun DataChannel.Buffer.text(): String {
    val bytes = ByteArray(data.remaining())
    data.get(bytes)
    return String(bytes, Charsets.UTF_8)
}

fun IceCandidate.toJson(): JSONObject = JSONObject()
    .put("sdpMid", sdpMid)
    .put("sdpMLineIndex", sdpMLineIndex)
    .put("candidate", sdp)

fun candidateFrom(o: JSONObject): IceCandidate =
    IceCandidate(o.optString("sdpMid"), o.optInt("sdpMLineIndex"), o.optString("candidate"))

open class SdpAdapter : SdpObserver {
    override fun onCreateSuccess(desc: SessionDescription?) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String?) {
        Log.e("Sdp", "create failed: $error")
    }

    override fun onSetFailure(error: String?) {
        Log.e("Sdp", "set failed: $error")
    }
}

open class PcObserver : PeerConnection.Observer {
    override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
    override fun onIceCandidate(candidate: IceCandidate?) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
    override fun onAddStream(stream: MediaStream?) {}
    override fun onRemoveStream(stream: MediaStream?) {}
    override fun onDataChannel(channel: DataChannel?) {}
    override fun onRenegotiationNeeded() {}
    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
    override fun onTrack(transceiver: RtpTransceiver?) {}
    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {}
}
