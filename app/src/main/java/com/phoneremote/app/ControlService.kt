package com.phoneremote.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import kotlin.math.min

/**
 * Accessibility service that turns the controller's taps/swipes/keys into real
 * input on this phone. It does nothing unless Phone Remote is actively sharing
 * and a controller is connected (ShareService passes commands in).
 */
class ControlService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ControlService? = null
            private set

        fun isEnabled(ctx: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val me = ComponentName(ctx, ControlService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /** Returns a message for the controller if something couldn't be done, else null. */
    fun handle(o: JSONObject, capW: Int, capH: Int): String? {
        when (o.optString("t")) {
            "tap" -> {
                val p = map(o.optDouble("x", 0.5), o.optDouble("y", 0.5), capW, capH)
                gesture(listOf(p), 60)
            }
            "long" -> {
                val p = map(o.optDouble("x", 0.5), o.optDouble("y", 0.5), capW, capH)
                gesture(listOf(p), o.optLong("d", 800).coerceIn(500, 5000))
            }
            "swipe" -> {
                val arr = o.optJSONArray("p") ?: return null
                val pts = ArrayList<PointF>()
                var i = 0
                while (i + 1 < arr.length()) {
                    pts.add(map(arr.optDouble(i, 0.5), arr.optDouble(i + 1, 0.5), capW, capH))
                    i += 2
                }
                gesture(pts, o.optLong("d", 300).coerceIn(50, 10_000))
            }
            "key" -> {
                val action = when (o.optString("k")) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    "lock" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return null
                    else -> return null
                }
                performGlobalAction(action)
            }
            "text" -> {
                val n = focusedInput() ?: return NO_FIELD
                if (!setText(n, currentText(n) + o.optString("s"))) return "Couldn't type into that box."
            }
            "bksp" -> {
                val n = focusedInput() ?: return NO_FIELD
                val cur = currentText(n)
                if (cur.isNotEmpty()) setText(n, cur.dropLast(1))
            }
            "enter" -> {
                val n = focusedInput() ?: return NO_FIELD
                if (Build.VERSION.SDK_INT >= 30) {
                    n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    return "Enter isn't supported on this Android version."
                }
            }
        }
        return null
    }

    private fun displaySize(): Point {
        val dm = getSystemService(DisplayManager::class.java)
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val p = Point()
        @Suppress("DEPRECATION")
        d.getRealSize(p)
        return p
    }

    /**
     * Converts a point given as a fraction of the shared video picture into real
     * screen pixels. The video has a fixed portrait size; when this phone is
     * turned sideways Android shrinks the screen into it with black bars, which
     * is undone here.
     */
    private fun map(nx: Double, ny: Double, capW: Int, capH: Int): PointF {
        val size = displaySize()
        val dw = size.x.toDouble().coerceAtLeast(1.0)
        val dh = size.y.toDouble().coerceAtLeast(1.0)
        val cw = if (capW > 0) capW.toDouble() else dw
        val ch = if (capH > 0) capH.toDouble() else dh
        val s = min(cw / dw, ch / dh)
        val ox = (cw - dw * s) / 2.0
        val oy = (ch - dh * s) / 2.0
        val x = ((nx.coerceIn(0.0, 1.0) * cw - ox) / s).coerceIn(0.0, dw - 1)
        val y = ((ny.coerceIn(0.0, 1.0) * ch - oy) / s).coerceIn(0.0, dh - 1)
        return PointF(x.toFloat(), y.toFloat())
    }

    private fun gesture(points: List<PointF>, durationMs: Long) {
        if (points.isEmpty()) return
        val path = Path()
        path.moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size) path.lineTo(points[i].x, points[i].y)
        val max = GestureDescription.getMaxGestureDuration()
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, max))
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun focusedInput(): AccessibilityNodeInfo? {
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
            if (it.isEditable) return it
        }
        try {
            for (w in windows) {
                val n = w.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (n != null && n.isEditable) return n
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun currentText(n: AccessibilityNodeInfo): String =
        if (n.isShowingHintText) "" else (n.text?.toString() ?: "")

    private fun setText(n: AccessibilityNodeInfo, s: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private val NO_FIELD = "Tap a text box on the screen first, then type."
}
