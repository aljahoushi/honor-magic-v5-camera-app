package app.unseen

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Estimates a pulse from the average colour of skin over the last few seconds. */
class PulseEstimator {
    private class Sample(val t: Double, val r: Double, val g: Double, val b: Double)
    private val samples = ArrayDeque<Sample>()

    /** Beats per minute, or 0 while no clear rhythm is present. */
    var bpm = 0; private set
    /** Most recent waveform, roughly -1..1. */
    var trace = FloatArray(0); private set
    private var lastRun = 0.0

    fun reset() { samples.clear(); bpm = 0; trace = FloatArray(0); lastRun = 0.0 }

    fun add(t: Double, r: Double, g: Double, b: Double) {
        if (samples.isNotEmpty() && t <= samples.last().t) return
        samples.addLast(Sample(t, r, g, b))
        while (t - samples.first().t > WINDOW) samples.removeFirst()
        if (t - lastRun > 0.25 && t - samples.first().t > 3.0) { lastRun = t; run() }
    }

    private fun run() {
        val s = samples.toList()
        val span = s.last().t - s.first().t
        val n = (span * RATE).toInt()
        val c = Array(3) { DoubleArray(n) }
        var j = 0
        for (i in 0 until n) {
            val t = s.first().t + i / RATE
            while (j < s.size - 2 && s[j + 1].t < t) j++
            val a = s[j]; val b = s[j + 1]
            val f = ((t - a.t) / (b.t - a.t)).coerceIn(0.0, 1.0)
            c[0][i] = a.r + (b.r - a.r) * f; c[1][i] = a.g + (b.g - a.g) * f; c[2][i] = a.b + (b.b - a.b) * f
        }
        val mean = c.map { it.average().coerceAtLeast(1e-4) }
        val fingertip = mean[0] > 2.5 * mean[1]
        val x = if (fingertip) {
            // Light through a finger is almost all red; use green only if red is blown out.
            highPass(c[if (mean[0] > 0.97) 1 else 0])
        } else {
            // POS projection (Wang et al.): cancels brightness changes, keeps the blood-colour change.
            val (rn, gn, bn) = List(3) { k -> highPass(DoubleArray(n) { c[k][it] / mean[k] }) }
            val s1 = DoubleArray(n) { gn[it] - bn[it] }
            val s2 = DoubleArray(n) { gn[it] + bn[it] - 2 * rn[it] }
            val q = sd(s1) / sd(s2).coerceAtLeast(1e-12)
            DoubleArray(n) { s1[it] + q * s2[it] }
        }
        val scale = (sd(x) * 2.5).coerceAtLeast(1e-9)
        val shown = minOf(n, (5 * RATE).toInt())
        trace = FloatArray(shown) { (x[n - shown + it] / scale).coerceIn(-1.0, 1.0).toFloat() }
        // No reading without enough frames, or when the change is too faint to be blood or too strong to be anything but movement.
        if (span < 6.0 || s.size / span < 12 || sd(x) !in 1.5e-4..0.05) { bpm = 0; return }

        val power = DoubleArray(HI - LO + 1) { k ->
            val w = 2 * PI * (LO + k) / 60.0 / RATE
            var re = 0.0; var im = 0.0
            for (i in 0 until n) {
                val h = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
                re += h * x[i] * cos(w * i); im += h * x[i] * sin(w * i)
            }
            re * re + im * im
        }
        val best = power.indices.maxBy { power[it] }
        // Share of all band power within +-9 bpm of the peak; noise spreads out, a heart doesn't.
        val near = power.indices.filter { abs(it - best) <= 9 }.sumOf { power[it] }
        val clear = near / power.sum().coerceAtLeast(1e-30) > 0.55 && best > 0 && best < power.size - 1
        bpm = if (clear) LO + best else 0
    }

    private fun highPass(x: DoubleArray): DoubleArray {
        val half = (RATE * 0.75).toInt()
        val sum = DoubleArray(x.size + 1)
        for (i in x.indices) sum[i + 1] = sum[i] + x[i]
        return DoubleArray(x.size) {
            val a = maxOf(0, it - half); val b = minOf(x.size, it + half + 1)
            x[it] - (sum[b] - sum[a]) / (b - a)
        }
    }

    private fun sd(x: DoubleArray): Double {
        val m = x.average()
        return sqrt(x.sumOf { (it - m) * (it - m) } / x.size)
    }

    private companion object {
        const val WINDOW = 12.0
        const val RATE = 30.0
        const val LO = 42
        const val HI = 180
    }
}

/** Works out the colour transform that spreads a scene's colours evenly in every direction. */
class Decorrelation {
    val mean = FloatArray(3)
    /** Symmetric, so row/column order does not matter to GL. */
    val matrix = FloatArray(9)
    private var primed = false

    fun reset() { primed = false }

    /** rgba: floats, four per pixel. */
    fun update(rgba: FloatArray, pixels: Int) {
        val m = DoubleArray(3)
        for (i in 0 until pixels) for (c in 0..2) m[c] += rgba[i * 4 + c] / pixels.toDouble()
        val a = Array(3) { DoubleArray(3) }
        for (i in 0 until pixels) for (r in 0..2) for (c in r..2)
            a[r][c] += (rgba[i * 4 + r] - m[r]) * (rgba[i * 4 + c] - m[c]) / pixels
        for (r in 0..2) for (c in 0 until r) a[r][c] = a[c][r]

        val v = Array(3) { r -> DoubleArray(3) { if (it == r) 1.0 else 0.0 } }
        repeat(12) { // Jacobi rotations; converges in a handful of sweeps for 3x3
            for (p in 0..1) for (q in p + 1..2) {
                if (abs(a[p][q]) < 1e-15) continue
                val th = (a[q][q] - a[p][p]) / (2 * a[p][q])
                val t = (if (th >= 0) 1.0 else -1.0) / (abs(th) + sqrt(th * th + 1))
                val co = 1 / sqrt(t * t + 1); val si = t * co
                for (k in 0..2) { val x = a[k][p]; val y = a[k][q]; a[k][p] = co * x - si * y; a[k][q] = si * x + co * y }
                for (k in 0..2) { val x = a[p][k]; val y = a[q][k]; a[p][k] = co * x - si * y; a[q][k] = si * x + co * y }
                for (k in 0..2) { val x = v[k][p]; val y = v[k][q]; v[k][p] = co * x - si * y; v[k][q] = si * x + co * y }
            }
        }
        val gain = DoubleArray(3) { (SPREAD / sqrt(a[it][it].coerceAtLeast(1e-9))).coerceAtMost(MAX_GAIN) }
        val ease = if (primed) 0.15f else 1f
        primed = true
        for (r in 0..2) {
            mean[r] += (m[r].toFloat() - mean[r]) * ease
            for (c in 0..2) {
                val t = (0..2).sumOf { v[r][it] * gain[it] * v[c][it] }.toFloat()
                matrix[r * 3 + c] += (t - matrix[r * 3 + c]) * ease
            }
        }
    }

    private companion object {
        const val SPREAD = 0.18
        const val MAX_GAIN = 22.0 // beyond this it is mostly sensor noise
    }
}
