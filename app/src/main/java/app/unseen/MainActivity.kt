package app.unseen

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

/** The camera settings a slider can drive. */
enum class Dial(val label: String) { EV("EV"), ISO("ISO"), TIME("Shutter"), FOCUS("Focus"), WB("White") }

class MainActivity : Activity(), Renderer.Listener, SensorEventListener {
    private lateinit var renderer: Renderer
    private lateinit var rig: CameraRig
    private lateinit var saver: Saver
    private lateinit var darkroom: Darkroom
    private val disk = Executors.newSingleThreadExecutor()

    private lateinit var surface: SurfaceView
    private lateinit var glass: Overlay
    private lateinit var tip: TextView
    private lateinit var sliderName: TextView
    private lateinit var slider: SeekBar
    private lateinit var lensRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var modeScroll: HorizontalScrollView
    private lateinit var light: TextView
    private lateinit var raw: TextView
    private lateinit var lab: TextView
    private lateinit var shape: TextView
    private lateinit var size: TextView
    private lateinit var snap: TextView
    private var toSnap = false
    private lateinit var dialRow: LinearLayout
    private lateinit var dialScroll: HorizontalScrollView
    private lateinit var lookRow: LinearLayout
    private lateinit var shutter: Shutter
    private lateinit var last: ImageView
    private var lastUri: Uri? = null
    private var developing = 0
    private lateinit var compare: TextView
    private lateinit var record: TextView
    private lateinit var flip: TextView

    private var mode = Mode.PHOTO
    private var labMode = Mode.PULSE
    private var look = Look.NATURAL
    private var dial = Dial.EV
    private var manual = Manual()
    private var fine = false
    private var blown = 0f
    private var liveIso = 0; private var liveTime = 0.0
    private val gravity = FloatArray(3)
    private var shake = 1f
    private var quietDial = false
    private val strengths = Mode.entries.associateWith { it.start }.toMutableMap()
    private var lens: Lens? = null
    private var frontAt = -1 // index into rig.front, or -1 for the back cameras
    private var torchOn = false
    private var rawOn = false
    private var video: Saver.Video? = null
    private var asked = false
    private var askedSound = false
    private var visible = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        overLock(intent)
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getPreferences(MODE_PRIVATE)
        mode = Mode.entries.firstOrNull { it.name == prefs.getString("mode", null) } ?: Mode.PHOTO
        look = Look.entries.firstOrNull { it.name == prefs.getString("look", null) } ?: Look.NATURAL
        if (mode != Mode.PHOTO) labMode = mode
        renderer = Renderer(assets, this)
        saver = Saver(this)
        darkroom = Darkroom(assets) { s, w, h, px -> saver.dng(s, w, h, px) }
        rig = CameraRig(this, renderer) { m -> runOnUiThread { say(m) } }
        rig.onReadout = { iso, t, _ -> runOnUiThread { liveIso = iso; liveTime = t; if (mode == Mode.PHOTO) showDials() } }
        lens = rig.back.minByOrNull { kotlin.math.abs(it.factor - 1) } ?: rig.front.firstOrNull()?.also { frontAt = 0 }
        build()
        renderer.rotate(display?.rotation ?: 0)
        pick(mode, first = true)
    }

    // ---- interface ----

    private fun pill(text: String, tap: (TextView) -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 14f
        gravity = Gravity.CENTER
        minHeight = dp(44); minWidth = dp(48)
        setPadding(dp(14), 0, dp(14), 0)
        isFocusable = true
        setOnClickListener { tap(this) }
        lit(this, false)
    }

    private fun lit(v: TextView, on: Boolean, colour: Int = SODIUM) {
        val shape = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(if (on) colour else RAISED) }
        v.background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
        v.setTextColor(if (on) INK else BONE)
        v.isSelected = on
    }

    private fun row(gap: Int = 8, vararg views: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        views.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(-2, -2).apply { if (i > 0) marginStart = dp(gap) }) }
    }

    private fun build() {
        surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Unit
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) { renderer.window(h.surface) }
            override fun surfaceDestroyed(h: SurfaceHolder) = renderer.windowGone()
        })
        glass = Overlay(this).apply {
            contentDescription = "Live picture. Tap to focus and measure the light."
            onSplit = { renderer.split = it }
            onTap = { u, v ->
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (mode == Mode.PHOTO) rig.focusAt(u, v, this@MainActivity.display?.rotation ?: 0) else { renderer.restart(); rig.remeter() }
            }
            onZoom = { rig.zoomBy(it) }
        }
        lensRow = row(6)
        val picture = FrameLayout(this).apply {
            addView(surface); addView(glass)
            addView(lensRow, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(10) })
        }

        light = pill("Torch") { torchOn = !torchOn; lit(it, torchOn); rig.torch(torchOn) }
        raw = pill("RAW") {
            rawOn = !rawOn; lit(it, rawOn)
            if (rawOn) say("Each photo also saves the merged frames as a 16-bit DNG. Those files are large.")
        }
        lab = pill("Lab") { pick(if (mode == Mode.PHOTO) labMode else Mode.PHOTO) }
        shape = pill(Frame.FULL.label) {
            val f = Frame.entries[(glass.frame.ordinal + 1) % Frame.entries.size]
            glass.frame = f; it.text = f.label; lit(it, f != Frame.FULL)
        }.apply { contentDescription = "Picture shape" }
        snap = pill("Snap") {
            toSnap = !toSnap; lit(it, toSnap)
            if (toSnap) { glass.frame = Frame.WIDE; shape.text = Frame.WIDE.label; lit(shape, true); say("Each photo or video now opens in Snapchat, ready to send.") }
        }.apply { contentDescription = "Send to Snapchat"; visibility = if (hasSnapchat()) View.VISIBLE else View.GONE }
        size = pill("12 MP") { fine = !fine; it.text = if (fine) "50 MP" else "12 MP"; lit(it, fine) }
        compare = pill("Compare") { glass.compare = !glass.compare; lit(it, glass.compare) }
        val limits = pill("Limits") { showLimits() }
        val bar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), dp(6), dp(12), dp(6)); clipToPadding = false
            addView(row(8, lab, snap, shape, size, raw, light, compare, limits))
        }

        tip = TextView(this).apply { textSize = 14f; setTextColor(DIM); setPadding(dp(16), dp(8), dp(16), 0); minLines = 2 }
        sliderName = TextView(this).apply { textSize = 14f; setTextColor(BONE); minWidth = dp(82) }
        slider = SeekBar(this).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(SODIUM); thumbTintList = ColorStateList.valueOf(SODIUM)
            progressBackgroundTintList = ColorStateList.valueOf(DIM)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) {
                    if (mode == Mode.PHOTO) { if (!quietDial) turn(v / 1000f); return }
                    strengths[mode] = v / 1000f; renderer.strength = v / 1000f }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = Unit
            })
        }
        val sliderRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(4), 0)
            addView(sliderName); addView(slider, LinearLayout.LayoutParams(0, dp(44), 1f))
        }

        dialRow = row(6)
        Dial.entries.forEach { d -> dialRow.addView(pill(d.label) { if (dial == d) reset(d) else dial = d; showDials(true) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }) }
        dialScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false
            setPadding(dp(16), dp(4), dp(8), 0); addView(dialRow)
        }
        lookRow = row(8)
        Look.entries.forEach { l -> lookRow.addView(pill(l.label) { choose(l) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }) }
        val lookScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false
            setPadding(dp(16), dp(4), dp(8), dp(4)); addView(lookRow)
        }
        modeRow = row(8)
        Mode.entries.drop(1).forEach { m -> modeRow.addView(pill(m.label) { pick(m) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }) }
        modeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false
            setPadding(dp(16), dp(4), dp(8), dp(4)); addView(modeRow)
        }
        // Runs on every width change too, so folding never hides the current mode.
        modeScroll.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) modeScroll.post { showMode() } }

        flip = pill("Flip") { flipCamera() }
        record = pill("Record") { if (video == null) askVideo() else stopVideo() }
        last = ImageView(this).apply {
            contentDescription = "Last photo"; scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.INVISIBLE
            clipToOutline = true; background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(RAISED) }
            setOnClickListener { openLast() }
        }
        shutter = Shutter(this).apply { setOnClickListener { shoot() } }
        val shoot = LinearLayout(this).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), dp(6), dp(16), dp(10))
            addView(FrameLayout(context).apply { 
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(last, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(6) })
                    flip.setPadding(dp(8), 0, dp(8), 0); addView(flip)
                }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(shutter, LinearLayout.LayoutParams(dp(68), dp(68)))
            addView(FrameLayout(context).apply { addView(record, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tip); addView(dialScroll); addView(sliderRow); addView(modeScroll); addView(lookScroll); addView(shoot)
        }

        val shell = Shell(this, picture, bar, controls).apply { setBackgroundColor(INK) }
        shell.setOnApplyWindowInsetsListener { v, i ->
            val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(s.left, s.top, s.right, s.bottom); WindowInsets.CONSUMED
        }
        setContentView(shell)
        window.insetsController?.setSystemBarsAppearance(0, android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS)
    }

    private fun pick(m: Mode, first: Boolean = false) {
        if (!first && m == mode) return
        val crossed = first || (m == Mode.PHOTO) != (mode == Mode.PHOTO)
        mode = m
        val photo = m == Mode.PHOTO
        if (!photo) labMode = m
        fun show(on: Boolean, vararg v: View) = v.forEach { it.visibility = if (on) View.VISIBLE else View.GONE }
        show(photo, dialScroll, lookRow.parent as View, shape, size)
        show(!photo, tip, modeScroll, compare)
        lit(lab, !photo)
        glass.framing = photo
        if (photo && glass.compare) { glass.compare = false; lit(compare, false) }
        for (i in 0 until modeRow.childCount) lit(modeRow.getChildAt(i) as TextView, i == m.ordinal - 1)
        tip.text = m.tip
        sliderName.text = m.slider
        slider.contentDescription = m.slider
        if (photo) { choose(look); showDials(true) } else {
            slider.progress = (strengths.getValue(m) * 1000).toInt()
            renderer.strength = strengths.getValue(m)
        }
        glass.showPulse = m == Mode.PULSE
        glass.bpm = 0; glass.trace = FloatArray(0); glass.note = ""
        renderer.mode(m)
        if (crossed && !first) startCamera() else rig.mode(m)
        if (!photo) showMode() else showLenses()
        getPreferences(MODE_PRIVATE).edit().putString("mode", m.name).apply()
    }

    private fun choose(l: Look) {
        look = l; renderer.look = l
        for (i in 0 until lookRow.childCount) lit(lookRow.getChildAt(i) as TextView, i == l.ordinal)
        getPreferences(MODE_PRIVATE).edit().putString("look", l.name).apply()
    }

    // ---- dials: far left is always automatic, except for light, where the middle is neutral ----

    private fun <T : Number> along(v: Float, lo: T, hi: T) = exp(ln(lo.toDouble()) + (ln(hi.toDouble()) - ln(lo.toDouble())) * ((v - .04) / .96).coerceIn(0.0, 1.0))
    private fun <T : Number> place(x: Double, lo: T, hi: T) = (.04 + .96 * (ln(x) - ln(lo.toDouble())) / (ln(hi.toDouble()) - ln(lo.toDouble()))).toFloat()

    private fun turn(v: Float) {
        val l = lens ?: return
        val auto = v < .04f
        manual = when (dial) {
            Dial.EV -> manual.copy(ev = Math.round((v - .5f) * 18) / 3f)
            Dial.ISO -> manual.copy(iso = if (auto) null else rig.isoRange(l).let { along(v, it.lower, it.upper).toInt() })
            Dial.TIME -> manual.copy(time = if (auto) null else rig.timeRange(l).let { along(v, it.lower.coerceAtLeast(60_000L), it.upper.coerceAtMost(30_000_000_000L)).toLong() })
            Dial.FOCUS -> manual.copy(focus = if (auto) null else (v - .04f) / .96f)
            Dial.WB -> manual.copy(wb = WHITES[(v * (WHITES.size - 1) + .5f).toInt()].first)
        }
        renderer.peaking = manual.focus != null
        rig.manual(manual); showDials()
    }

    private fun reset(d: Dial) {
        val n = Manual()
        manual = when (d) {
            Dial.EV -> manual.copy(ev = n.ev); Dial.ISO -> manual.copy(iso = null); Dial.TIME -> manual.copy(time = null)
            Dial.FOCUS -> manual.copy(focus = null); Dial.WB -> manual.copy(wb = n.wb)
        }
        renderer.peaking = manual.focus != null
        rig.manual(manual)
    }

    private fun speed(s: Double) = if (s <= 0) "" else if (s >= .4) "%.1fs".format(s) else "1/${Math.round(1 / s)}"

    private fun showDials(moveSlider: Boolean = false) {
        val l = lens ?: return
        for (d in Dial.entries) {
            val (value, set) = when (d) {
                Dial.EV -> "%+.1f".format(manual.ev) to (manual.ev != 0f)
                Dial.ISO -> "${manual.iso ?: liveIso}" to (manual.iso != null)
                Dial.TIME -> speed(manual.time?.div(1e9) ?: liveTime) to (manual.time != null)
                Dial.FOCUS -> (manual.focus?.let { if (it < .02f) "far" else "${(it * 100).toInt()}" } ?: "auto") to (manual.focus != null)
                Dial.WB -> WHITES.first { it.first == manual.wb }.second to (manual.wb != WHITES[0].first)
            }
            val v = dialRow.getChildAt(d.ordinal) as TextView
            val t = "${d.label} $value"
            if (v.text.toString() != t) v.text = t
            v.setTextColor(if (set) SODIUM else BONE)
            v.alpha = if (d == dial) 1f else .72f
        }
        sliderName.text = dial.label; slider.contentDescription = dial.label
        if (moveSlider) {
            quietDial = true
            slider.progress = (1000 * when (dial) {
                Dial.EV -> manual.ev / 6 + .5f
                Dial.ISO -> manual.iso?.let { x -> rig.isoRange(l).let { place(x.toDouble(), it.lower, it.upper) } } ?: 0f
                Dial.TIME -> manual.time?.let { x -> rig.timeRange(l).let { place(x.toDouble(), it.lower.coerceAtLeast(60_000L), it.upper.coerceAtMost(30_000_000_000L)) } } ?: 0f
                Dial.FOCUS -> manual.focus?.let { .04f + .96f * it } ?: 0f
                Dial.WB -> WHITES.indexOfFirst { it.first == manual.wb } / (WHITES.size - 1f)
            }).toInt()
            quietDial = false
        }
    }

    private fun showMode() {
        val c = modeRow.getChildAt((mode.ordinal - 1).coerceAtLeast(0))
        modeScroll.smoothScrollTo(c.left - (modeScroll.width - c.width) / 2, 0)
    }

    private fun showLenses() {
        lensRow.removeAllViews()
        if (frontAt < 0 && rig.back.size > 1) for (l in rig.back) {
            val v = pill(l.label) { lens = l; showLenses(); startCamera() }
            lit(v, l == lens)
            if (l != lens) v.background.mutate().alpha = 190
            lensRow.addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        if (frontAt >= 0 && rig.front.size > 1) rig.front.forEachIndexed { i, f ->
            lensRow.addView(pill("Selfie ${i + 1}") {
                frontAt = i; lens = f; getPreferences(MODE_PRIVATE).edit().putInt(foldKey(), i).apply(); showLenses(); startCamera()
            }.also { lit(it, i == frontAt) }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        val id = lens?.id ?: return
        light.visibility = if (rig.hasTorch(id)) View.VISIBLE else View.GONE
        raw.visibility = if (mode == Mode.PHOTO && rig.canRaw(lens!!)) View.VISIBLE else View.GONE
        flip.visibility = if (rig.front.isNotEmpty() && rig.back.isNotEmpty()) View.VISIBLE else View.INVISIBLE
    }

    private fun foldKey() = if (resources.configuration.smallestScreenWidthDp >= 600) "selfieOpen" else "selfieClosed"

    private fun showLast(u: Uri, thumb: Bitmap?) { lastUri = u; if (thumb != null) { last.setImageBitmap(thumb); last.visibility = View.VISIBLE } }

    private fun hasSnapchat() = try { packageManager.getPackageInfo(SNAPCHAT, 0); true } catch (_: PackageManager.NameNotFoundException) { false }

    /** Hands the finished file over; Snapchat itself decides what to offer next. */
    private fun sendToSnap(u: Uri) {
        if (!visible) return
        val i = Intent(Intent.ACTION_SEND).setType(contentResolver.getType(u)).putExtra(Intent.EXTRA_STREAM, u)
            .setPackage(SNAPCHAT).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newRawUri(null, u)
        // Without the exact screen, Snapchat may just open its own camera and drop the file.
        packageManager.queryIntentActivities(i, 0).firstOrNull()?.activityInfo?.let { i.setClassName(it.packageName, it.name) }
        try { startActivity(i) } catch (_: ActivityNotFoundException) { say("Snapchat didn't accept this. Share it from the gallery instead.") }
    }

    private fun openLast() {
        val u = lastUri ?: return
        fun go() = try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, contentResolver.getType(u)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            catch (_: ActivityNotFoundException) { say("No gallery app can open this.") }
        val lock = getSystemService(KeyguardManager::class.java)
        if (!lock.isKeyguardLocked) { go(); return }
        lock.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() { override fun onDismissSucceeded() { go() } })
    }

    /** Opened from the lock screen it runs on top of it; otherwise locking the phone hides it as usual. */
    private fun overLock(i: Intent?) = setShowWhenLocked(i?.action == MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE)

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); overLock(i) }

    private fun flipCamera() {
        // Which of them faces you depends on whether the phone is open, so the choice is remembered for each.
        frontAt = if (frontAt >= 0) -1 else getPreferences(MODE_PRIVATE).getInt(foldKey(), 0).coerceIn(0, rig.front.size - 1)
        lens = if (frontAt >= 0) rig.front[frontAt] else rig.back.minBy { kotlin.math.abs(it.factor - 1) }
        torchOn = false; lit(light, false); rig.torch(false)
        startCamera()
    }

    private fun showLimits() = disk.execute {
        val text = try { hardwareReport(rig).replaceFirst("\nLast shot:", "\nDeveloping took ${darkroom.lastTime} ms\nLast shot:") } catch (e: Exception) { "Couldn't read the cameras: ${e.message}" }
        runOnUiThread { if (!isFinishing) showReport(text) }
    }

    private fun showReport(text: String) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("What this phone lets apps use")
            .setMessage(text)
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Camera limits", text))
            }
            .setNegativeButton("Close", null).show()
    }

    private fun say(m: String) { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }

    // ---- camera life ----

    private fun startCamera() {
        if (!visible || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val l = lens ?: return say("No camera found.")
        showLenses()
        rig.start(l, mode)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        val sm = getSystemService(SensorManager::class.java)
        for (t in listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE)) sm.getDefaultSensor(t)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else if (!asked) { asked = true; requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<String>, r: IntArray) {
        if (code == 2) { if (r.firstOrNull() != PackageManager.PERMISSION_GRANTED) say("Recording without sound."); startVideo(); return }
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
        else AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Unseen needs the camera")
            .setMessage("Pictures stay on this phone. The app has no internet access.")
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            .setNegativeButton("Not now", null).show()
    }

    override fun onPause() {
        visible = false
        if (video != null) stopVideo()
        getSystemService(SensorManager::class.java).unregisterListener(this)
        rig.stop()
        super.onPause()
    }

    override fun onDestroy() { rig.close(); renderer.close(); darkroom.close(); disk.shutdown(); super.onDestroy() }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        renderer.rotate(display?.rotation ?: 0)
        surface.rootView.requestLayout()
    }

    // ---- saving ----

    private fun save(what: String?, block: () -> Unit) = disk.execute {
        val m = try { block(); what } catch (e: Exception) { Log.e("Unseen", "save", e); "Not saved: ${e.message}" }
        if (m != null) runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }
    }

    private fun shoot() {
        surface.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        glass.animate().cancel(); glass.alpha = 0f; glass.animate().alpha(1f).setDuration(180).start()
        val m = mode
        if (m == Mode.PHOTO) return takePhoto()
        renderer.photo { b -> if (b != null) save("Photo saved") { saver.photo(b, m) } else runOnUiThread { say("No picture yet.") } }
    }

    private fun takePhoto() {
        if (!shutter.isEnabled) return
        val l = lens ?: return
        shutter.isEnabled = false; shutter.alpha = .35f
        glass.note = if ((manual.time ?: 0L) > 200_000_000L) "Exposing" else "Hold steady"
        fun free(note: String = "") = runOnUiThread { shutter.isEnabled = true; shutter.alpha = 1f; glass.note = note }
        fun fail(m: String) { free(); runOnUiThread { say(m) } }
        val order = Order(turned(l.id), shake < .012f, blown, look, glass.frame, fine, rawOn)
        rig.shoot(order, { shot ->
            runOnUiThread { developing++; glass.note = "Developing" }
            // The shutter comes back as soon as the frames are loaded; developing carries on behind it.
            darkroom.develop(shot, { free("Developing") }) { r ->
                val p = r.getOrNull()
                runOnUiThread { developing--; if (developing == 0 && shutter.isEnabled) glass.note = "" }
                if (p == null) fail("Couldn't develop this shot: ${r.exceptionOrNull()?.message}")
                else {
                    val t = Bitmap.createScaledBitmap(p.bitmap, 160, 160 * p.bitmap.height / p.bitmap.width, true)
                    val thumb = Bitmap.createBitmap(t, 0, 0, t.width, t.height, android.graphics.Matrix().apply { postRotate(shot.degrees.toFloat()) }, true)
                    save(null) { val u = saver.print(p, shot); p.bitmap.recycle(); runOnUiThread { showLast(u, thumb); if (toSnap) sendToSnap(u) } }
                }
            }
        }, { bytes -> free(); save("Saved Honor's own version: RAW is blocked on this lens") { saver.jpeg(bytes) } }, ::fail)
    }

    /** How far the sensor picture must be turned to stand upright, from gravity, so rotation lock doesn't matter. */
    private fun turned(id: String): Int {
        val c = rig.chars(id)
        val sensor = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val x = gravity[0]; val y = gravity[1]
        val phone = when {
            hypot(x, y) < 3 -> (360 - (display?.rotation ?: 0) * 90) % 360
            abs(y) >= abs(x) -> if (y > 0) 0 else 180
            else -> if (x > 0) 270 else 90
        }
        val front = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        return (if (front) sensor - phone + 360 else sensor + phone) % 360
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
            shake += (hypot(hypot(e.values[0], e.values[1]), e.values[2]) - shake) * .15f
            return
        }
        for (i in 0..2) gravity[i] += (e.values[i] - gravity[i]) * .25f
        if (mode != Mode.PHOTO) return
        val turn = Math.toDegrees(atan2(gravity[0], gravity[1]).toDouble()).toFloat()
        val off = turn - Math.round(turn / 90) * 90f
        glass.tilt = if (hypot(gravity[0], gravity[1]) > 4 && abs(off) < 12) off else null
        glass.invalidate()
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit

    private fun askVideo() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED || askedSound) startVideo()
        else { askedSound = true; requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2) }
    }

    private fun startVideo() {
        val tall = (display?.rotation ?: 0) % 2 == 0
        val sound = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        fun at(long: Int, short: Int) = saver.Video(if (tall) short else long, if (tall) long else short, mode, sound)
        val v = try { try { at(1920, 1440) } catch (e: Exception) { Log.w("Unseen", "large video refused", e); at(1440, 1080) } }
        catch (e: Exception) { Log.e("Unseen", "video", e); return say("Couldn't start recording: ${e.message}") }
        video = v
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        renderer.record(v.surface)
        record.text = "Stop"; lit(record, true, RED)
    }

    private fun stopVideo() {
        val v = video ?: return
        video = null
        record.text = "Record"; lit(record, false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        renderer.record(null) { save("Video saved") { if (!v.finish()) error("nothing was recorded"); runOnUiThread { showLast(v.uri, null); if (toSnap) sendToSnap(v.uri) } } }
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.onKeyDown(code, e)
        if (e.repeatCount == 0) shoot()
        return true
    }

    // ---- from the GL thread ----

    override fun onPulse(bpm: Int, trace: FloatArray) = runOnUiThread { glass.bpm = bpm; glass.trace = trace; glass.invalidate() }
    override fun onLight(bins: FloatArray, blown: Float) = runOnUiThread { this.blown = blown; glass.bins = bins; if (mode == Mode.PHOTO) glass.invalidate() }
    override fun onStacked(frames: Int) = runOnUiThread { if (mode == Mode.DARK) glass.note = "$frames frames deep" }
    override fun onRenderError(message: String) { Log.e("Unseen", message); runOnUiThread { say("Picture engine stopped: $message") } }

    private companion object {
        const val SNAPCHAT = "com.snapchat.android"
        val WHITES = listOf(
            CameraMetadata.CONTROL_AWB_MODE_AUTO to "auto", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "bulb",
            CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "warm", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "tube",
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "sun", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "cloud",
            CameraMetadata.CONTROL_AWB_MODE_SHADE to "shade",
        )
    }
}
