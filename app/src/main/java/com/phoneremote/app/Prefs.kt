package com.phoneremote.app

import android.content.Context
import java.security.SecureRandom
import java.util.Locale

object Prefs {
    const val DEFAULT_SERVER = "ntfy.sh"
    private const val NAME = "phoneremote"
    private val rnd = SecureRandom()

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Permanent 9-digit ID of this phone (like an AnyDesk address). */
    fun myId(c: Context): String {
        val p = sp(c)
        p.getString("my_id", null)?.let { return it }
        val id = (100_000_000 + rnd.nextInt(900_000_000)).toString()
        p.edit().putString("my_id", id).apply()
        return id
    }

    /** Permanent secret that lets this phone reclaim its ID on the meeting server after a reconnect. */
    fun myToken(c: Context): String {
        val p = sp(c)
        p.getString("my_token", null)?.let { return it }
        val t = randomToken()
        p.edit().putString("my_token", t).apply()
        return t
    }

    fun randomToken(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        return (1..20).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }

    fun randomDigits(n: Int): String = (1..n).map { ('0' + rnd.nextInt(10)) }.joinToString("")

    fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        rnd.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun newPin(): String = String.format(Locale.US, "%04d", rnd.nextInt(10_000))

    fun pretty(id: String): String = id.chunked(3).joinToString(" ")

    fun server(c: Context): String =
        sp(c).getString("server", null)?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains("peerjs") } ?: DEFAULT_SERVER

    fun turnUrl(c: Context): String = sp(c).getString("turn_url", "") ?: ""
    fun turnUser(c: Context): String = sp(c).getString("turn_user", "") ?: ""
    fun turnPass(c: Context): String = sp(c).getString("turn_pass", "") ?: ""

    fun saveConnection(c: Context, server: String, turnUrl: String, turnUser: String, turnPass: String) {
        sp(c).edit()
            .putString("server", server.trim())
            .putString("turn_url", turnUrl.trim())
            .putString("turn_user", turnUser.trim())
            .putString("turn_pass", turnPass.trim())
            .apply()
    }

    fun lastTarget(c: Context): String = sp(c).getString("last_target", "") ?: ""
    fun setLastTarget(c: Context, id: String) {
        sp(c).edit().putString("last_target", id).apply()
    }
}
