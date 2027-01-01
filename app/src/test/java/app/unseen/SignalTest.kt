package app.unseen

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SignalTest {
    private fun face(bpm: Double, amp: Double, seed: Long): Int {
        val rnd = Random(seed); val e = PulseEstimator(); var t = 0.0
        repeat(12 * 30) {
            val p = amp * sin(2 * PI * bpm / 60 * t)
            val light = 1 + 0.01 * sin(2 * PI * 0.25 * t) // slow brightness drift
            fun n() = rnd.nextGaussian() * 0.0002
            e.add(t, .62 * light * (1 + .33 * p) + n(), .45 * light * (1 + .77 * p) + n(), .38 * light * (1 + .53 * p) + n())
            t += 1 / 30.0 + rnd.nextGaussian() * 0.002
        }
        return e.bpm
    }

    @Test fun findsPulseOnSkin() {
        for (b in listOf(50, 72, 95, 140)) assertTrue("$b -> ${face(b.toDouble(), .004, 1)}", abs(face(b.toDouble(), .004, 1) - b) <= 3)
    }

    @Test fun mostlyStaysSilentWithoutAPulse() {
        val wrong = (1L..100L).count { face(70.0, 0.0, it) != 0 }
        println("false readings on pure noise: $wrong/100")
        assertTrue("$wrong/100", wrong <= 5)
    }

    @Test fun staysSilentOnAStillOrSlowPicture() {
        val still = PulseEstimator(); val slow = PulseEstimator()
        for (i in 0 until 360) still.add(i / 30.0, .5 + 1e-6 * sin(i / 5.0), .5, .4)
        for (i in 0 until 60) slow.add(i / 5.0, .6 + .004 * sin(i * 1.5), .45, .4)
        assertEquals(0, still.bpm); assertEquals(0, slow.bpm)
    }

    @Test fun findsPulseThroughFingertip() {
        val rnd = Random(3); val e = PulseEstimator()
        for (i in 0 until 360) { val t = i / 30.0
            e.add(t, .7 + .008 * sin(2 * PI * 1.1 * t) + rnd.nextGaussian() * .001, .08, .05) }
        assertEquals(66.0, e.bpm.toDouble(), 3.0)
    }

    @Test fun decorrelationSeparatesColours() {
        // Beige wall whose channels move together, with a barely redder mark on half of it.
        val rnd = Random(5); val n = 4096; val px = FloatArray(n * 4)
        for (i in 0 until n) { val l = .1 * rnd.nextGaussian(); val m = if (i % 2 == 0) .008 else -.008
            px[i * 4] = (.6 + l + m).toFloat(); px[i * 4 + 1] = (.5 + l - m).toFloat(); px[i * 4 + 2] = (.4 + l + rnd.nextGaussian() * .004).toFloat() }
        val d = Decorrelation(); d.update(px, n)
        fun avg(par: Int) = DoubleArray(3) { r -> (0 until n).filter { it % 2 == par }.map { i -> (0..2).sumOf { (d.matrix[r * 3 + it] * (px[i * 4 + it] - d.mean[it])).toDouble() } }.average() }
        val a = avg(0); val b = avg(1)
        val gap = kotlin.math.sqrt((0..2).sumOf { (a[it] - b[it]) * (a[it] - b[it]) })
        println("colour gap 0.023 -> $gap"); assertTrue("$gap", gap > .2)
        assertEquals(d.matrix[1], d.matrix[3], 1e-4f)
    }
}
