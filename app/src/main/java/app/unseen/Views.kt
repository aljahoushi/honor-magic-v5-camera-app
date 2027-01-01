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

    /** Photo framing: composition grid, crop, histogram and level. */
    var framing = false
        set(v) { field = v; invalidate() }
    var frame = Frame.FULL
        set(v) { field = v; invalidate() }
    var bins = FloatArray(0)
    /** Degrees off level, or null when the phone points up or down. */
    var tilt: Float? = null

    var onSplit: (Float) -> Unit = {}
    /** Where on the picture, 0..1 from the top left. */
    var onTap: (Float, Float) -> Unit = { _, _ -> }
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

    override fun performClick(): Boolean { super.performClick()
        val x = if (downX in 1f..width - 1f) downX else width / 2f; val y = if (downY in 1f..height - 1f) downY else height / 2f
        if (framing) { ringX = x; ringY = y; ringOn = true; removeCallbacks(ringOff); postDelayed(ringOff, 1400); invalidate() }
        onTap(x / width, y / height)
        return true
    }

    private var ringX = 0f; private var ringY = 0f; private var ringOn = false
    private val ringOff = Runnable { ringOn = false; invalidate() }

    private val hair = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF; strokeWidth = d }
    private val cover = Paint().apply { color = 0xD90B0C0E.toInt() }
    private val bar = Paint().apply { color = 0xCCF2F0EA.toInt() }

    private fun drawFraming(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val tall = h > w; val long = maxOf(w, h); val short = minOf(w, h)
        var l = long; var s = short
        if (l / s > frame.ratio) l = s * frame.ratio else s = l / frame.ratio
        val fw = if (tall) s else l; val fh = if (tall) l else s
        val x = (w - fw) / 2; val y = (h - fh) / 2
        if (y > 1) { c.drawRect(0f, 0f, w, y, cover); c.drawRect(0f, h - y, w, h, cover) }
        if (x > 1) { c.drawRect(0f, 0f, x, h, cover); c.drawRect(w - x, 0f, w, h, cover) }
        for (i in 1..2) {
            c.drawLine(x + fw * i / 3, y, x + fw * i / 3, y + fh, hair); c.drawLine(x, y + fh * i / 3, x + fw, y + fh * i / 3, hair)
        }
        tilt?.let {
            val flat = abs(it) < 0.7f
            line.color = if (flat) SODIUM else BONE
            c.save(); c.rotate(if (flat) 0f else -it, w / 2, h / 2)
            c.drawLine(w / 2 - 44 * d, h / 2, w / 2 + 44 * d, h / 2, line); c.restore()
            line.color = BONE
        }
        if (bins.isNotEmpty()) {
            val hw = 96 * d; val hh = 40 * d; val left = w - hw - 12 * d; val base = 12 * d + hh
            c.drawRect(left - 4 * d, 8 * d, left + hw + 4 * d, base + 4 * d, shade)
            val top = bins.max().coerceAtLeast(1f); val bw = hw / bins.size
            bins.forEachIndexed { i, v -> val t = kotlin.math.sqrt(v / top) * hh; c.drawRect(left + i * bw, base - t, left + (i + 1) * bw, base, bar) }
        }
    }

    override fun onDraw(c: Canvas) {
        if (framing) drawFraming(c)
        if (ringOn) { wave.color = SODIUM; c.drawCircle(ringX, ringY, 30 * d, wave) }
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
