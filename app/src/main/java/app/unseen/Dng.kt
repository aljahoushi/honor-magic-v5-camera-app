package app.unseen

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Writes a 16-bit linear DNG: the merged burst before any tone or look, for Lightroom and friends. */
class DngFile(private val make: String, private val model: String) {
    private class Tag(val id: Int, val type: Int, val count: Int, val data: ByteArray)
    private val tags = ArrayList<Tag>()

    private fun bytes(n: Int, f: ByteBuffer.() -> Unit) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN).apply(f).array()
    private fun short(id: Int, vararg v: Int) { tags += Tag(id, 3, v.size, bytes(v.size * 2) { v.forEach { putShort(it.toShort()) } }) }
    private fun long(id: Int, v: Int) { tags += Tag(id, 4, 1, bytes(4) { putInt(v) }) }
    private fun byte(id: Int, vararg v: Int) { tags += Tag(id, 1, v.size, bytes(v.size) { v.forEach { put(it.toByte()) } }) }
    private fun text(id: Int, s: String) { val b = s.toByteArray(Charsets.US_ASCII) + 0; tags += Tag(id, 2, b.size, b) }
    private fun ratio(id: Int, signed: Boolean, vararg v: Float) {
        tags += Tag(id, if (signed) 10 else 5, v.size, bytes(v.size * 8) { v.forEach { putInt((it * 10000).roundToInt()); putInt(10000) } })
    }

    fun write(out: OutputStream, w: Int, h: Int, colorMatrix: FloatArray, illuminant: Int, neutral: FloatArray, baseline: Float,
              orientation: Int, iso: Int, seconds: Double, aperture: Float, focal: Float, pixels: ((ByteArray, Int) -> Unit) -> Unit) {
        long(254, 0); long(256, w); long(257, h); short(258, 16, 16, 16); short(259, 1); short(262, 34892)
        text(271, make); text(272, model); long(273, 0); short(274, orientation); short(277, 3); long(278, h); long(279, w * h * 6)
        short(284, 1); text(305, "Unseen")
        tags += Tag(33434, 5, 1, bytes(8) {
            if (seconds < 1) { putInt(1000); putInt((1000 / seconds).roundToInt()) } else { putInt((seconds * 1000).roundToInt()); putInt(1000) }
        })
        ratio(33437, false, aperture); short(34855, iso.coerceAtMost(65535)); ratio(37386, false, focal)
        byte(50706, 1, 4, 0, 0); byte(50707, 1, 1, 0, 0); text(50708, "$make $model"); short(50717, 65535, 65535, 65535)
        ratio(50721, true, *colorMatrix); ratio(50728, false, *neutral); ratio(50730, true, baseline); short(50778, illuminant)
        tags.sortBy { it.id }

        val dir = 8 + 2 + tags.size * 12 + 4
        val extra = ByteArrayOutputStream()
        val total = dir + tags.sumOf { if (it.data.size > 4) (it.data.size + 1) / 2 * 2 else 0 }
        val head = ByteBuffer.allocate(dir).order(ByteOrder.LITTLE_ENDIAN)
        head.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8).putShort(tags.size.toShort())
        for (t in tags) {
            head.putShort(t.id.toShort()).putShort(t.type.toShort()).putInt(t.count)
            when {
                t.id == 273 -> head.putInt(total)
                t.data.size <= 4 -> head.put(t.data.copyOf(4))
                else -> { head.putInt(dir + extra.size()); extra.write(t.data); if (extra.size() % 2 == 1) extra.write(0) }
            }
        }
        head.putInt(0)
        out.write(head.array()); out.write(extra.toByteArray())
        pixels { b, n -> out.write(b, 0, n) }
    }
}
