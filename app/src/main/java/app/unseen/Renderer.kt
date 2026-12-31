package app.unseen

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow

/** Camera frame in, processed picture out. Everything here runs on one GL thread. */
class Renderer(private val assets: AssetManager, private val listener: Listener) {
    /** Called on the GL thread. */
    interface Listener {
        fun onPulse(bpm: Int, trace: FloatArray)
        fun onStacked(frames: Int)
        /** 48 brightness bins from dark to bright, and the share of the picture that is blown out. */
        fun onLight(bins: FloatArray, blown: Float)
        fun onRenderError(message: String)
    }

    private val thread = HandlerThread("gl").apply { start() }
    private val gl = Handler(thread.looper)

    @Volatile var strength = 0.5f
    /** 0 shows only the processed picture, 1 only the plain one. */
    @Volatile var split = 0f

    @Volatile var look = Look.NATURAL
    @Volatile var peaking = false

    private lateinit var egl: Egl
    private val programs = HashMap<String, Program>()
    private fun p(name: String) = programs.getOrPut(name) { Program(assets, name) }.use()

    private var camTex = 0
    private lateinit var input: SurfaceTexture
    private var inputSurface: Surface? = null
    private var window: EGLSurface? = null
    private var recorder: EGLSurface? = null

    private var bufW = 0; private var bufH = 0
    private var sensorSideways = true
    private var rotation = 0
    private var mode = Mode.PHOTO
    private var dead = false

    private var frame: Tex? = null
    private var result: Tex? = null
    private val texes = HashMap<String, Tex>()
    private val pairs = HashMap<String, Pair2>()
    private var history: History? = null
    private var n = 0
    private var last = 0L
    private val pulse = PulseEstimator()
    private val spread = Decorrelation()

    init {
        gl.post {
            guard {
                egl = Egl()
                check(glGetString(GL_EXTENSIONS).contains("EXT_color_buffer_float")) { "This phone's GPU has no float rendering" }
                val t = IntArray(1); glGenTextures(1, t, 0); camTex = t[0]
                input = SurfaceTexture(camTex)
                glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
                Tex.smooth(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, true)
                input.setOnFrameAvailableListener({ guard { draw() } }, gl)
            }
        }
    }

    private inline fun guard(block: () -> Unit) {
        if (dead) return
        try { block() } catch (e: Exception) {
            dead = true
            listener.onRenderError(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Prepares for a camera's frame size, then hands back the surface the camera should fill. */
    fun source(w: Int, h: Int, sideways: Boolean, ready: (Surface) -> Unit) = gl.post {
        guard {
            bufW = w; bufH = h; sensorSideways = sideways
            input.setDefaultBufferSize(w, h)
            inputSurface?.release()
            val s = Surface(input); inputSurface = s
            freeAll()
            ready(s)
        }
    }

    fun rotate(displayRotation: Int) = gl.post { if (rotation != displayRotation) { rotation = displayRotation; freeAll() } }
    fun mode(m: Mode) = gl.post { mode = m; freeAll() }
    fun restart() = gl.post { n = 0; pulse.reset(); spread.reset() }

    fun window(s: Surface) = gl.post { guard { window?.let(egl::drop); window = egl.window(s) } }

    /** Blocks until the GL thread has let go, because the surface dies when the caller returns. */
    fun windowGone() {
        val done = CountDownLatch(1)
        gl.post { if (!dead) { window?.let(egl::drop); window = null }; done.countDown() }
        done.await(1, TimeUnit.SECONDS)
    }

    fun record(s: Surface?, done: () -> Unit = {}) = gl.post {
        guard { recorder?.let(egl::drop); recorder = s?.let(egl::window) }
        done()
    }

    fun close() {
        gl.post {
            dead = true
            if (::egl.isInitialized) {
                if (::input.isInitialized) input.release()
                inputSurface?.release()
                window?.let(egl::drop); recorder?.let(egl::drop)
                egl.close()
            }
            thread.quitSafely()
        }
    }

    fun photo(done: (Bitmap?) -> Unit) = gl.post {
        val f = frame; val r = result
        if (dead || f == null || r == null || n == 0) { done(null); return@post }
        guard {
            val out = Tex(f.w, f.h, GL_RGBA8, true)
            p("present").tex("frame", f).tex("result", r).f("split", split).into(out)
            val buf = ByteBuffer.allocateDirect(f.w * f.h * 4).order(ByteOrder.nativeOrder())
            glReadPixels(0, 0, f.w, f.h, GL_RGBA, GL_UNSIGNED_BYTE, buf)
            out.free()
            val b = Bitmap.createBitmap(f.w, f.h, Bitmap.Config.ARGB_8888)
            buf.rewind(); b.copyPixelsFromBuffer(buf)
            done(Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postScale(1f, -1f) }, false))
        }
        if (dead) done(null)
    }

    private fun freeAll() {
        n = 0; last = 0L; pulse.reset(); spread.reset()
        frame?.free(); frame = null
        result?.free(); result = null
        texes.values.forEach { it.free() }; texes.clear()
        pairs.values.forEach { it.free() }; pairs.clear()
        history?.free(); history = null
    }

    private fun tex(name: String, w: Int, h: Int, format: Int, linear: Boolean = true) =
        texes.getOrPut(name) { Tex(maxOf(w, 1), maxOf(h, 1), format, linear) }

    private fun pair(name: String, w: Int, h: Int, format: Int, linear: Boolean = false) =
        pairs.getOrPut(name) { Pair2(maxOf(w, 1), maxOf(h, 1), format, linear) }

    private fun draw() {
        egl.current(window)
        input.updateTexImage()
        if (bufW == 0) return
        val m4 = FloatArray(16); input.getTransformMatrix(m4)
        val stamp = input.timestamp
        val dt = if (last == 0L) 1f / 30 else ((stamp - last) / 1e9f).coerceIn(0.001f, 0.25f)
        last = stamp

        val swap = sensorSideways != (rotation % 2 == 1)
        val w = if (swap) bufH else bufW
        val h = if (swap) bufW else bufH
        val f = frame ?: Tex(w, h, GL_RGBA8, true).also { frame = it }
        val r = result ?: Tex(w, h, GL_RGBA8, true).also { result = it }

        p("ingest").tex("cam", GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex).m4("texM", m4).m2("rot", ROT[rotation]).into(f)
        process(f, r, dt, stamp / 1e9)
        n++

        window?.let { show(it, f, r) }
        recorder?.let {
            egl.current(it)
            show(it, f, r) { egl.time(it, System.nanoTime()) }
        }
    }

    private fun show(s: EGLSurface, f: Tex, r: Tex, beforeSwap: () -> Unit = {}) {
        val (w, h) = egl.size(s)
        p("present").tex("frame", f).tex("result", r).f("split", split).into(0, w, h)
        beforeSwap()
        egl.swap(s)
    }

    private fun process(f: Tex, r: Tex, dt: Float, now: Double) {
        val k = strength
        when (mode) {
            Mode.PHOTO -> {
                p("viewfinder").tex("frame", f).f("px", 1f / f.w, 1f / f.h).v4("lookA", look.a).f("mono", if (look.mono) 1f else 0f)
                    .f("peak", if (peaking && recorder == null) 1f else 0f).f("zebra", if (recorder == null) 1f else 0f).into(r)
                if (n % 6 == 0) meterLight(f)
            }
            Mode.PULSE -> {
                val d2 = shrink(f)
                val band = band("a", d2, 3f, 0.7f, dt)
                p("pulse").tex("frame", f).tex("band", band).f("k", k).into(r)
                meterPulse(d2, now)
            }
            Mode.TREMOR -> {
                val d2 = shrink(f)
                val fine = band("a", texes.getValue("d1"), 12f, 0.5f, dt)
                val coarse = band("b", d2, 12f, 0.5f, dt)
                p("tremor").tex("frame", f).tex("band", fine).tex("band2", coarse).f("k", k).into(r)
            }
            Mode.MOTION -> {
                shrink(f)
                val d1 = texes.getValue("d1")
                val bg = pair("bg", d1.w, d1.h, GL_RGBA32F)
                lowpass(d1, bg, 0.5f, dt)
                val heat = pair("heat", d1.w, d1.h, GL_RGBA16F, linear = true)
                p("heat").tex("now", d1).tex("bg", bg.read).tex("state", heat.read)
                    .f("decay", exp(-dt / 0.6f)).f("k", k).into(heat.write)
                heat.flip()
                p("motion").tex("frame", f).tex("heat", heat.read).into(r)
            }
            Mode.VANISH -> {
                val s = pair("bg", f.w, f.h, GL_RGBA32F)
                val step = 30f * dt * (0.3f + 2.7f * k) / 255f
                p("vanish").tex("frame", f).tex("state", s.read).f("n", n.toFloat()).f("stepSize", step).into(s.write)
                s.flip()
                p("copy").tex("src", s.read).into(r)
            }
            Mode.SLICE, Mode.ECHO -> {
                val tall = f.h >= f.w
                val hist = history ?: History(if (tall) 720 else 960, if (tall) 960 else 720).also { history = it }
                val fbo = hist.next()
                p("copy").tex("src", f).into(fbo, hist.w, hist.h)
                val q = if (mode == Mode.SLICE) p("slice").f("span", 6f + 82f * k) else p("echo").tex("frame", f).f("gap", 2f + 26f * k)
                q.tex("hist", GL_TEXTURE_2D_ARRAY, hist.id).f("head", hist.head.toFloat()).f("count", hist.count.toFloat()).into(r)
            }
            Mode.HIDDEN -> {
                if (n % 4 == 0) {
                    val s = tex("sample", 64, 64, GL_RGBA16F)
                    p("copy").tex("src", f).into(s)
                    spread.update(readFloats(s, 0, 0, 64, 64), 64 * 64)
                }
                p("hidden").tex("frame", f).m3("M", spread.matrix).v3("mean", spread.mean).f("k", k).into(r)
            }
            Mode.DARK -> {
                val s = pair("stack", f.w, f.h, GL_RGBA32F)
                p("stack").tex("frame", f).tex("state", s.read).f("limit", STACK).f("reset", if (n == 0) 1f else 0f).into(s.write)
                s.flip()
                p("dark").tex("stack", s.read).f("gain", 2f.pow(6f * k)).into(r)
                if (n % 5 == 0) listener.onStacked(minOf(n + 1, STACK.toInt()))
            }
            Mode.DOG -> p("dog").tex("frame", f).f("px", 1f / f.w, 1f / f.h).f("k", k).into(r)
        }
    }

    /** Builds the 1/4 and 1/16 size pictures and returns the smaller one. */
    private fun shrink(f: Tex): Tex {
        val d1 = tex("d1", f.w / 4, f.h / 4, GL_RGBA16F)
        val d2 = tex("d2", f.w / 16, f.h / 16, GL_RGBA32F, linear = false)
        p("down").tex("src", f).f("px", 1f / f.w, 1f / f.h).into(d1)
        p("down").tex("src", d1).f("px", 1f / d1.w, 1f / d1.h).into(d2)
        return d2
    }

    private fun lowpass(src: Tex, state: Pair2, hz: Float, dt: Float) {
        val a = if (n == 0) 1f else (1 - exp(-2 * PI * hz * dt)).toFloat()
        p("lowpass").tex("src", src).tex("state", state.read).f("a", a).into(state.write)
        state.flip()
    }

    private fun band(name: String, src: Tex, hi: Float, lo: Float, dt: Float): Tex {
        val fast = pair("fast$name", src.w, src.h, GL_RGBA32F)
        val slow = pair("slow$name", src.w, src.h, GL_RGBA32F)
        lowpass(src, fast, hi, dt); lowpass(src, slow, lo, dt)
        return tex("band$name", src.w, src.h, GL_RGBA16F).also {
            p("band").tex("fast", fast.read).tex("slow", slow.read).into(it)
        }
    }

    private fun meterPulse(d2: Tex, now: Double) {
        val w = d2.w / 3; val h = d2.h / 3
        val v = readFloats(d2, w, h, w, h)
        val c = DoubleArray(3)
        for (i in 0 until w * h) for (j in 0..2) c[j] += v[i * 4 + j] / (w * h).toDouble()
        pulse.add(now, c[0], c[1], c[2])
        if (n % 3 == 0) listener.onPulse(pulse.bpm, pulse.trace)
    }

    private fun meterLight(f: Tex) {
        val s = tex("sample", 64, 64, GL_RGBA16F)
        p("copy").tex("src", f).into(s)
        val v = readFloats(s, 0, 0, 64, 64)
        val bins = FloatArray(48); var blown = 0
        for (i in 0 until 64 * 64) {
            val r = v[i * 4]; val g = v[i * 4 + 1]; val b = v[i * 4 + 2]
            bins[((r * .25f + g * .65f + b * .1f) * 47.99f).toInt().coerceIn(0, 47)]++
            if (maxOf(r, g, b) > .985f) blown++
        }
        listener.onLight(bins, blown / 4096f)
    }

    private fun readFloats(t: Tex, x: Int, y: Int, w: Int, h: Int): FloatArray {
        glBindFramebuffer(GL_FRAMEBUFFER, t.fbo)
        val b = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder())
        glReadPixels(x, y, w, h, GL_RGBA, GL_FLOAT, b)
        return FloatArray(w * h * 4).also { b.asFloatBuffer().get(it) }
    }

    private companion object {
        const val STACK = 64f
        /** Screen direction to picture direction, per Surface.ROTATION_*, column-major. */
        val ROT = arrayOf(
            floatArrayOf(1f, 0f, 0f, 1f), floatArrayOf(0f, -1f, 1f, 0f),
            floatArrayOf(-1f, 0f, 0f, -1f), floatArrayOf(0f, 1f, -1f, 0f),
        )
    }
}
