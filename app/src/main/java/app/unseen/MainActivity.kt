package app.unseen

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.camera2.CameraCharacteristics
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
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
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity(), Renderer.Listener {
    private lateinit var renderer: Renderer
    private lateinit var rig: CameraRig
    private lateinit var saver: Saver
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
    private lateinit var compare: TextView
    private lateinit var record: TextView
    private lateinit var flip: TextView

    private var mode = Mode.PULSE
    private val strengths = Mode.entries.associateWith { it.start }.toMutableMap()
    private var lens: Lens? = null
    private var frontAt = -1 // index into rig.front, or -1 for the back cameras
    private var torchOn = false
    private var rawOn = false
    private var video: Saver.Video? = null
    private var asked = false
    private var visible = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getPreferences(MODE_PRIVATE)
        mode = Mode.entries.firstOrNull { it.name == prefs.getString("mode", null) } ?: Mode.PULSE
        renderer = Renderer(assets, this)
        saver = Saver(this)
        rig = CameraRig(this, renderer) { m -> runOnUiThread { say(m) } }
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
            contentDescription = "Live picture. Tap to measure the light again."
            onSplit = { renderer.split = it }
            onTap = { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); renderer.restart(); rig.remeter() }
            onZoom = { rig.zoomBy(it) }
        }
        lensRow = row(6)
        val picture = FrameLayout(this).apply {
            addView(surface); addView(glass)
            addView(lensRow, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(10) })
        }

        light = pill("Light") { torchOn = !torchOn; lit(it, torchOn); rig.torch(torchOn) }
        raw = pill("RAW") {
            rawOn = !rawOn; lit(it, rawOn); startCamera()
            if (rawOn) say("Each photo also saves the untouched sensor file.")
        }
        compare = pill("Compare") { glass.compare = !glass.compare; lit(it, glass.compare) }
        val limits = pill("Limits") { showLimits() }
        val bar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), dp(6), dp(12), dp(6)); clipToPadding = false
            addView(row(8, light, raw, compare, limits))
        }

        tip = TextView(this).apply { textSize = 14f; setTextColor(DIM); setPadding(dp(16), dp(8), dp(16), 0); minLines = 2 }
        sliderName = TextView(this).apply { textSize = 14f; setTextColor(BONE); minWidth = dp(82) }
        slider = SeekBar(this).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(SODIUM); thumbTintList = ColorStateList.valueOf(SODIUM)
            progressBackgroundTintList = ColorStateList.valueOf(DIM)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { strengths[mode] = v / 1000f; renderer.strength = v / 1000f }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = Unit
            })
        }
        val sliderRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(4), 0)
            addView(sliderName); addView(slider, LinearLayout.LayoutParams(0, dp(44), 1f))
        }

        modeRow = row(8)
        Mode.entries.forEach { m -> modeRow.addView(pill(m.label) { pick(m) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }) }
        modeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false
            setPadding(dp(16), dp(4), dp(8), dp(4)); addView(modeRow)
        }
        // Runs on every width change too, so folding never hides the current mode.
        modeScroll.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) modeScroll.post { showMode() } }

        flip = pill("Flip") { flipCamera() }
        record = pill("Record") { if (video == null) startVideo() else stopVideo() }
        val shutter = Shutter(this).apply { setOnClickListener { shoot() } }
        val shoot = LinearLayout(this).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), dp(6), dp(16), dp(10))
            addView(FrameLayout(context).apply { addView(flip, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(shutter, LinearLayout.LayoutParams(dp(68), dp(68)))
            addView(FrameLayout(context).apply { addView(record, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tip); addView(sliderRow); addView(modeScroll); addView(shoot)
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
        mode = m
        for (i in 0 until modeRow.childCount) lit(modeRow.getChildAt(i) as TextView, i == m.ordinal)
        tip.text = m.tip
        sliderName.text = m.slider
        slider.contentDescription = m.slider
        slider.progress = (strengths.getValue(m) * 1000).toInt()
        renderer.strength = strengths.getValue(m)
        glass.showPulse = m == Mode.PULSE
        glass.bpm = 0; glass.trace = FloatArray(0); glass.note = ""
        showMode()
        renderer.mode(m); rig.mode(m)
        getPreferences(MODE_PRIVATE).edit().putString("mode", m.name).apply()
    }

    private fun showMode() {
        val c = modeRow.getChildAt(mode.ordinal)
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
        val id = lens?.id ?: return
        light.visibility = if (rig.hasTorch(id)) View.VISIBLE else View.GONE
        raw.visibility = if (rig.rawSize(id) != null) View.VISIBLE else View.GONE
        flip.visibility = if (rig.front.isNotEmpty() && rig.back.isNotEmpty()) View.VISIBLE else View.INVISIBLE
    }

    private fun flipCamera() {
        // A foldable has a selfie camera on each screen, so Flip walks through all of them.
        frontAt = if (frontAt + 1 < rig.front.size) frontAt + 1 else -1
        lens = if (frontAt >= 0) rig.front[frontAt] else rig.back.minBy { kotlin.math.abs(it.factor - 1) }
        torchOn = false; lit(light, false); rig.torch(false)
        startCamera()
    }

    private fun showLimits() = disk.execute {
        val text = try { hardwareReport(rig, this) } catch (e: Exception) { "Couldn't read the cameras: ${e.message}" }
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
        rig.start(l, mode, rawOn && rig.rawSize(l.id) != null)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else if (!asked) { asked = true; requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<String>, r: IntArray) {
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
        rig.stop()
        super.onPause()
    }

    override fun onDestroy() { rig.close(); renderer.close(); disk.shutdown(); super.onDestroy() }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        renderer.rotate(display?.rotation ?: 0)
        surface.rootView.requestLayout()
    }

    // ---- saving ----

    private fun save(what: String, block: () -> Unit) = disk.execute {
        val m = try { block(); what } catch (e: Exception) { Log.e("Unseen", "save", e); "Not saved: ${e.message}" }
        runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }
    }

    private fun shoot() {
        surface.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        glass.animate().cancel(); glass.alpha = 0f; glass.animate().alpha(1f).setDuration(180).start()
        val m = mode
        renderer.photo { b -> if (b != null) save("Photo saved") { saver.photo(b, m) } else runOnUiThread { say("No picture yet.") } }
        val l = lens ?: return
        if (rawOn && rig.rawSize(l.id) != null) {
            val o = rawOrientation(l.id)
            rig.shootRaw { i, r, c -> save("RAW saved") { i.use { saver.raw(it, r, c, o) } } }
        }
    }

    private fun rawOrientation(id: String): Int {
        val c = rig.chars(id)
        val sensor = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val turn = (display?.rotation ?: 0) * 90
        val front = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        return when ((if (front) sensor + turn else sensor - turn + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun startVideo() {
        val tall = (display?.rotation ?: 0) % 2 == 0
        val v = try { saver.Video(if (tall) 1080 else 1440, if (tall) 1440 else 1080, mode) }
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
        renderer.record(null) { save("Video saved") { if (!v.finish()) error("nothing was recorded") } }
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.onKeyDown(code, e)
        if (e.repeatCount == 0) shoot()
        return true
    }

    // ---- from the GL thread ----

    override fun onPulse(bpm: Int, trace: FloatArray) = runOnUiThread { glass.bpm = bpm; glass.trace = trace; glass.invalidate() }
    override fun onStacked(frames: Int) = runOnUiThread { if (mode == Mode.DARK) glass.note = "$frames frames deep" }
    override fun onRenderError(message: String) { Log.e("Unseen", message); runOnUiThread { say("Picture engine stopped: $message") } }
}
