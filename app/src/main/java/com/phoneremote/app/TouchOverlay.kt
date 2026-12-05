package com.phoneremote.app

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Transparent layer over the remote picture. Turns finger movements into
 * tap / long-press / swipe commands, with positions given as fractions (0..1)
 * of the remote video so screen sizes don't matter.
 */
class TouchOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var frameWidth = 0
    var frameHeight = 0
    var onGesture: ((JSONObject) -> Unit)? = null

    private val xs = ArrayList<Float>()
    private val ys = ArrayList<Float>()
    private var downAt = 0L
    private var moved = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val step = 3f * resources.displayMetrics.density

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                xs.clear(); ys.clear()
                xs.add(e.x); ys.add(e.y)
                downAt = e.eventTime
                moved = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (xs.isEmpty()) return true
                for (h in 0 until e.historySize) addPoint(e.getHistoricalX(h), e.getHistoricalY(h), false)
                addPoint(e.x, e.y, false)
                if (hypot(e.x - xs[0], e.y - ys[0]) > slop) moved = true
            }
            MotionEvent.ACTION_UP -> {
                if (xs.isEmpty()) return true
                addPoint(e.x, e.y, true)
                emit(e.eventTime - downAt)
                xs.clear(); ys.clear()
            }
            MotionEvent.ACTION_CANCEL -> {
                xs.clear(); ys.clear()
            }
        }
        return true
    }

    private fun addPoint(x: Float, y: Float, force: Boolean) {
        val lx = xs.last()
        val ly = ys.last()
        if (force || hypot(x - lx, y - ly) >= step) {
            xs.add(x); ys.add(y)
        }
    }

    /** Converts a point on this view to a 0..1 position on the remote picture (letterbox-aware). */
    private fun norm(x: Float, y: Float): Pair<Double, Double>? {
        if (frameWidth <= 0 || frameHeight <= 0 || width <= 0 || height <= 0) return null
        val s = min(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
        val dw = frameWidth * s
        val dh = frameHeight * s
        val ox = (width - dw) / 2f
        val oy = (height - dh) / 2f
        val nx = ((x - ox) / dw).toDouble().coerceIn(0.0, 1.0)
        val ny = ((y - oy) / dh).toDouble().coerceIn(0.0, 1.0)
        return Pair(round4(nx), round4(ny))
    }

    private fun round4(v: Double) = (v * 10_000).roundToLong() / 10_000.0

    private fun emit(duration: Long) {
        val cb = onGesture ?: return
        if (!moved) {
            val p = norm(xs[0], ys[0]) ?: return
            val o = if (duration < 450) {
                JSONObject().put("t", "tap")
            } else {
                JSONObject().put("t", "long").put("d", duration.coerceIn(600, 4000))
            }
            cb(o.put("x", p.first).put("y", p.second))
            return
        }
        val n = xs.size
        val stride = max(1, ceil(n / 40.0).toInt())
        val arr = JSONArray()
        var i = 0
        var last = -1
        while (i < n) {
            norm(xs[i], ys[i])?.let { arr.put(it.first); arr.put(it.second) }
            last = i
            i += stride
        }
        if (last != n - 1) norm(xs[n - 1], ys[n - 1])?.let { arr.put(it.first); arr.put(it.second) }
        if (arr.length() < 4) return
        cb(JSONObject().put("t", "swipe").put("p", arr).put("d", duration.coerceIn(60, 8000)))
    }
}
