package com.phoneremote.app

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * A private "mailbox" on an ntfy server (ntfy.sh by default) used only to
 * introduce the two phones. Mailbox names are long random-looking codes
 * derived from the ID and PIN, so nobody else can find them. The screen
 * picture itself goes directly between the phones, encrypted, not through here.
 *
 * Listener callbacks run on the main thread.
 */
class Mailbox(server: String, val topic: String, private val listener: Listener) {

    interface Listener {
        fun onOpen(box: Mailbox)
        fun onMessage(box: Mailbox, msg: JSONObject)
        fun onProblem(box: Mailbox, message: String)
    }

    companion object {
        private const val TAG = "Mailbox"
        val http: OkHttpClient = OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        fun host(server: String): String {
            val h = server.trim()
                .removePrefix("https://").removePrefix("http://")
                .removePrefix("wss://").removePrefix("ws://")
                .trimEnd('/')
            return if (h.isEmpty() || h.contains("peerjs")) Prefs.DEFAULT_SERVER else h
        }

        /** Drops a message into someone's mailbox. [done] runs on a background thread. */
        fun post(server: String, topic: String, msg: JSONObject, done: ((Boolean) -> Unit)? = null) {
            val req = try {
                Request.Builder()
                    .url("https://${host(server)}/$topic")
                    .header("Firebase", "no")
                    .post(msg.toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
                    .build()
            } catch (e: Exception) {
                done?.invoke(false)
                return
            }
            http.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Log.w(TAG, "post failed", e)
                    done?.invoke(false)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { done?.invoke(it.isSuccessful) }
                }
            })
        }
    }

    private val base = host(server)
    private val main = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var closed = false
    private var generation = 0
    private var since = System.currentTimeMillis() / 1000 - 2
    private val seen = HashSet<String>()

    fun connect() {
        closed = false
        val gen = ++generation
        val req = try {
            Request.Builder().url("wss://$base/$topic/ws?since=$since").build()
        } catch (e: Exception) {
            listener.onProblem(this, "The meeting server address is not valid: $base")
            return
        }
        ws = http.newWebSocket(req, object : WebSocketListener() {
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
        val m = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        when (m.optString("event")) {
            "open" -> listener.onOpen(this)
            "message" -> {
                val id = m.optString("id")
                if (id.isNotEmpty() && !seen.add(id)) return
                val t = m.optLong("time", 0)
                if (t > since) since = t
                val att = m.optJSONObject("attachment")
                if (att != null && att.optString("url").isNotEmpty()) {
                    fetchAttachment(att.optString("url"))
                } else {
                    deliver(m.optString("message"))
                }
            }
        }
    }

    private fun deliver(body: String) {
        val o = try {
            JSONObject(body)
        } catch (e: Exception) {
            return
        }
        if (!closed) listener.onMessage(this, o)
    }

    private fun fetchAttachment(url: String) {
        val req = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            return
        }
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                main.post { listener.onProblem(this@Mailbox, "Couldn't download a setup message") }
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.use { it.body?.string() } ?: return
                main.post { deliver(body) }
            }
        })
    }

    private fun dropped(reason: String) {
        ws = null
        if (closed) return
        listener.onProblem(this, "$reason. Retrying…")
        main.postDelayed({ if (!closed) connect() }, 3000)
    }

    fun close() {
        closed = true
        generation++
        try {
            ws?.close(1000, null)
        } catch (_: Exception) {
        }
        ws = null
    }
}

/** Mailbox names. Only someone who knows both the ID and the PIN can work out the session mailbox. */
object Topics {
    private fun sha(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun session(id: String, pin: String) = "phrm_" + sha("phoneremote|session|$id|$pin").take(32)
    fun presence(id: String) = "phrm_" + sha("phoneremote|presence|$id").take(32)
    fun random() = "phrm_" + Prefs.randomHex(16)
    fun valid(t: String) = Regex("^phrm_[0-9a-f]{32}$").matches(t)
}

/** Compresses connection descriptions so they fit in one small message. */
object Sdp {
    fun pack(s: String): String {
        val d = Deflater(Deflater.BEST_COMPRESSION)
        d.setInput(s.toByteArray(Charsets.UTF_8))
        d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!d.finished()) {
            val n = d.deflate(buf)
            out.write(buf, 0, n)
        }
        d.end()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun unpack(z: String): String? = try {
        val inf = Inflater()
        inf.setInput(Base64.decode(z, Base64.NO_WRAP))
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var guard = 0
        while (!inf.finished() && guard++ < 10_000) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
        }
        inf.end()
        String(out.toByteArray(), Charsets.UTF_8).takeIf { it.startsWith("v=") }
    } catch (e: Exception) {
        null
    }

    /** "host 192.168.1.20 udp, srflx 85.1.2.3 udp" — the network paths listed in a description. */
    fun paths(sdp: String): String {
        val list = sdp.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("a=candidate:") }
            .map { describeCandidate(it.removePrefix("a=")) }
            .distinct()
            .toList()
        if (list.isEmpty()) return "none"
        return list.take(6).joinToString(", ") + if (list.size > 6) " (+${list.size - 6})" else ""
    }
}
