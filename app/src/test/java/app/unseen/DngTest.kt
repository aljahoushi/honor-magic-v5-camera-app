package app.unseen

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class DngTest {
    /** A grey-ramp file; also left in build/ so an outside RAW reader can open it. */
    @Test fun writesReadableLinearDng() {
        val w = 640; val h = 480
        val f = File("build/test.dng"); f.parentFile.mkdirs()
        val neutral = floatArrayOf(.5f, 1f, .6f)
        f.outputStream().buffered().use { o ->
            DngFile("HONOR", "MBH-N49").write(o, w, h, floatArrayOf(.9f, -.3f, -.1f, -.4f, 1.3f, .1f, 0f, .2f, .6f), 21, neutral, 1.5f, 6, 200, 1 / 120.0, 1.6f, 5.5f) { put ->
                val b = ByteArray(w * h * 6); var k = 0
                for (y in 0 until h) for (x in 0 until w) for (c in 0..2) { val v = (x * 65535f / w * neutral[c]).toInt(); b[k++] = v.toByte(); b[k++] = (v shr 8).toByte() }
                put(b, k)
            }
        }
        val head = f.readBytes().copyOf(4)
        assertEquals(listOf<Byte>('I'.code.toByte(), 'I'.code.toByte(), 42, 0), head.toList())
        assert(f.length() > w * h * 6)
    }
}
