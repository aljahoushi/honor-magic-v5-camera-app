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
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * One choice on the lens row. [id] is the camera to open, [zoom] what to ask it for, [physical] the
 * real lens that should answer and [factor] that view relative to the main camera.
 */
data class Lens(val id: String, val zoom: Float, val factor: Float, val physical: String? = null) {
    val label: String get() = if (factor < 1) "%.1f×".format(factor).replace("0.", ".") else "%.1f×".format(factor).replace(".0", "")
}

/** Null means automatic. */
data class Manual(
    val ev: Float = 0f, val iso: Int? = null, val time: Long? = null,
    /** 0 is infinity, 1 the closest the lens can go. */
    val focus: Float? = null, val wb: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
)

/** Where a tap on the upright picture lands on the sensor. Pure geometry, so it can be tested. */
object Aim {
    fun toSensor(u: Float, v: Float, sensor: Int, display: Int, front: Boolean): Pair<Float, Float> {
        val x = if (front) 1 - u else u // the selfie view is mirrored
        return when ((if (front) sensor + display else sensor - display + 360) % 360) {
            90 -> v to 1 - x
            180 -> 1 - x to 1 - v
            270 -> 1 - v to x
            else -> x to v
        }
    }
}

/** What the photo should become once developed. */
class Order(val degrees: Int, val steady: Boolean, val blown: Float, val look: Look, val frame: Frame, val fine: Boolean, val dng: Boolean)

class CameraRig(context: Context, private val renderer: Renderer, private val onError: (String) -> Unit) {
    /** ISO, seconds, and the physical lens that is really delivering. Called on the camera thread. */
    var onReadout: (Int, Double, String?) -> Unit = { _, _, _ -> }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val known = java.util.concurrent.ConcurrentHashMap<String, CameraCharacteristics>()

    /** Honor leaves some cameras out of the public list although they answer when asked by number. */
    val ids: List<String> = (manager.cameraIdList.toList() + (0..9).map { "$it" }).distinct()
        .filter { try { chars(it).get(LENS_FACING) != null } catch (_: Exception) { false } }
    /** The camera that combines the others. Stabilisation only works through this one on Honor phones. */
    val combined: String? = facing(LENS_FACING_BACK).filter { chars(it).physicalCameraIds.size > 1 }.maxByOrNull { chars(it).physicalCameraIds.size }
    val back: List<Lens> = findLenses()
    /** A foldable has one selfie camera per screen. Tiny face-unlock sensors report as cameras too; skip those. */
    val front: List<Lens> = facing(LENS_FACING_FRONT).filter { id ->
        id in manager.cameraIdList && (chars(id).get(SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let { it.width * it.height > 1_500_000 } ?: false)
    }.map { Lens(it, 1f, 1f) }
    /** What really happened on the last shot, for the Limits screen. */
    @Volatile var lastShot = "none yet"
    private var spot: android.graphics.PointF? = null

    // All state below is only touched on the camera thread.
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var target: Surface? = null
    private var still: ImageReader? = null
    private var lens: Lens? = null
    private var mode = Mode.PHOTO
    private var torch = false
    private var zoom = 1f
    private var manual = Manual()
    private var locked = false
    private var meteredIso = 400
    private var meteredTime = 10_000_000L
    private var latest: TotalCaptureResult? = null
    private var generation = 0
    private var busy = false

    /** Ways to get full-quality frames out of a lens, best first. Refusals move on to the next. */
    private enum class Route { LENS_RAW, RAW, DIRECT_RAW, JPEG }
    private var route = Route.LENS_RAW
    private val working = HashMap<Lens, Route>()

    private fun facing(f: Int) = ids.filter { chars(it).get(LENS_FACING) == f }
    /** Each lookup is a round trip to the camera service, and the answers never change. */
    fun chars(id: String): CameraCharacteristics = known.getOrPut(id) { manager.getCameraCharacteristics(id) }
    fun has(id: String, cap: Int) = chars(id).get(REQUEST_AVAILABLE_CAPABILITIES)?.contains(cap) == true
    fun hasTorch(id: String) = chars(id).get(FLASH_INFO_AVAILABLE) == true
    fun zoomRange(id: String): Range<Float> = chars(id).get(CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
    /** What both the lens and the camera it is opened through accept, so the dials never promise more. */
    private fun <T : Comparable<T>> shared(l: Lens, k: CameraCharacteristics.Key<Range<T>>, fallback: Range<T>): Range<T> {
        val a = chars(l.id).get(k) ?: return fallback
        return l.physical?.let { chars(it).get(k) }?.let { try { a.intersect(it) } catch (_: IllegalArgumentException) { a } } ?: a
    }
    fun isoRange(l: Lens): Range<Int> = shared(l, SENSOR_INFO_SENSITIVITY_RANGE, Range(100, 3200))
    fun timeRange(l: Lens): Range<Long> = shared(l, SENSOR_INFO_EXPOSURE_TIME_RANGE, Range(100_000L, 100_000_000L))
    private fun canManual(id: String) = has(id, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

    /** The binned size: merging many of those beats one frame of the slow full-resolution mode. */
    fun rawSize(id: String): Size? = if (!has(id, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) null else
        chars(id).get(SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.let { all ->
            all.filter { it.width.toLong() * it.height <= 21_000_000 }.maxByOrNull { it.width.toLong() * it.height } ?: all.minByOrNull { it.width.toLong() * it.height }
        }
    fun canRaw(l: Lens) = rawSize(l.physical ?: l.id) != null || rawSize(l.id) != null

    /** Tangent of half the view angle; smaller means more reach. */
    private fun view(id: String): Float? {
        val c = chars(id)
        val s = c.get(SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val f = c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.takeIf { it > 0 } ?: return null
        return hypot(s.width, s.height) / 2 / f
    }

    private fun findLenses(): List<Lens> {
        val out = ArrayList<Lens>()
        fun add(l: Lens) { if (out.none { abs(it.factor / l.factor - 1) < 0.2f }) out += l }
        val hub = combined
        if (hub != null) {
            val parts = chars(hub).physicalCameraIds.mapNotNull { p -> try { view(p)?.let { p to it } } catch (_: Exception) { null } }
            // The main lens is the one whose view matches the combined camera at 1x.
            val at1 = view(hub)
            val main = parts.minByOrNull { abs(it.second - (at1 ?: parts.map { p -> p.second }.sorted()[parts.size / 2])) }
            if (main != null) {
                val z = zoomRange(hub)
                add(Lens(hub, 1f, 1f, main.first))
                for ((p, v) in parts) {
                    val f = Math.round(main.second / v * 10) / 10f
                    if (p == main.first) continue
                    // Honor's combined camera stops at 1x, so a wider lens has to be opened on its own.
                    add(if (f in z.lower..z.upper) Lens(hub, f, f, p) else Lens(p, 1f, f))
                }
                add(Lens(hub, 2f, 2f, main.first)) // the sharp centre of the main sensor; merging restores the detail
                return out.sortedBy { it.factor }
            }
        }
        val all = facing(LENS_FACING_BACK)
        val main = all.firstOrNull() ?: return emptyList()
        val base = view(main)
        add(Lens(main, 1f, 1f))
        for (id in all.drop(1)) {
            if (!has(id, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
            val v = view(id) ?: continue
            if (base != null) add(Lens(id, 1f, Math.round(base / v * 10) / 10f))
        }
        val z = zoomRange(main)
        if (z.lower < 0.95f) add(Lens(main, z.lower, z.lower))
        if (z.upper >= 2f) add(Lens(main, 2f, 2f))
        return out.sortedBy { it.factor }
    }

    fun start(l: Lens, m: Mode) = handler.post {
        val was = lens; val wasPhoto = mode == Mode.PHOTO
        mode = m; lens = l; zoom = l.zoom; spot = null
        if (device != null && was?.id == l.id && was.physical == l.physical && wasPhoto == (m == Mode.PHOTO)) { meter(); return@post }
        route = working[l] ?: Route.LENS_RAW
        shut(); open()
    }

    fun mode(m: Mode) = handler.post { mode = m; meter() }
    fun manual(m: Manual) = handler.post { manual = m; push() }
    fun torch(on: Boolean) = handler.post { torch = on; meter() }
    fun zoomBy(f: Float) = handler.post {
        val l = lens ?: return@post
        val z = zoomRange(l.id)
        // Never wider than the chosen lens, or the frame would show more than its sensor can see.
        zoom = (zoom * f).coerceIn(if (mode == Mode.PHOTO) l.zoom else z.lower, z.upper)
        push()
    }

    fun stop() = handler.post { shut() }
    fun close() { handler.post { shut(); thread.quitSafely() } }

    private fun shut() {
        generation++
        busy = false
        session = null; latest = null
        device?.close(); device = null
        still?.close(); still = null
    }

    private fun openId() = lens!!.let { if (route == Route.DIRECT_RAW && mode == Mode.PHOTO && it.physical != null) it.physical else it.id }

    @SuppressLint("MissingPermission") // MainActivity only starts the rig once permission is granted
    private fun open() {
        val mine = generation
        val id = openId()
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    if (mine != generation) { c.close(); return }
                    device = c
                    val size = previewSize(id)
                    val angle = chars(id).get(SENSOR_ORIENTATION) ?: 90
                    renderer.source(size.width, size.height, angle % 180 != 0) { s ->
                        handler.post { if (mine == generation) { target = s; configure(c) } }
                    }
                }
                override fun onDisconnected(c: CameraDevice) {
                    c.close(); if (mine == generation) { device = null; session = null; onError("Another app took the camera. Reopen Unseen to get it back.") }
                }
                override fun onError(c: CameraDevice, e: Int) {
                    c.close(); if (mine == generation) { device = null; session = null; refused("The camera stopped (code $e). Close other camera apps and reopen Unseen.") }
                }
            }, handler)
        } catch (e: Exception) { refused("Couldn't open this camera: ${e.message}") }
    }

    private fun refused(message: String) {
        Log.w("Unseen", "lens ${lens?.label} route $route refused: $message")
        if (mode != Mode.PHOTO || route == Route.JPEG) { onError(message); return }
        route = Route.entries[route.ordinal + 1]
        shut(); open()
    }

    private fun previewSize(id: String): Size {
        val all = chars(id).get(SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(SurfaceTexture::class.java)
        val fits = all.filter { it.width <= 1920 && it.height <= 1440 }.ifEmpty { listOf(all.minBy { it.width * it.height }) }
        return fits.filter { abs(it.width * 3 - it.height * 4) < 16 }.ifEmpty { fits }.maxBy { it.width * it.height }
    }

    private fun configure(c: CameraDevice) {
        val mine = generation
        val l = lens!!
        val outs = arrayListOf(OutputConfiguration(target!!))
        if (mode == Mode.PHOTO) {
            // Skip routes this lens can't take at all.
            if (route == Route.LENS_RAW && (l.physical == null || rawSize(l.physical) == null)) route = Route.RAW
            if (route == Route.RAW && rawSize(l.id) == null) route = Route.DIRECT_RAW
            if (route == Route.DIRECT_RAW && (l.physical == null || rawSize(l.physical) == null)) route = Route.JPEG
            if (c.id != openId()) { shut(); open(); return }
            val source = if (route == Route.LENS_RAW || route == Route.DIRECT_RAW) l.physical!! else l.id
            still = if (route == Route.JPEG) {
                val s = chars(l.id).get(SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.JPEG).maxBy { it.width.toLong() * it.height }
                ImageReader.newInstance(s.width, s.height, ImageFormat.JPEG, 2)
            } else rawSize(source)!!.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, MAX_BURST + 1) }
            outs += OutputConfiguration(still!!.surface).apply { if (route == Route.LENS_RAW) setPhysicalCameraId(l.physical) }
        }
        try {
            c.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (mine != generation) return
                        session = s
                        if (mode == Mode.PHOTO) { working[l] = route; Log.i("Unseen", "lens ${l.label} uses $route on camera ${c.id}/${l.physical}") }
                        meter()
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { if (mine == generation) refused("This lens refused to start.") }
                }))
        } catch (e: Exception) { refused("Couldn't start this lens: ${e.message}") }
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
        private var n = 0
        override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
            latest = r
            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY); val t = r.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            if (!locked && iso != null && t != null && r.get(CaptureResult.CONTROL_AE_MODE) != CameraMetadata.CONTROL_AE_MODE_OFF) {
                // The boost is extra brightness added after the sensor; RAW frames won't have it.
                meteredIso = iso * (r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100
                meteredTime = t
            }
            if (n++ % 10 == 0 && iso != null && t != null) onReadout(manual.iso ?: iso, (manual.time ?: t) / 1e9, r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID))
        }
    }

    private fun dress(r: CaptureRequest.Builder) {
        val id = device!!.id
        val c = chars(id)
        // Opened directly, a lens is already at its own zoom.
        val direct = id != lens!!.id
        val z = zoomRange(id)
        r.set(CaptureRequest.CONTROL_ZOOM_RATIO, (if (direct) zoom / lens!!.factor else zoom).coerceIn(z.lower, z.upper))
        if (hasTorch(id)) r.set(CaptureRequest.FLASH_MODE, if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        // Honor says "no stabiliser" on every lens, yet its combined camera obeys the request, so ask there regardless.
        if (id == combined || c.get(LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)
            r.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val near = c.get(LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val f = manual.focus
        if (mode == Mode.PHOTO && f != null && near > 0) {
            r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            r.set(CaptureRequest.LENS_FOCUS_DISTANCE, near * f * f)
        } else if (spot != null && (c.get(CONTROL_MAX_REGIONS_AF) ?: 0) > 0) {
            r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            r.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(area(c, spot!!)))
        } else if (c.get(CONTROL_AF_AVAILABLE_MODES)?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true)
            r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)

        spot?.let { if ((c.get(CONTROL_MAX_REGIONS_AE) ?: 0) > 0) r.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(area(c, it))) }
        // No face detection: nothing in this app has any business knowing where the faces are.
        r.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF)

        // The noise filter blurs over time and across the frame, which wipes out the faint signals we want.
        val faint = mode == Mode.PULSE || mode == Mode.TREMOR || mode == Mode.DARK
        val nr = if (faint) CameraMetadata.NOISE_REDUCTION_MODE_OFF else CameraMetadata.NOISE_REDUCTION_MODE_FAST
        if (c.get(NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.contains(nr) == true) r.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)

        if (mode == Mode.PHOTO) {
            if (c.get(CONTROL_AWB_AVAILABLE_MODES)?.contains(manual.wb) == true) r.set(CaptureRequest.CONTROL_AWB_MODE, manual.wb)
            if (c.get(STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true)
                r.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            if ((manual.iso != null || manual.time != null) && canManual(id)) {
                val iso = manual.iso ?: meteredIso; val t = manual.time ?: meteredTime
                // Long exposures are previewed bright but quick; the shot itself uses the real time.
                val shown = t.coerceAtMost(66_000_000L)
                expose(r, c, shown, (iso.toDouble() * t / shown).coerceAtMost(1e6).toInt())
                return
            }
            val step = c.get(CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
            if (step > 0) c.get(CONTROL_AE_COMPENSATION_RANGE)?.let { r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it.clamp(Math.round(manual.ev / step))) }
            return
        }
        if (mode == Mode.DARK && locked && canManual(id)) {
            val t = 100_000_000L
            expose(r, c, t, (meteredIso.toDouble() * meteredTime * 1.5 / t).toInt().coerceIn(1, 12800))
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

    private fun area(c: CameraCharacteristics, p: android.graphics.PointF): android.hardware.camera2.params.MeteringRectangle {
        val a = c.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
        val s = minOf(a.width(), a.height()) / 8
        val x = (p.x * a.width()).toInt().coerceIn(s / 2, a.width() - s / 2); val y = (p.y * a.height()).toInt().coerceIn(s / 2, a.height() - s / 2)
        return android.hardware.camera2.params.MeteringRectangle(x - s / 2, y - s / 2, s, s, 900)
    }

    private val unspot = Runnable { spot = null; push() }

    /** Focuses and measures light at a point of the upright picture (0..1 from top left), for five seconds. */
    fun focusAt(u: Float, v: Float, displayRotation: Int) = handler.post {
        val s = session ?: return@post; val d = device ?: return@post
        val c = chars(d.id)
        spot = Aim.toSensor(u, v, c.get(SENSOR_ORIENTATION) ?: 90, displayRotation * 90, c.get(LENS_FACING) == LENS_FACING_FRONT).let { android.graphics.PointF(it.first, it.second) }
        handler.removeCallbacks(unspot)
        push()
        if (manual.focus == null && (c.get(CONTROL_MAX_REGIONS_AF) ?: 0) > 0) try {
            val r = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            r.addTarget(target!!); dress(r)
            r.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(r.build(), null, handler)
        } catch (_: CameraAccessException) {} catch (_: IllegalStateException) {}
        handler.postDelayed(unspot, 5000)
    }

    private fun expose(r: CaptureRequest.Builder, c: CameraCharacteristics, time: Long, iso: Int): Pair<Long, Int> {
        val t = c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)!!.clamp(time); val i = c.get(SENSOR_INFO_SENSITIVITY_RANGE)!!.clamp(iso)
        r.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        r.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
        r.set(CaptureRequest.SENSOR_FRAME_DURATION, t)
        r.set(CaptureRequest.SENSOR_SENSITIVITY, i)
        return t to i
    }

    /**
     * Shoots the burst. [onShot] gets the frames to develop; [onJpeg] is used instead when Honor blocks
     * RAW on this lens, and gets the phone's own finished picture. [onFail] always frees the shutter.
     */
    fun shoot(o: Order, onShot: (Shot) -> Unit, onJpeg: (ByteArray) -> Unit, onFail: (String) -> Unit) = handler.post {
        val s = session; val d = device; val reader = still; val l = lens
        if (s == null || d == null || reader == null || l == null || busy) { onFail("The camera isn't ready yet."); return@post }
        busy = true
        val mine = generation
        val jpeg = route == Route.JPEG
        val c = chars(d.id)
        try {
            val r = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            r.addTarget(reader.surface)
            dress(r)
            var held = 0f; var count = 1; var time = 0L
            if (jpeg) r.set(CaptureRequest.JPEG_ORIENTATION, o.degrees)
            else if (canManual(d.id)) {
                val isos = isoRange(l); val times = timeRange(l)
                val byHand = manual.iso != null || manual.time != null
                // Expose for the highlights; merging many frames makes the darker areas clean enough to lift.
                held = if (byHand) 0f else when { o.blown > .08f -> 2.5f; o.blown > .02f -> 2f; o.blown > .003f -> 1.2f; else -> .5f }
                val light = meteredIso.toDouble() * meteredTime * 2.0.pow(-held.toDouble())
                val sharp = 1e9 / (60.0 * maxOf(1f, l.factor * .7f)) // slowest speed that freezes people and hands
                val slow = if (o.steady) 5e8 else sharp * 3
                var t = (light / isos.lower).coerceAtMost(sharp)
                if (light / t > 800) t = (light / 800).coerceAtMost(slow)
                time = manual.time ?: t.toLong()
                val iso = manual.iso ?: (light / time).toInt()
                val (tt, ii) = expose(r, c, times.clamp(time), isos.clamp(iso))
                time = tt
                // If the light ran out, the developer has to make up the rest.
                if (!byHand) held += (kotlin.math.log2(light / (tt.toDouble() * ii)).toFloat()).coerceIn(0f, 3f)
                count = when { tt >= 1_000_000_000L -> 2; tt >= 300_000_000L -> 4; ii <= 200 -> 8; else -> MAX_BURST }
                if (reader.width.toLong() * reader.height > 21_000_000) count = minOf(count, 3)
            }
            val images = ArrayList<Image>(); var result: TotalCaptureResult? = null; var lost = 0; var finished = false
            fun finish() {
                if (finished) return
                finished = true
                reader.setOnImageAvailableListener(null, null)
                if (mine == generation) busy = false
                val meta = result
                if (images.isEmpty() || (meta == null && !jpeg)) { images.forEach { it.close() }; onFail("The camera didn't deliver the shot. Try again."); return }
                if (jpeg) {
                    val b = images[0].planes[0].buffer; val a = ByteArray(b.remaining()); b.get(a); images[0].close(); onJpeg(a)
                } else try { onShot(describe(images, meta!!, l, held, o)) } catch (e: Exception) {
                    Log.e("Unseen", "shot", e); images.forEach { runCatching { it.close() } }; onFail("Couldn't read this shot: ${e.message}")
                }
            }
            fun check() { if (images.size + lost >= count && (result != null || images.isEmpty())) finish() }
            while (true) reader.acquireNextImage()?.close() ?: break // leftovers from an interrupted shot
            reader.setOnImageAvailableListener({ if (!finished) { it.acquireNextImage()?.let(images::add); check() } }, handler)
            s.captureBurst(List(count) { r.build() }, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, t: TotalCaptureResult) { if (result == null) result = t; check() }
                override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest, f: CaptureFailure) { lost++; check() }
            }, handler)
            handler.postDelayed({ finish() }, 20_000 + count * time / 1_000_000 * 2)
        } catch (e: Exception) { busy = false; onFail("The shot failed: ${e.message}") }
    }

    private fun describe(images: List<Image>, r: TotalCaptureResult, l: Lens, held: Float, o: Order): Shot {
        val asked = if (route == Route.LENS_RAW || route == Route.DIRECT_RAW) l.physical else null
        // Honor's combined camera may answer with a different lens than expected; trust what it reports.
        val source = asked ?: r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: l.id
        @Suppress("DEPRECATION") // the replacement needs API 31
        val pr: CaptureResult = r.physicalCameraResults[source] ?: r
        val c = try { chars(source) } catch (_: Exception) { chars(l.id) }
        fun <T> get(k: CaptureResult.Key<T>): T? = pr.get(k) ?: r.get(k)

        val cfa = when (c.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) { 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); 3 -> intArrayOf(2, 1, 1, 0); else -> intArrayOf(0, 1, 1, 2) }
        val pattern = c.get(SENSOR_BLACK_LEVEL_PATTERN)
        val black = get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) ?: FloatArray(4) { (pattern?.getOffsetForIndex(it and 1, it shr 1) ?: 64).toFloat() }
        val white = (get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: c.get(SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val iso = get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        val time = get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L
        // Phones sometimes report nonsense here, and too high a figure would smear detail and colour away,
        // so the reported noise is kept within what real phone sensors do at this ISO.
        val typicalS = 1.3e-6f * iso; val typicalO = 5e-12f * iso * iso + 2e-7f
        val told = get(CaptureResult.SENSOR_NOISE_PROFILE)?.takeIf { it.isNotEmpty() }
        val noise = floatArrayOf(
            (told?.map { it.first }?.average()?.toFloat() ?: typicalS).coerceIn(typicalS / 4, typicalS * 3),
            (told?.map { it.second }?.average()?.toFloat() ?: typicalO).coerceIn(typicalO / 4, typicalO * 3),
        )
        // Colour comes from the camera's own white balance and calibration for this scene.
        val g = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val wb = if (g != null) floatArrayOf(g.red, (g.greenEven + g.greenOdd) / 2, g.blue) else floatArrayOf(2f, 1f, 1.7f)
        val low = wb.min().coerceAtLeast(.1f); for (i in 0..2) wb[i] /= low
        val m = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccm = if (m != null) FloatArray(9) { m.getElement(it % 3, it / 3).toFloat() } else floatArrayOf(1.6f, -.5f, -.1f, -.2f, 1.4f, -.2f, 0f, -.5f, 1.5f)

        val map = get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP).takeIf { c.get(SENSOR_INFO_LENS_SHADING_APPLIED) != true }
        val sw = map?.columnCount ?: 1; val sh = map?.rowCount ?: 1
        val shading = FloatArray(sw * sh * 4) { 1f }
        if (map != null) for (y in 0 until sh) for (x in 0 until sw) {
            val i = (y * sw + x) * 4
            shading[i] = map.getGainFactor(0, x, y); shading[i + 1] = (map.getGainFactor(1, x, y) + map.getGainFactor(2, x, y)) / 2; shading[i + 2] = map.getGainFactor(3, x, y)
        }
        // A telephoto frame is already telephoto: only zoom that the lens did not do itself is cropped.
        val own = back.firstOrNull { it.physical == source && it.factor != 2f }?.factor ?: if (route == Route.DIRECT_RAW) l.factor else 1f
        val asViewed = if (l.zoom == 1f && l.factor != 1f) zoom * l.factor else zoom
        val native = if (l.physical == null) l.factor / l.zoom else own
        lastShot = "${l.label} $route, camera ${device?.id}/$source, ${images.size} frames, ISO $iso, ${"%.4f".format(time / 1e9)} s, held ${"%.1f".format(held)}, " +
            "stabiliser ${r.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)}, active lens ${r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)}, " +
            "shading map ${map != null} peak ${"%.2f".format(shading.max())}, noise ${told?.firstOrNull()}, black ${black.toList()} white $white"
        val neutral = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toFloat() }?.toFloatArray() ?: FloatArray(3) { 1 / wb[it] }
        val cm = c.get(SENSOR_COLOR_TRANSFORM1)?.let { t -> FloatArray(9) { t.getElement(it % 3, it / 3).toFloat() } } ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        Log.i("Unseen", "shot ${images.size}x${images[0].width}x${images[0].height} lens $source route $route iso $iso 1/${1_000_000_000L / time.coerceAtLeast(1)} held %.1f own $native shown $asViewed shading ${map != null} noise ${told?.firstOrNull()} used ${noise.toList()}".format(held))
        return Shot(images.map(::Plate), cfa, black, white, noise, wb, ccm, shading, sw, sh, held, manual.ev, cm, c.get(SENSOR_REFERENCE_ILLUMINANT1) ?: 21, neutral,
            (asViewed / native).coerceIn(1f, 12f), iso, time / 1e9, c.get(LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.6f,
            c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 5f, o.degrees, o.look, o.frame, o.fine, o.dng)
    }

    private companion object { const val MAX_BURST = 12 }
}

/** Plain-language dump of what the phone's cameras admit to third-party apps. */
fun hardwareReport(rig: CameraRig): String = buildString {
    appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
    val open = rig.ids
    appendLine("Combined camera: ${rig.combined ?: "none"}. Lenses: ${rig.back.joinToString { "${it.label} = ${it.id}/${it.physical ?: "-"}" }}")
    appendLine("Last shot: ${rig.lastShot}")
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
        c.get(SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.let { appendLine("RAW sizes: ${it.joinToString()}") }
        if (c.physicalCameraIds.isNotEmpty()) appendLine("Combines: ${c.physicalCameraIds.joinToString()}")
        appendLine("Shading already applied: ${c.get(SENSOR_INFO_LENS_SHADING_APPLIED)}")
        appendLine("Stabiliser: " + (if (c.get(LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(1) == true) "yes" else "no"))
        appendLine("Level: " + when (c.get(INFO_SUPPORTED_HARDWARE_LEVEL)) { 0 -> "limited"; 1 -> "full"; 2 -> "legacy"; 3 -> "level 3"; else -> "external" })
        val manual = c.get(REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        appendLine("Manual sensor: " + if (manual) "yes" else "blocked")
        c.get(SENSOR_INFO_SENSITIVITY_RANGE)?.let { appendLine("ISO: ${it.lower} to ${it.upper}") }
        c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { appendLine("Shutter: 1/${1_000_000_000L / it.lower.coerceAtLeast(1)} s to ${"%.1f".format(it.upper / 1e9)} s") }
        c.get(CONTROL_ZOOM_RATIO_RANGE)?.let { appendLine("Zoom: ${it.lower}× to ${it.upper}×") }
        val fast = try { c.get(SCALER_STREAM_CONFIGURATION_MAP)?.highSpeedVideoFpsRanges?.maxOfOrNull { it.upper } } catch (_: Exception) { null }
        appendLine("Fastest video: ${fast ?: c.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.maxOfOrNull { it.upper }} fps")
    }
}
