package app.unseen

import android.content.res.AssetManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30.*
import android.view.Surface

class Egl {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext
    private val idle: EGLSurface

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE,
        )
        val out = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, out, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        config = out[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        idle = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        current(null)
    }

    fun window(s: Surface): EGLSurface? =
        EGL14.eglCreateWindowSurface(display, config, s, intArrayOf(EGL14.EGL_NONE), 0)
            .takeIf { it != EGL14.EGL_NO_SURFACE }

    fun current(s: EGLSurface?): Boolean = (s ?: idle).let { EGL14.eglMakeCurrent(display, it, it, context) }
    fun swap(s: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, s)
    fun time(s: EGLSurface, ns: Long) { EGLExt.eglPresentationTimeANDROID(display, s, ns) }
    fun size(s: EGLSurface): Pair<Int, Int> {
        val v = IntArray(2)
        EGL14.eglQuerySurface(display, s, EGL14.EGL_WIDTH, v, 0)
        EGL14.eglQuerySurface(display, s, EGL14.EGL_HEIGHT, v, 1)
        return v[0] to v[1]
    }
    fun drop(s: EGLSurface) { current(null); EGL14.eglDestroySurface(display, s) }
    fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, idle)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }
}

/** A texture that can be drawn into. */
class Tex(val w: Int, val h: Int, format: Int, linear: Boolean) {
    val id: Int; val fbo: Int
    init {
        val t = IntArray(1)
        glGenTextures(1, t, 0); id = t[0]
        glBindTexture(GL_TEXTURE_2D, id)
        glTexStorage2D(GL_TEXTURE_2D, 1, format, w, h)
        smooth(GL_TEXTURE_2D, linear)
        if (format == GL_R16UI) fbo = 0 // sensor data is only ever read; a colour clear on whole numbers is undefined
        else {
            glGenFramebuffers(1, t, 0); fbo = t[0]
            glBindFramebuffer(GL_FRAMEBUFFER, fbo)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, id, 0)
            val s = glCheckFramebufferStatus(GL_FRAMEBUFFER)
            check(s == GL_FRAMEBUFFER_COMPLETE) { "This phone's GPU can't draw to format 0x${format.toString(16)}" }
            glClearColor(0f, 0f, 0f, 0f); glClear(GL_COLOR_BUFFER_BIT)
        }
    }
    fun free() { glDeleteTextures(1, intArrayOf(id), 0); glDeleteFramebuffers(1, intArrayOf(fbo), 0) }

    companion object {
        fun smooth(target: Int, linear: Boolean) {
            val f = if (linear) GL_LINEAR else GL_NEAREST
            glTexParameteri(target, GL_TEXTURE_MIN_FILTER, f); glTexParameteri(target, GL_TEXTURE_MAG_FILTER, f)
            glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        }
    }
}

/** Two textures that take turns, for state that depends on its own past. */
class Pair2(w: Int, h: Int, format: Int, linear: Boolean) {
    private val t = arrayOf(Tex(w, h, format, linear), Tex(w, h, format, linear))
    private var i = 0
    val read get() = t[i]
    val write get() = t[1 - i]
    fun flip() { i = 1 - i }
    fun free() = t.forEach { it.free() }
}

/** The last [DEPTH] frames, kept on the GPU. */
class History(val w: Int, val h: Int) {
    val id: Int
    private val fbo: Int
    var head = -1; private set
    var count = 0; private set
    init {
        val t = IntArray(1)
        glGenTextures(1, t, 0); id = t[0]
        glBindTexture(GL_TEXTURE_2D_ARRAY, id)
        glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, GL_RGBA8, w, h, DEPTH)
        Tex.smooth(GL_TEXTURE_2D_ARRAY, true)
        glGenFramebuffers(1, t, 0); fbo = t[0]
    }
    fun next(): Int {
        head = (head + 1) % DEPTH; count = minOf(count + 1, DEPTH)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, id, 0, head)
        return fbo
    }
    fun free() { glDeleteTextures(1, intArrayOf(id), 0); glDeleteFramebuffers(1, intArrayOf(fbo), 0) }
    companion object { const val DEPTH = 90 }
}

class Program(assets: AssetManager, private val name: String) {
    private val id = glCreateProgram()
    private val slots = HashMap<String, Int>()
    private var unit = 0

    init {
        fun compile(type: Int, file: String) {
            val s = glCreateShader(type)
            fun text(f: String) = assets.open("shaders/$f").bufferedReader().use { it.readText() }
            glShaderSource(s, text(file).let { t -> if ("//#include look" in t) t.replace("//#include look", text("look.glsl")) else t })
            glCompileShader(s)
            val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == GL_TRUE) { "$file: ${glGetShaderInfoLog(s)}" }
            glAttachShader(id, s)
        }
        compile(GL_VERTEX_SHADER, "quad.vert"); compile(GL_FRAGMENT_SHADER, "$name.frag")
        glLinkProgram(id)
        val ok = IntArray(1); glGetProgramiv(id, GL_LINK_STATUS, ok, 0)
        check(ok[0] == GL_TRUE) { "$name: ${glGetProgramInfoLog(id)}" }
    }

    private fun at(n: String) = slots.getOrPut(n) { glGetUniformLocation(id, n) }
    fun use(): Program { glUseProgram(id); unit = 0; return this }
    fun tex(n: String, t: Tex) = tex(n, GL_TEXTURE_2D, t.id)
    fun tex(n: String, target: Int, t: Int): Program {
        glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(target, t); glUniform1i(at(n), unit++); return this
    }
    fun f(n: String, v: Float): Program { glUniform1f(at(n), v); return this }
    fun f(n: String, x: Float, y: Float): Program { glUniform2f(at(n), x, y); return this }
    fun i(n: String, v: Int): Program { glUniform1i(at(n), v); return this }
    fun i4(n: String, v: IntArray): Program { glUniform4iv(at(n), 1, v, 0); return this }
    fun v4(n: String, v: FloatArray): Program { glUniform4fv(at(n), 1, v, 0); return this }
    fun v3(n: String, v: FloatArray): Program { glUniform3fv(at(n), 1, v, 0); return this }
    fun m2(n: String, v: FloatArray): Program { glUniformMatrix2fv(at(n), 1, false, v, 0); return this }
    fun m3(n: String, v: FloatArray): Program { glUniformMatrix3fv(at(n), 1, false, v, 0); return this }
    fun m4(n: String, v: FloatArray): Program { glUniformMatrix4fv(at(n), 1, false, v, 0); return this }
    fun into(t: Tex) = into(t.fbo, t.w, t.h)
    fun into(fbo: Int, w: Int, h: Int) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glViewport(0, 0, w, h)
        if (strict) glGetError().let { check(it == 0) { "before $name: 0x${it.toString(16)}" } }
        glDrawArrays(GL_TRIANGLES, 0, 3)
        if (strict) glGetError().let { check(it == 0) { "$name: 0x${it.toString(16)}" } }
    }

    companion object {
        /** Checks every step, which stalls the GPU; for tests only. */
        var strict = false
    }
}
