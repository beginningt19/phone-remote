package com.phoneremote.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Minimal client for a PeerJS "meeting" server (0.peerjs.com by default).
 * It only passes small setup messages between the two phones; the screen
 * video itself flows directly phone-to-phone over WebRTC.
 *
 * All listener callbacks run on the main thread.
 */
class Signaling(
    private val server: String,
    val myPeerId: String,
    private val token: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady()
        fun onSignal(type: String, src: String, payload: JSONObject)
        fun onProblem(message: String)
    }

    private val http: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var closed = false
    private var generation = 0

    var isOpen = false
        private set

    private val heartbeat = object : Runnable {
        override fun run() {
            ws?.send("{\"type\":\"HEARTBEAT\"}")
            main.postDelayed(this, 5000)
        }
    }

    fun connect() {
        closed = false
        val gen = ++generation
        val base = server.trim()
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("wss://").removePrefix("ws://")
            .trimEnd('/')
        val url = "wss://$base/peerjs?key=peerjs&id=${enc(myPeerId)}&token=${enc(token)}&version=1.5.4"
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            listener.onProblem("The meeting server address is not valid: $server")
            return
        }
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                main.post { if (gen == generation) handle(text) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "socket failure", t)
                main.post { if (gen == generation) dropped("Can't reach the internet / meeting server") }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (gen == generation) dropped("Meeting server closed the connection") }
            }
        })
    }

    private fun handle(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        val type = msg.optString("type")
        when (type) {
            "OPEN" -> {
                isOpen = true
                main.removeCallbacks(heartbeat)
                main.postDelayed(heartbeat, 5000)
                listener.onReady()
            }
            "ID-TAKEN" -> {
                closed = true
                shutdownSocket()
                listener.onProblem("This ID is already online from another device. Close Phone Remote everywhere else and try again.")
            }
            "INVALID-KEY" -> {
                closed = true
                shutdownSocket()
                listener.onProblem("The meeting server refused the connection.")
            }
            "ERROR" -> {
                val m = msg.optJSONObject("payload")?.optString("msg") ?: "unknown"
                listener.onProblem("Meeting server error: $m")
            }
            "HEARTBEAT" -> Unit
            else -> listener.onSignal(type, msg.optString("src"), msg.optJSONObject("payload") ?: JSONObject())
        }
    }

    private fun dropped(reason: String) {
        isOpen = false
        main.removeCallbacks(heartbeat)
        ws = null
        if (closed) return
        listener.onProblem("$reason. Retrying…")
        main.postDelayed({ if (!closed) connect() }, 3000)
    }

    fun send(type: String, dst: String, payload: JSONObject): Boolean {
        val m = JSONObject().put("type", type).put("dst", dst).put("payload", payload)
        return ws?.send(m.toString()) ?: false
    }

    fun close() {
        closed = true
        generation++
        main.removeCallbacks(heartbeat)
        shutdownSocket()
    }

    private fun shutdownSocket() {
        try {
            ws?.close(1000, "bye")
        } catch (_: Exception) {
        }
        ws = null
        isOpen = false
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val TAG = "Signaling"
    }
}
