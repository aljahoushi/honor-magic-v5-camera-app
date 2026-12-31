package app.unseen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.CameraCharacteristics.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs
import kotlin.math.hypot

/** One choice on the lens row: a camera, or a zoom step on a camera that switches lenses itself. */
data class Lens(val id: String, val zoom: Float, val factor: Float) {
    val label: String get() = if (factor < 1) "%.1f×".format(factor).replace("0.", ".") else "%.1f×".format(factor).replace(".0", "")
}

class CameraRig(context: Context, private val renderer: Renderer, private val onError: (String) -> Unit) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    private val known = java.util.concurrent.ConcurrentHashMap<String, CameraCharacteristics>()
    val back: List<Lens> = findLenses()
    val front: List<Lens> = ids(LENS_FACING_FRONT).map { Lens(it, 1f, 1f) }

    // All state below is only touched on the camera thread.
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var target: Surface? = null
    private var raw: ImageReader? = null
    private var lens: Lens? = null
    private var mode = Mode.PULSE
    private var torch = false
    private var wantRaw = false
    private var zoom = 1f
    private var locked = false
    private var meteredIso = 400
    private var meteredTime = 10_000_000L
    private var generation = 0

    private fun ids(facing: Int) = manager.cameraIdList.filter { chars(it).get(LENS_FACING) == facing }
    /** Each lookup is a round trip to the camera service, and the answers never change. */
    fun chars(id: String): CameraCharacteristics = known.getOrPut(id) { manager.getCameraCharacteristics(id) }
    fun has(id: String, cap: Int) = chars(id).get(REQUEST_AVAILABLE_CAPABILITIES)?.contains(cap) == true
    fun rawSize(id: String): Size? = if (!has(id, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) null else
        chars(id).get(SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
    fun hasTorch(id: String) = chars(id).get(FLASH_INFO_AVAILABLE) == true
    fun zoomRange(id: String): Range<Float> = chars(id).get(CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)

    /** Tangent of half the view angle; smaller means more reach. */
    private fun view(id: String): Float? {
        val c = chars(id)
        val s = c.get(SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val f = c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.takeIf { it > 0 } ?: return null
        return hypot(s.width, s.height) / 2 / f
    }

    private fun findLenses(): List<Lens> {
        val ids = ids(LENS_FACING_BACK)
        val main = ids.firstOrNull() ?: return emptyList()
        val out = ArrayList<Lens>()
        val base = view(main)
        fun add(l: Lens) { if (out.none { abs(it.factor / l.factor - 1) < 0.2f }) out += l }
        add(Lens(main, 1f, 1f))
        // Real separate lenses first; zoom steps on the main camera fill whatever is missing.
        for (id in ids.drop(1)) {
            if (!has(id, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
            val v = view(id) ?: continue
            if (base != null) add(Lens(id, 1f, Math.round(base / v * 10) / 10f))
        }
        val z = zoomRange(main)
        if (z.lower < 0.95f) add(Lens(main, z.lower, z.lower))
        if (z.upper >= 3f) add(Lens(main, 3f, 3f))
        return out.sortedBy { it.factor }
    }

    fun start(l: Lens, m: Mode, rawOn: Boolean) = handler.post {
        mode = m; zoom = l.zoom
        if (device != null && lens?.id == l.id && wantRaw == rawOn) { lens = l; meter(); return@post }
        lens = l; wantRaw = rawOn
        shut(); open(l.id)
    }

    fun mode(m: Mode) = handler.post { mode = m; meter() }
    fun torch(on: Boolean) = handler.post { torch = on; meter() }
    fun zoomBy(f: Float) = handler.post {
        val l = lens ?: return@post
        val z = zoomRange(l.id)
        zoom = (zoom * f).coerceIn(z.lower, z.upper)
        push()
    }

    fun stop() = handler.post { shut() }
    fun close() { handler.post { shut(); thread.quitSafely() } }

    private fun shut() {
        generation++
        session = null
        device?.close(); device = null
        raw?.close(); raw = null
    }

    @SuppressLint("MissingPermission") // MainActivity only starts the rig once permission is granted
    private fun open(id: String) {
        val mine = generation
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    if (mine != generation) { c.close(); return }
                    device = c
                    val size = previewSize(id)
                    val angle = chars(id).get(SENSOR_ORIENTATION) ?: 90
                    renderer.source(size.width, size.height, angle % 180 != 0) { s ->
                        handler.post { if (mine == generation) { target = s; configure(c, id) } }
                    }
                }
                override fun onDisconnected(c: CameraDevice) {
                    c.close(); if (mine == generation) { device = null; session = null; onError("Another app took the camera. Reopen Unseen to get it back.") }
                }
                override fun onError(c: CameraDevice, e: Int) {
                    c.close(); if (mine == generation) { device = null; session = null; onError("The camera stopped (code $e). Close other camera apps and reopen Unseen.") }
                }
            }, handler)
        } catch (e: Exception) { onError("Couldn't open this camera: ${e.message}") }
    }

    private fun previewSize(id: String): Size {
        val all = chars(id).get(SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(SurfaceTexture::class.java)
        val fits = all.filter { it.width <= 1920 && it.height <= 1440 }.ifEmpty { listOf(all.minBy { it.width * it.height }) }
        return fits.filter { abs(it.width * 3 - it.height * 4) < 16 }.ifEmpty { fits }.maxBy { it.width * it.height }
    }

    private fun configure(c: CameraDevice, id: String) {
        val mine = generation
        val outs = arrayListOf(OutputConfiguration(target!!))
        if (wantRaw) rawSize(id)?.let {
            raw = ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 2)
            outs += OutputConfiguration(raw!!.surface)
        }
        try {
            c.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { if (mine == generation) { session = s; meter() } }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (mine == generation) onError(if (wantRaw) "This lens refuses RAW together with the live picture. Turn RAW off." else "This lens refused to start.")
                    }
                }))
        } catch (e: Exception) { onError("Couldn't start this lens: ${e.message}") }
    }

    /** Lets the camera judge the light, then freezes it if the current mode needs a steady picture. */
    fun remeter() = handler.post { meter() }

    /** Frames from before the light settled would poison anything that averages over time. */
    private val settled = Runnable { renderer.restart() }
    private val lock = Runnable {
        locked = true; push()
        handler.postDelayed(settled, if (mode == Mode.DARK) 600 else 150) // manual exposure takes a few long frames to arrive
    }

    private fun meter() {
        handler.removeCallbacks(lock); handler.removeCallbacks(settled)
        locked = false
        push()
        if (mode.lockExposure || mode == Mode.DARK) handler.postDelayed(lock, 1200)
    }

    private fun push() {
        val s = session ?: return
        try {
            val r = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            r.addTarget(target!!)
            dress(r)
            s.setRepeatingRequest(r.build(), watcher, handler)
        } catch (_: CameraAccessException) {} catch (_: IllegalStateException) {}
        // Both mean the camera went away mid-call; its state callback reports that.
    }

    private val watcher = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
            if (locked) return
            r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { meteredIso = it }
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { meteredTime = it }
        }
    }

    private fun dress(r: CaptureRequest.Builder) {
        val id = lens!!.id
        val c = chars(id)
        r.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        if (hasTorch(id)) r.set(CaptureRequest.FLASH_MODE, if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        if (c.get(CONTROL_AF_AVAILABLE_MODES)?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true)
            r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)

        // The noise filter blurs over time and across the frame, which wipes out the faint signals we want.
        val faint = mode == Mode.PULSE || mode == Mode.TREMOR || mode == Mode.DARK
        val nr = if (faint) CameraMetadata.NOISE_REDUCTION_MODE_OFF else CameraMetadata.NOISE_REDUCTION_MODE_FAST
        if (c.get(NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.contains(nr) == true) r.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)

        if (mode == Mode.DARK && locked && has(id, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) {
            val times = c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
            val isos = c.get(SENSOR_INFO_SENSITIVITY_RANGE)!!
            val light = meteredIso.toDouble() * meteredTime * 1.5
            val t = times.clamp(100_000_000L)
            r.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            r.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
            r.set(CaptureRequest.SENSOR_FRAME_DURATION, t)
            r.set(CaptureRequest.SENSOR_SENSITIVITY, isos.clamp((light / t).toInt().coerceIn(1, 12800)))
            return
        }
        val rates = c.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val want = if (mode.fast) listOf(60, 30) else listOf(30)
        val rate = want.firstNotNullOfOrNull { w -> rates.firstOrNull { it.lower == w && it.upper == w } }
        if (rate != null && mode != Mode.DARK) r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, rate)
        if (locked && mode != Mode.DARK) {
            r.set(CaptureRequest.CONTROL_AE_LOCK, true)
            r.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
    }

    /** One frame of untouched sensor data. The image must be closed by the receiver. */
    fun shootRaw(done: (Image, TotalCaptureResult, CameraCharacteristics) -> Unit) = handler.post {
        val reader = raw ?: return@post; val s = session ?: return@post; val id = lens!!.id
        var image: Image? = null; var result: TotalCaptureResult? = null
        fun pair() { val i = image; val t = result; if (i != null && t != null) done(i, t, chars(id)) }
        reader.setOnImageAvailableListener({ image = it.acquireNextImage(); pair() }, handler)
        try {
            val r = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            r.addTarget(reader.surface)
            dress(r)
            s.capture(r.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, t: TotalCaptureResult) { result = t; pair() }
                override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest, f: CaptureFailure) { onError("The RAW shot failed. Try again.") }
            }, handler)
        } catch (e: Exception) { onError("The RAW shot failed: ${e.message}") }
    }
}

/** Plain-language dump of what the phone's cameras admit to third-party apps. */
fun hardwareReport(rig: CameraRig, context: Context): String = buildString {
    val m = context.getSystemService(CameraManager::class.java)
    appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
    val open = m.cameraIdList.toList()
    val hidden = open.flatMap { rig.chars(it).physicalCameraIds }.distinct() - open.toSet()
    for (id in open + hidden) {
        appendLine()
        val c = try { rig.chars(id) } catch (_: Exception) { appendLine("Camera $id: refuses to describe itself"); continue }
        val side = when (c.get(LENS_FACING)) { LENS_FACING_FRONT -> "front"; LENS_FACING_BACK -> "back"; else -> "external" }
        appendLine("CAMERA $id, $side" + if (id in hidden) " (only reachable through zoom)" else "")
        val f = c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull(); val s = c.get(SENSOR_INFO_PHYSICAL_SIZE)
        if (f != null && s != null && f > 0) appendLine("Lens: ${"%.0f".format(43.27f / hypot(s.width, s.height) * f)} mm equivalent, f/${c.get(LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()}")
        c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { appendLine("Pixels: $it (${"%.0f".format(it.width * it.height / 1e6)} MP)") }
        if (android.os.Build.VERSION.SDK_INT >= 31)
            c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let { appendLine("Full-resolution mode: $it (${"%.0f".format(it.width * it.height / 1e6)} MP)") }
        appendLine("RAW: " + (if (c.get(REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true) "yes" else "blocked"))
        val manual = c.get(REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        appendLine("Manual sensor: " + if (manual) "yes" else "blocked")
        c.get(SENSOR_INFO_SENSITIVITY_RANGE)?.let { appendLine("ISO: ${it.lower} to ${it.upper}") }
        c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { appendLine("Shutter: 1/${1_000_000_000L / it.lower.coerceAtLeast(1)} s to ${"%.1f".format(it.upper / 1e9)} s") }
        c.get(CONTROL_ZOOM_RATIO_RANGE)?.let { appendLine("Zoom: ${it.lower}× to ${it.upper}×") }
        val fast = try { c.get(SCALER_STREAM_CONFIGURATION_MAP)?.highSpeedVideoFpsRanges?.maxOfOrNull { it.upper } } catch (_: Exception) { null }
        appendLine("Fastest video: ${fast ?: c.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.maxOfOrNull { it.upper }} fps")
    }
}
