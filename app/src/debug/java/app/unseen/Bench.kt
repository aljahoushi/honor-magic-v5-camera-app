package app.unseen

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.opengl.GLES30.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch

/**
 * Develops a recorded burst without the interface, to test the engine on a real GPU driver:
 * CLASSPATH=app-debug.apk app_process / app.unseen.Bench app-debug.apk burst.raw width height noiseS noiseO out
 */
object Bench {
    @JvmStatic fun main(a: Array<String>) {
        Program.strict = true
        val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
        AssetManager::class.java.getMethod("addAssetPath", String::class.java).invoke(assets, a[0])
        val w = a[2].toInt(); val h = a[3].toInt()
        val all = File(a[1]).readBytes(); val one = w * h * 2
        val plates = List(all.size / one) { i -> Plate(w, h, w * 2, ByteBuffer.allocateDirect(one).order(ByteOrder.nativeOrder()).put(all, i * one, one).apply { rewind() }) }
        System.gc()
        val shot = Shot(plates, intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f }, 1023f, floatArrayOf(a[4].toFloat(), a[5].toFloat()),
            floatArrayOf(1 / .55f, 1f, 1 / .7f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), FloatArray(4) { 1f }, 1, 1, 0f, 0f,
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), 21, floatArrayOf(.55f, 1f, .7f), 1f, 100, .01, 1.6f, 5.5f, 0, Look.NATURAL, Frame.FULL, false, true)
        val room = Darkroom(assets) { s, ow, oh, px ->
            File(a[6] + ".dng").outputStream().buffered().use { DngFile("Bench", "Bench").write(it, ow, oh, s.colorMatrix, 21, s.neutral, 0f, 1, 100, .01, 1.6f, 5.5f, px) }
        }
        val done = CountDownLatch(1); val t = System.nanoTime()
        room.develop(shot) { r ->
            r.onSuccess { p -> File(a[6] + ".png").outputStream().use { p.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; println("ok ${p.bitmap.width}x${p.bitmap.height} frames ${p.frames} ${(System.nanoTime() - t) / 1_000_000} ms") }
            r.onFailure { println("FAILED"); it.printStackTrace(System.out) }
            done.countDown()
        }
        done.await(); System.exit(0)
    }
}
