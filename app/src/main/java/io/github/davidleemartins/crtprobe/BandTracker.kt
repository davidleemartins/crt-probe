package io.github.davidleemartins.crtprobe

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * Finds and follows the CRT band in the camera preview.
 *
 * With an exposure of about half a refresh period, each frame shows part of the
 * CRT lit and part dark, with two sharp horizontal edges. If the camera's frame
 * rate doesn't exactly match the CRT, those edges creep up or down at a steady
 * rate. Measuring that rate (pixels per second) tells us how far off the timing
 * is, using the CRT itself as the reference instead of the phone's clock.
 *
 * Plain Kotlin (no Android) so it can be unit-tested.
 */
object BandTracker {

    /** Edge rows in a brightness profile (NaN when not found). */
    data class Edges(
        /** Lit above, dark below. */
        val falling: Double,
        /** Dark above, lit below. */
        val rising: Double,
        val contrast: Double,
    )

    data class Sample(val tMs: Long, val edges: Edges)

    data class Slope(
        val pxPerSec: Double,
        val points: Int,
        val spanSec: Double,
        val meanRow: Double,
        val edge: String,
    )

    /** Box-smooth a row profile. */
    fun smooth(p: FloatArray, radius: Int = 2): DoubleArray {
        val out = DoubleArray(p.size)
        for (i in p.indices) {
            var sum = 0.0
            var n = 0
            for (j in max(0, i - radius)..min(p.size - 1, i + radius)) { sum += p[j]; n++ }
            out[i] = sum / n
        }
        return out
    }

    /**
     * Find the falling and rising band edges in a row-brightness profile.
     * Rows within [margin] of the top/bottom are ignored (bezel). If a previous
     * edge position is known, only rows within [searchRadius] of it are
     * searched, which keeps the tracker on the moving band edge rather than a
     * static edge such as the screen border.
     */
    fun findEdges(
        profile: FloatArray,
        prevFalling: Double = Double.NaN,
        prevRising: Double = Double.NaN,
        searchRadius: Int = 30,
        margin: Double = 0.06,
        minContrast: Double = 30.0,
    ): Edges {
        val p = smooth(profile)
        val n = p.size
        val lo = max(2, (n * margin).toInt())
        val hi = min(n - 3, n - (n * margin).toInt())
        if (hi - lo < 10) return Edges(Double.NaN, Double.NaN, 0.0)
        var mx = -Double.MAX_VALUE
        var mn = Double.MAX_VALUE
        for (i in lo until hi) { mx = max(mx, p[i]); mn = min(mn, p[i]) }
        val contrast = mx - mn
        if (contrast < minContrast) return Edges(Double.NaN, Double.NaN, contrast)

        val g = DoubleArray(n)
        for (i in lo until hi) g[i] = p[i + 2] - p[i - 2]
        val threshold = 0.25 * contrast

        fun pick(prev: Double, sign: Int): Double {
            val a = if (prev.isFinite()) max(lo + 1, prev.toInt() - searchRadius) else lo + 1
            val b = if (prev.isFinite()) min(hi - 2, prev.toInt() + searchRadius) else hi - 2
            var best = -1
            var bestVal = threshold
            for (i in a..b) {
                val v = sign * g[i]
                if (v > bestVal) { bestVal = v; best = i }
            }
            if (best < 0) return Double.NaN
            // Parabolic sub-row refinement of the gradient peak.
            val y0 = sign * g[best - 1]
            val y1 = sign * g[best]
            val y2 = sign * g[best + 1]
            val denom = y0 - 2 * y1 + y2
            val off = if (denom != 0.0) (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5) else 0.0
            return best + off
        }
        return Edges(pick(prevFalling, -1), pick(prevRising, 1), contrast)
    }

    /**
     * Drift rate of the band from a series of samples: the least-squares slope
     * of the edge row over time, using the longest stretch where one edge was
     * tracked continuously (no gaps, no jumps over [maxStep] rows).
     */
    fun slope(samples: List<Sample>, maxStep: Double = 12.0, minPoints: Int = 10, minSpanSec: Double = 0.8): Slope? {
        var best: Slope? = null
        for (edge in listOf("falling", "rising")) {
            val v = samples.map { if (edge == "falling") it.edges.falling else it.edges.rising }
            var start = 0
            while (start < samples.size) {
                if (!v[start].isFinite()) { start++; continue }
                var end = start
                while (end + 1 < samples.size && v[end + 1].isFinite() && abs(v[end + 1] - v[end]) <= maxStep) end++
                val count = end - start + 1
                val span = (samples[end].tMs - samples[start].tMs) / 1000.0
                if (count >= minPoints && span >= minSpanSec) {
                    val ts = (start..end).map { samples[it].tMs / 1000.0 }
                    val ys = (start..end).map { v[it] }
                    val tm = ts.average()
                    val ym = ys.average()
                    var num = 0.0
                    var den = 0.0
                    for (i in ts.indices) { num += (ts[i] - tm) * (ys[i] - ym); den += (ts[i] - tm) * (ts[i] - tm) }
                    if (den > 0) {
                        val s = Slope(num / den, count, span, ym, edge)
                        if (best == null || s.points > best.points) best = s
                    }
                }
                start = end + 1
            }
        }
        return best
    }

    /** Mean edge row over samples (the edge with more valid samples), or NaN. */
    fun meanRow(samples: List<Sample>): Pair<String, Double> {
        val f = samples.map { it.edges.falling }.filter { it.isFinite() }
        val r = samples.map { it.edges.rising }.filter { it.isFinite() }
        return if (f.size >= r.size) "falling" to (if (f.isEmpty()) Double.NaN else f.average())
        else "rising" to r.average()
    }

    /**
     * Two-point calibration. The band drifts at a rate proportional to
     * (frame duration - CRT period). Measure the drift s0 at frame duration f0
     * and s1 at f0 + delta; the frame duration with zero drift is
     *   f* = f0 - s0 * delta / (s1 - s0).
     * Returns NaN if the two slopes are too close to tell apart.
     */
    fun zeroDriftFrameDuration(f0Ns: Long, s0: Double, deltaNs: Long, s1: Double): Double {
        val ds = s1 - s0
        if (abs(ds) < 1e-6) return Double.NaN
        return f0Ns - s0 * deltaNs / ds
    }

    /**
     * Pixels of band movement per microsecond of phase shift, from the same
     * two measurements: changing every frame by delta µs moves the band by
     * (s1 - s0) px/s at [fps] frames per second.
     */
    fun pxPerMicrosecond(s0: Double, s1: Double, deltaNs: Long, fps: Double): Double =
        (s1 - s0) / (deltaNs / 1000.0 * fps)
}
