package app.unseen

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.media.Image
import android.opengl.GLES30.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log2
import kotlin.math.sqrt

/** One untouched sensor frame, on loan from the camera until closed. */
class Plate(val width: Int, val height: Int, val stride: Int, val data: ByteBuffer, val close: () -> Unit = {}) {
    constructor(i: Image) : this(i.width, i.height, i.planes[0].rowStride, i.planes[0].buffer, i::close)
}

/** A burst of untouched sensor frames plus everything needed to interpret them. */
class Shot(
    val images: List<Plate>,
    val cfa: IntArray, val black: FloatArray, val white: Float,
    val noise: FloatArray,
    val wb: FloatArray,
    /** Row-major, white-balanced sensor colour to linear sRGB. */
    val ccm: FloatArray,
    /** r, g, b, 1 for each cell. */
    val shading: FloatArray, val shadingW: Int, val shadingH: Int,
    /** Stops the burst was held back to protect highlights. */
    val heldBack: Float,
    val evBias: Float,
    val colorMatrix: FloatArray, val illuminant: Int, val neutral: FloatArray,
    /** How much of the sensor picture to keep, for zoom beyond the lens. */
    val zoomCrop: Float,
    val iso: Int, val seconds: Double, val aperture: Float, val focal: Float,
    val degrees: Int,
    val look: Look, val frame: Frame, val fine: Boolean, val wantDng: Boolean,
)

class Print(val bitmap: Bitmap, val glow: Bitmap?, val frames: Int)

/** Aligns, merges and develops RAW bursts on its own GPU context, so the viewfinder keeps running. */
class Darkroom(private val assets: AssetManager, private val dng: (Shot, Int, Int, (((ByteArray, Int) -> Unit) -> Unit)) -> Unit) {
    private val thread = HandlerThread("darkroom").apply { start() }
    private val handler = Handler(thread.looper)
    private var egl: Egl? = null
    /** Milliseconds the last photo took. */
    @Volatile var lastTime = 0L; private set
    private val programs = HashMap<String, Program>()
    private val live = HashSet<Tex>()
    private fun p(n: String) = programs.getOrPut(n) { Program(assets, n) }.use()
    private fun tex(w: Int, h: Int, f: Int = GL_RGBA16F, linear: Boolean = true) = Tex(w, h, f, linear).also { live += it }
    private fun drop(t: Tex) { if (live.remove(t)) t.free() }

    /** [loaded] fires once the camera has its memory back and can shoot again. */
    fun develop(shot: Shot, loaded: () -> Unit = {}, done: (Result<Print>) -> Unit) = handler.post {
        val r = runCatching {
            if (egl == null) egl = Egl()
            if (shot.images[0].width % 2 != 0) glPixelStorei(GL_UNPACK_ALIGNMENT, 2)
            work(shot, loaded)
        }
        shot.images.forEach { runCatching { it.close() } }
        live.toList().forEach(::drop)
        r.exceptionOrNull()?.let { Log.e("Unseen", "darkroom", it) }
        done(r)
    }

    fun close() { handler.post { egl?.close(); thread.quitSafely() } }

    private fun mosaic(q: Program, s: Shot) = q.i4("cfa", s.cfa).v4("black", s.black).f("white", s.white)

    private fun work(s: Shot, loaded: () -> Unit): Print {
        val began = System.nanoTime()
        val w = s.images[0].width; val h = s.images[0].height
        // Copied out first, so the camera gets its memory back at once and the GPU never reads camera memory.
        val stage = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder())
        val raws = s.images.map { im ->
            stage.clear()
            val from = im.data.duplicate()
            if (im.stride == w * 2) stage.put(from.limit(minOf(from.limit(), w * h * 2)) as ByteBuffer)
            else for (y in 0 until h) { from.limit(y * im.stride + w * 2).position(y * im.stride); stage.put(from) }
            stage.rewind()
            im.close()
            tex(w, h, GL_R16UI, false).also {
                glBindTexture(GL_TEXTURE_2D, it.id)
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED_INTEGER, GL_UNSIGNED_SHORT, stage)
            }
        }
        loaded()
        glGetError().let { check(it == GL_NO_ERROR) { "the graphics chip refused this burst (0x${it.toString(16)})" } }
        fun guide(r: Tex): List<Tex> {
            val g = tex(w / 2, h / 2); mosaic(p("raw_guide").tex("raw", r), s).into(g)
            val a = tex(g.w / 4, g.h / 4); p("raw_shrink").tex("src", g).into(a)
            val b = tex(a.w / 4, a.h / 4); p("raw_shrink").tex("src", a).into(b)
            return listOf(g, a, b)
        }

        // Pressing the shutter shakes the phone, so the sharpest early frame leads, not simply the first.
        var lead = 0; var crispest = -1f
        for (i in 0 until minOf(4, raws.size)) {
            val g = guide(raws[i]); val t = tex(32, 24)
            p("raw_sharp").tex("src", g[0]).f("cells", 32f, 24f).into(t)
            val v = floats(t, 0, 24); var sum = 0f
            for (k in v.indices step 4) sum += v[k]
            if (sum > crispest * 1.03f) { crispest = sum; lead = i }
            drop(t); g.forEach(::drop)
        }
        val ref = guide(raws[lead])
        val shape = tex(w / 2, h / 2)
        p("raw_shape").tex("ref", ref[0]).f("noise", s.noise[0], s.noise[1]).f("sigma", .3f, .9f).into(shape)

        class Helper(val raw: Tex, val flow: Tex, val trust: Tex)
        val helpers = raws.filterIndexed { i, _ -> i != lead }.map { r ->
            val alt = guide(r)
            var flow: Tex? = null
            for ((level, reach) in listOf(2 to 4, 1 to 3, 0 to 2)) {
                val o = tex((ref[level].w + 7) / 8, (ref[level].h + 7) / 8)
                p("raw_align").tex("ref", ref[level]).tex("alt", alt[level]).tex("prev", flow ?: ref[level])
                    .f("up", if (flow == null) 0f else 4f).i("radius", reach).f("fine", if (level == 0) 1f else 0f).into(o)
                flow?.let(::drop); flow = o
            }
            val trust = tex(w / 2, h / 2, GL_R16F)
            p("raw_trust").tex("ref", ref[0]).tex("alt", alt[0]).tex("flow", flow!!).f("noise", s.noise[0], s.noise[1]).into(trust)
            alt.forEach(::drop)
            glFlush()
            Helper(r, flow, trust)
        }

        // Tone: find the scene's range, then decide how far to open shadows and hold highlights.
        val shading = tex(s.shadingW, s.shadingH)
        glBindTexture(GL_TEXTURE_2D, shading.id)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, s.shadingW, s.shadingH, GL_RGBA, GL_FLOAT,
            ByteBuffer.allocateDirect(s.shading.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(s.shading).apply { rewind() })
        val lum = FloatArray(3) { c -> .2126f * s.ccm[c] + .7152f * s.ccm[3 + c] + .0722f * s.ccm[6 + c] }
        val light = tex(ref[1].w, ref[1].h)
        p("raw_light").tex("src", ref[1]).tex("shading", shading).v3("wb", s.wb).v3("lum", lum).into(light)
        fun blur(t: Tex): Tex {
            val a = tex(t.w, t.h); p("raw_box").tex("src", t).f("dir", 1f / t.w, 0f).into(a)
            val b = tex(t.w, t.h); p("raw_box").tex("src", a).f("dir", 0f, 1f / t.h).into(b)
            drop(a); return b
        }
        val soft = blur(light)
        val fit = tex(light.w, light.h); p("raw_fit").tex("src", soft).into(fit)
        val base = blur(fit)
        val small = tex(64, 48); p("copy").tex("src", light).into(small)
        val l = floats(small, 0, 48).let { v -> FloatArray(64 * 48) { v[it * 4] } }.apply { sort() }
        fun at(q: Float) = l[(q * (l.size - 1)).toInt()]
        val mid = -2.47f
        val open = s.heldBack + (.3f * (-2.7f - (at(.5f) + s.heldBack))).coerceIn(-.6f, .8f) + .3f * s.evBias
        val hold = (2.0f / (at(.995f) + open - mid).coerceAtLeast(.1f)).coerceIn(.42f, 1f)
        val lift = (4f / (mid - at(.03f) - open).coerceAtLeast(.1f)).coerceIn(.5f, 1f)

        // What to keep of the sensor picture, in sensor pixels.
        var cw = w / s.zoomCrop; var ch = h / s.zoomCrop
        if (cw / ch > s.frame.ratio) cw = ch * s.frame.ratio else ch = cw / s.frame.ratio
        val scale = (if (s.fine) 2f else (3600f / cw).coerceIn(1f, 2f))
        val outW = (cw * scale).toInt() / 8 * 8; val outH = (ch * scale).toInt() / 8 * 8
        val x0 = (w - outW / scale) / 2; val y0 = (h - outH / scale) / 2

        val pad = 8
        val sum = tex(outW, STRIP + 2 * pad, linear = false); val weight = tex(outW, STRIP + 2 * pad, linear = false)
        val lin = tex(outW, STRIP + 2 * pad, linear = false)
        val both = IntArray(1); glGenFramebuffers(1, both, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, both[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, sum.id, 0)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, weight.id, 0)
        glDrawBuffers(2, intArrayOf(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1), 0)

        fun merge(y: Int) {
            glBindFramebuffer(GL_FRAMEBUFFER, both[0]); glClearColor(0f, 0f, 0f, 0f); glClear(GL_COLOR_BUFFER_BIT)
            glEnable(GL_BLEND); glBlendFunc(GL_ONE, GL_ONE)
            fun add(r: Tex, flow: Tex, trust: Tex, isRef: Boolean) =
                mosaic(p("raw_gather").tex("raw", r).tex("flow", flow).tex("trust", trust).tex("shape", shape), s)
                    .f("scale", scale).f("isRef", if (isRef) 1f else 0f).f("origin", x0, y0 + (y - pad) / scale).into(both[0], sum.w, sum.h)
            add(raws[lead], ref[2], ref[2], true)
            helpers.forEach { add(it.raw, it.flow, it.trust, false) }
            glDisable(GL_BLEND)
            p("raw_resolve").tex("sum", sum).tex("weight", weight).into(lin)
        }

        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val gw = outW / 4; val gh = outH / 4
        val glow = IntArray(gw * gh); var glows = false
        val strip = tex(outW, STRIP, GL_RGBA8, false)
        val buf = ByteBuffer.allocateDirect(outW * STRIP * 4).order(ByteOrder.LITTLE_ENDIAN)
        val ints = IntArray(outW * STRIP)
        val ccm = FloatArray(9) { s.ccm[(it % 3) * 3 + it / 3] }
        var y = 0
        while (y < outH) {
            val rows = minOf(STRIP, outH - y)
            merge(y)
            p("raw_finish").tex("lin", lin).tex("shading", shading).tex("base", base)
                .f("origin", x0, y0 + y / scale).f("size", w.toFloat(), h.toFloat()).f("noise", s.noise[0], s.noise[1])
                .f("scale", scale).f("ev", open).f("lift", lift).f("hold", hold)
                .f("quiet", 1.1f / sqrt(raws.size * .8f)).f("crisp", if (scale > 1.2f) .9f else .5f).i("pad", pad)
                .v3("wb", s.wb).m3("ccm", ccm).v4("lookA", s.look.a).f("mono", if (s.look.mono) 1f else 0f).into(strip)
            buf.clear(); glReadPixels(0, 0, outW, rows, GL_RGBA, GL_UNSIGNED_BYTE, buf)
            buf.asIntBuffer().get(ints, 0, outW * rows)
            for (i in 0 until outW * rows) {
                val v = ints[i] // little-endian RGBA is 0xAABBGGRR
                val a = v ushr 24
                val gx = i % outW; val gy = y + i / outW
                if (gx and 3 == 1 && gy and 3 == 1) { glow[gy / 4 * gw + gx / 4] = -0x1000000 or (a * 0x10101); if (a > 8) glows = true }
                ints[i] = -0x1000000 or ((v and 0xFF) shl 16) or (v and 0xFF00) or ((v ushr 16) and 0xFF)
            }
            bitmap.setPixels(ints, 0, outW, 0, y, outW, rows)
            y += rows
        }
        bitmap.setColorSpace(ColorSpace.get(ColorSpace.Named.DISPLAY_P3)) // re-labels; the pixels already are P3
        bitmap.setHasAlpha(false)
        glGetError().let { check(it == GL_NO_ERROR) { "the graphics chip gave up (0x${it.toString(16)})" } }

        if (s.wantDng) {
            val gain = 1f / shadingPeak(s)
            val out = tex(outW, STRIP, linear = false)
            dng(s, outW, outH) { write ->
                var row = 0; val bytes = ByteArray(outW * STRIP * 6)
                while (row < outH) {
                    val rows = minOf(STRIP, outH - row)
                    merge(row)
                    p("raw_dng").tex("lin", lin).tex("shading", shading).f("origin", x0, y0 + row / scale).f("size", w.toFloat(), h.toFloat())
                        .f("scale", scale).f("gain", gain).i("pad", pad).into(out)
                    val v = floats(out, 0, rows); var k = 0
                    for (i in 0 until outW * rows) for (c in 0..2) {
                        val q = (v[i * 4 + c] * 65535f + .5f).toInt()
                        bytes[k++] = q.toByte(); bytes[k++] = (q shr 8).toByte()
                    }
                    write(bytes, k)
                    row += rows
                }
            }
        }
        glDeleteFramebuffers(1, both, 0)
        lastTime = (System.nanoTime() - began) / 1_000_000
        Log.i("Unseen", "developed ${raws.size} frames ${w}x$h to ${outW}x$outH in ${(System.nanoTime() - began) / 1_000_000} ms; " +
            "lead $lead open %.2f lift %.2f hold %.2f range %.1f stops".format(open, lift, hold, at(.995f) - at(.03f)))
        return Print(bitmap, if (glows) Bitmap.createBitmap(glow, gw, gh, Bitmap.Config.ARGB_8888) else null, raws.size)
    }

    private fun floats(t: Tex, y: Int, rows: Int): FloatArray {
        glBindFramebuffer(GL_FRAMEBUFFER, t.fbo)
        val b = ByteBuffer.allocateDirect(t.w * rows * 16).order(ByteOrder.nativeOrder())
        glReadPixels(0, y, t.w, rows, GL_RGBA, GL_FLOAT, b)
        return FloatArray(t.w * rows * 4).also { b.asFloatBuffer().get(it) }
    }

    companion object {
        private const val STRIP = 256
        fun shadingPeak(s: Shot) = s.shading.max().coerceAtLeast(1f)
        /** Stops a RAW editor must add back to match the exposure as metered. */
        fun baseline(s: Shot) = s.heldBack + log2(shadingPeak(s))
    }
}
