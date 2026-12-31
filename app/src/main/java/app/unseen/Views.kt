package app.unseen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs

const val INK = 0xFF0B0C0E.toInt()
const val BONE = 0xFFF2F0EA.toInt()
const val DIM = 0xFFA3A19B.toInt()
const val RAISED = 0xFF1C1E22.toInt()
const val SODIUM = 0xFFFFB000.toInt()
const val RED = 0xFFFF4B3A.toInt()

/** Sits on the picture: the compare divider, the pulse trace, and touch. */
class Overlay(context: Context) : View(context) {
    var compare = false
        set(v) { field = v; invalidate(); onSplit(if (v) split else 0f) }
    private var split = 0.5f
    var trace = FloatArray(0)
    var bpm = 0
    var note = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    var showPulse = false
        set(v) { field = v; invalidate() }

    var onSplit: (Float) -> Unit = {}
    var onTap: () -> Unit = {}
    var onZoom: (Float) -> Unit = {}

    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BONE; strokeWidth = 1.5f * d }
    private val shade = Paint().apply { color = 0x99000000.toInt() }
    private val wave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SODIUM; strokeWidth = 2 * d; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
    }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BONE; textSize = 40 * d; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); fontFeatureSettings = "tnum" }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BONE; textSize = 13 * d }
    private val path = Path()

    private var dragging = false
    private var moved = false
    private var downX = 0f; private var downY = 0f
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(g: ScaleGestureDetector): Boolean { moved = true; onZoom(g.scaleFactor); return true }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; moved = false
                dragging = compare && abs(e.x - split * width) < 32 * d
            }
            MotionEvent.ACTION_POINTER_DOWN -> { dragging = false; moved = true }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.x - downX) + abs(e.y - downY) > 12 * d) moved = true
                if (dragging) { split = (e.x / width).coerceIn(0.04f, 0.96f); onSplit(split); invalidate() }
            }
            MotionEvent.ACTION_UP -> if (!moved && !dragging) performClick()
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); onTap(); return true }

    override fun onDraw(c: Canvas) {
        if (compare) {
            val x = split * width
            c.drawLine(x, 0f, x, height.toFloat(), line)
            c.drawCircle(x, height / 2f, 11 * d, line)
        }
        if (showPulse) {
            val top = 12 * d
            c.drawRoundRect(12 * d, top, width - 12 * d, top + 64 * d, 10 * d, 10 * d, shade)
            if (bpm > 0) {
                c.drawText("$bpm", 24 * d, top + 46 * d, big)
                c.drawText("bpm", 28 * d + big.measureText("$bpm"), top + 46 * d, small)
            } else c.drawText(if (trace.isEmpty()) "Starting" else "Looking", 24 * d, top + 37 * d, small)
            if (trace.size > 1) {
                val x0 = 150 * d; val w = width - 24 * d - x0
                path.rewind()
                trace.forEachIndexed { i, v ->
                    val x = x0 + w * i / (trace.size - 1); val y = top + 32 * d - v * 22 * d
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                c.drawPath(path, wave)
            }
        } else if (note.isNotEmpty()) {
            val w = small.measureText(note)
            c.drawRoundRect(12 * d, 12 * d, 32 * d + w, 40 * d, 14 * d, 14 * d, shade)
            c.drawText(note, 22 * d, 31 * d, small)
        }
    }
}

class Shutter(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    init { isClickable = true; isFocusable = true; contentDescription = "Take photo" }
    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density; val r = minOf(width, height) / 2f
        p.color = BONE
        p.style = Paint.Style.STROKE; p.strokeWidth = 3 * d
        c.drawCircle(width / 2f, height / 2f, r - 2 * d, p)
        p.style = Paint.Style.FILL
        c.drawCircle(width / 2f, height / 2f, r - (if (isPressed) 11 else 7) * d, p)
    }
}

/**
 * Picture and controls never overlap. Narrow screens stack them; wide ones (the unfolded inner
 * screen, or any phone held sideways) put the controls in a column on the right.
 */
class Shell(context: Context, private val picture: View, private val bar: View, private val controls: View) : ViewGroup(context) {
    private var side = false
    private var sideW = 0

    init { addView(picture); addView(bar); addView(controls) }

    private fun exactly(v: Int) = MeasureSpec.makeMeasureSpec(maxOf(v, 0), MeasureSpec.EXACTLY)
    private fun most(v: Int) = MeasureSpec.makeMeasureSpec(maxOf(v, 0), MeasureSpec.AT_MOST)

    override fun onMeasure(ws: Int, hs: Int) {
        val d = resources.displayMetrics.density
        val w = MeasureSpec.getSize(ws); val h = MeasureSpec.getSize(hs)
        val iw = w - paddingLeft - paddingRight; val ih = h - paddingTop - paddingBottom
        side = iw >= 600 * d
        sideW = if (side) (320 * d).toInt() else iw
        bar.measure(exactly(sideW), most(ih))
        controls.measure(exactly(sideW), most(ih - bar.measuredHeight))
        val aw = if (side) iw - sideW else iw
        val ah = if (side) ih else ih - bar.measuredHeight - controls.measuredHeight
        val tall = display?.rotation?.let { it % 2 == 0 } ?: true // the picture follows the phone's own upright
        val ratio = if (tall) 3f / 4 else 4f / 3
        val pw = minOf(aw.toFloat(), ah * ratio)
        picture.measure(exactly(pw.toInt()), exactly((pw / ratio).toInt()))
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val left = paddingLeft; val top = paddingTop
        val right = r - l - paddingRight; val bottom = b - t - paddingBottom
        val cx = right - sideW
        bar.layout(cx, top, right, top + bar.measuredHeight)
        controls.layout(cx, bottom - controls.measuredHeight, right, bottom)
        val x0 = left; val x1 = if (side) cx else right
        val y0 = if (side) top else top + bar.measuredHeight; val y1 = if (side) bottom else bottom - controls.measuredHeight
        val px = x0 + (x1 - x0 - picture.measuredWidth) / 2; val py = y0 + (y1 - y0 - picture.measuredHeight) / 2
        picture.layout(px, py, px + picture.measuredWidth, py + picture.measuredHeight)
    }
}
