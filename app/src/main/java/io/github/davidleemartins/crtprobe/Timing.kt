package io.github.davidleemartins.crtprobe

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/*
 * Timing math for filming a CRT without a rolling band.
 *
 * A CRT redraws the picture top to bottom once per refresh period T = 1 / R
 * (R = refresh rate in Hz). A rolling-shutter phone sensor also reads out top
 * to bottom. If every camera frame lasts exactly k whole refresh periods
 * (frame duration = k * T), every frame starts at the same point in the CRT's
 * scan, so whatever dark band remains stays in the same place instead of
 * rolling through the picture.
 *
 * Exposure: if the exposure time is also a whole number of refresh periods,
 * every sensor row collects light for the same number of complete CRT scans,
 * which minimizes the band itself. We default to one period (1 / R).
 *
 * This file is plain Kotlin (no Android APIs) so it can be unit-tested on a PC.
 */

data class TimingPlan(
    val refreshHz: Double,
    /** One CRT refresh period, in nanoseconds (1e9 / refreshHz). */
    val periodNs: Double,
    /** Number of CRT refreshes per camera frame. */
    val k: Int,
    /** Requested SENSOR_FRAME_DURATION in ns: round(k * periodNs). */
    val frameDurationNs: Long,
    /** Requested SENSOR_EXPOSURE_TIME in ns. */
    val exposureNs: Long,
    /** Frame rate implied by the requested frame duration. */
    val targetFps: Double,
    val notes: List<String>,
)

object Timing {
    /** Frame rate we aim for when choosing k automatically. */
    const val TARGET_FPS = 30.0

    fun periodNs(refreshHz: Double): Double = 1e9 / refreshHz

    /**
     * Choose k (CRT refreshes per camera frame) and build the request values.
     *
     * Automatic k:
     *   preferred k = round(R / 30), so 60.15 Hz -> k = 2 -> 30.075 fps,
     *   and 50 Hz -> k = 2 -> 25 fps (PAL).
     *   If that would make the frame shorter than the camera's minimum frame
     *   duration for the streams in use, k is raised to the smallest value that
     *   fits: k = ceil(minFrameDuration / T). Example: 70.09 Hz prefers k = 2
     *   (35.0 fps); if the camera's minimum frame duration is 33.33 ms, k becomes
     *   3 (23.4 fps). This replaces an earlier "cap at 30 fps" rule, which would
     *   have wrongly pushed 60.15 Hz (30.075 fps) down to k = 3.
     *
     * @param minFrameDurationNs the camera's minimum frame duration for the
     *        configured streams (0 if unknown).
     * @param exposureMinNs / exposureMaxNs the sensor's exposure time range.
     * @param kOverride force k (null = automatic). Values below the minimum are
     *        allowed on purpose so the HAL's behavior can be tested, with a note.
     * @param exposurePeriods exposure length in refresh periods (1..k).
     */
    fun plan(
        refreshHz: Double,
        minFrameDurationNs: Long,
        exposureMinNs: Long,
        exposureMaxNs: Long,
        kOverride: Int? = null,
        exposurePeriods: Int = 1,
    ): TimingPlan {
        require(refreshHz in 1.0..1000.0) { "Refresh rate must be between 1 and 1000 Hz" }
        val t = periodNs(refreshHz)
        val notes = mutableListOf<String>()

        val preferredK = max(1, (refreshHz / TARGET_FPS).roundToInt())
        // Smallest k with k * T >= minFrameDuration. The small epsilon stops
        // floating-point noise (e.g. 2.0000000001) from bumping k up by one.
        val minK = if (minFrameDurationNs > 0) {
            max(1, ceil(minFrameDurationNs / t - 1e-6).toInt())
        } else 1

        val k = when {
            kOverride != null -> {
                require(kOverride >= 1) { "k must be at least 1" }
                if (kOverride < minK) {
                    notes += "k=$kOverride is below the camera's minimum frame duration " +
                        "(needs k>=$minK); the camera will probably lengthen the frames."
                }
                kOverride
            }
            minK > preferredK -> {
                notes += "k raised from $preferredK to $minK to respect the camera's " +
                    "minimum frame duration (${fmtUs(minFrameDurationNs.toDouble())} µs)."
                minK
            }
            else -> preferredK
        }

        val frameDurationNs = (k * t).roundToLong()

        val periods = exposurePeriods.coerceIn(1, k)
        if (periods != exposurePeriods) notes += "Exposure periods limited to 1..$k."
        var exposureNs = (periods * t).roundToLong()
        val maxAllowed = min(exposureMaxNs, frameDurationNs)
        if (exposureNs > maxAllowed) {
            notes += "Exposure clamped from ${fmtUs(exposureNs.toDouble())} µs to " +
                "${fmtUs(maxAllowed.toDouble())} µs (sensor/frame limit)."
            exposureNs = maxAllowed
        }
        if (exposureNs < exposureMinNs) {
            notes += "Exposure raised to the sensor minimum ${fmtUs(exposureMinNs.toDouble())} µs."
            exposureNs = exposureMinNs
        }

        return TimingPlan(
            refreshHz = refreshHz,
            periodNs = t,
            k = k,
            frameDurationNs = frameDurationNs,
            exposureNs = exposureNs,
            targetFps = 1e9 / frameDurationNs,
            notes = notes,
        )
    }

    /**
     * Summarize one test run.
     *
     * Effective frame interval uses the whole span:
     *   (last timestamp - first timestamp) / (last frame number - first frame number)
     * which averages out per-frame jitter and stays correct if frames were dropped.
     * Jitter statistics (std dev, min, max) use consecutive frames only.
     *
     * Band drift: the camera effectively "locks" to a refresh rate of
     *   k / interval. The band moves at the beat frequency between that and the
     *   entered refresh rate: beat = |k / interval - R| Hz, i.e. it crosses the
     *   screen once every 1 / beat seconds. This is relative to the ENTERED
     *   rate; if the CRT's real rate differs, the band drifts by that error too.
     */
    fun summarize(label: String, plan: TimingPlan, frames: List<FrameRecord>): RunStats {
        val sorted = frames.sortedBy { it.frameNumber }
        val intervals = ArrayList<Double>()
        var dropped = 0L
        for (i in 1 until sorted.size) {
            val gap = sorted[i].frameNumber - sorted[i - 1].frameNumber
            if (gap == 1L) {
                intervals += (sorted[i].timestampNs - sorted[i - 1].timestampNs).toDouble()
            } else if (gap > 1) {
                dropped += gap - 1
            }
        }

        val spanInterval = if (sorted.size >= 2) {
            val dn = sorted.last().frameNumber - sorted.first().frameNumber
            if (dn > 0) (sorted.last().timestampNs - sorted.first().timestampNs).toDouble() / dn else Double.NaN
        } else Double.NaN

        val meanI = intervals.averageOrNaN()
        val stdI = intervals.stdDevOrNaN()
        val expected = plan.k * plan.periodNs
        val lockedHz = plan.k * 1e9 / spanInterval
        val beat = abs(lockedHz - plan.refreshHz)

        val exp = frames.mapNotNull { it.exposureNs?.toDouble() }
        val fd = frames.mapNotNull { it.frameDurationNs?.toDouble() }
        val skew = frames.mapNotNull { it.rollingShutterSkewNs?.toDouble() }
        val iso = frames.mapNotNull { it.sensitivity?.toDouble() }

        return RunStats(
            label = label,
            plan = plan,
            frameCount = frames.size,
            droppedFrames = dropped,
            reportedExposureMeanNs = exp.averageOrNaN(),
            reportedExposureMinNs = exp.minOrNull() ?: Double.NaN,
            reportedExposureMaxNs = exp.maxOrNull() ?: Double.NaN,
            reportedFrameDurationMeanNs = fd.averageOrNaN(),
            reportedFrameDurationMinNs = fd.minOrNull() ?: Double.NaN,
            reportedFrameDurationMaxNs = fd.maxOrNull() ?: Double.NaN,
            intervalSpanMeanNs = spanInterval,
            intervalMeanNs = meanI,
            intervalStdNs = stdI,
            intervalMinNs = intervals.minOrNull() ?: Double.NaN,
            intervalMaxNs = intervals.maxOrNull() ?: Double.NaN,
            effectiveFps = 1e9 / spanInterval,
            lockErrorPpm = (spanInterval - expected) / expected * 1e6,
            bandCycleSeconds = if (beat > 0) 1.0 / beat else Double.POSITIVE_INFINITY,
            rollingShutterSkewMeanNs = skew.averageOrNaN(),
            sensitivityMean = iso.averageOrNaN(),
        )
    }

    /**
     * Analyze a phase-nudge test: one frame was requested with a longer frame
     * duration. A frame's duration is the time from its start to the next
     * frame's start, so the nudge should show up in the interval
     * timestamp[N+1] - timestamp[N], where N is the tagged frame. We report the
     * intervals around N (as deviation from the baseline) so it's visible if
     * the camera applied the change on a different frame than it reported.
     */
    fun analyzeNudge(
        frames: List<FrameRecord>,
        nudgeNs: Long,
        lastFrameAtSubmit: Long,
    ): NudgeResult {
        val sorted = frames.sortedBy { it.frameNumber }
        val byNumber = sorted.associateBy { it.frameNumber }
        val nudgeFrame = sorted.firstOrNull { it.tag == NUDGE_TAG }

        // Baseline = median consecutive interval, excluding the frames around the nudge.
        val baselineIntervals = ArrayList<Double>()
        for (i in 1 until sorted.size) {
            val a = sorted[i - 1]
            val b = sorted[i]
            if (b.frameNumber - a.frameNumber != 1L) continue
            if (nudgeFrame != null && abs(a.frameNumber - nudgeFrame.frameNumber) <= 4) continue
            baselineIntervals += (b.timestampNs - a.timestampNs).toDouble()
        }
        val baseline = baselineIntervals.medianOrNaN()

        val around = ArrayList<Pair<Long, Double>>()
        if (nudgeFrame != null) {
            for (offset in -3L..5L) {
                val n = nudgeFrame.frameNumber + offset
                val a = byNumber[n]
                val b = byNumber[n + 1]
                if (a != null && b != null) {
                    around += offset to ((b.timestampNs - a.timestampNs) - baseline)
                }
            }
        }
        val measuredShift = around.firstOrNull { it.first == 0L }?.second ?: Double.NaN
        // Where did the largest deviation actually land?
        val peak = around.maxByOrNull { abs(it.second) }

        return NudgeResult(
            nudgeNs = nudgeNs,
            found = nudgeFrame != null,
            nudgeFrameNumber = nudgeFrame?.frameNumber ?: -1,
            framesFromSubmit = if (nudgeFrame != null && lastFrameAtSubmit >= 0)
                nudgeFrame.frameNumber - lastFrameAtSubmit else -1,
            reportedFrameDurationNs = nudgeFrame?.frameDurationNs,
            baselineIntervalNs = baseline,
            measuredShiftNs = measuredShift,
            peakOffset = peak?.first,
            peakShiftNs = peak?.second ?: Double.NaN,
            intervalsAround = around,
        )
    }

    const val NUDGE_TAG = "nudge"

    /**
     * Robust single-setting measurement: the median of consecutive frame
     * intervals. Ignores the occasional doubled frame seen at the camera's
     * maximum rate. NaN if fewer than 2 consecutive frames.
     */
    fun medianInterval(frames: List<FrameRecord>): Double {
        val sorted = frames.sortedBy { it.frameNumber }
        val intervals = ArrayList<Double>()
        for (i in 1 until sorted.size) {
            if (sorted[i].frameNumber - sorted[i - 1].frameNumber == 1L) {
                intervals += (sorted[i].timestampNs - sorted[i - 1].timestampNs).toDouble()
            }
        }
        return intervals.medianOrNaN()
    }

    /**
     * Next request in the calibration loop.
     *
     * The camera's real frame interval is close to proportional to the
     * request (this phone ran ~0.066% fast), so scale the request by
     * target / measured. Rounding inside the camera means this converges to
     * within one of the camera's step sizes, not exactly; [ditherPattern]
     * handles the rest.
     */
    fun scaledRequest(requestNs: Long, measuredNs: Double, targetNs: Double): Long =
        (requestNs * (targetNs / measuredNs)).roundToLong()

    /**
     * Mix two frame-duration requests so the AVERAGE interval equals the target.
     *
     * The camera can only produce certain interval lengths. Given request A
     * (measured interval intA) and request B (intB) on opposite sides of the
     * target, use B for a fraction f = (target - intA) / (intB - intA) of the
     * frames. The pattern repeats every [length] frames via a repeating burst,
     * which works because this camera applies settings per frame. B frames
     * are spread evenly (Bresenham), so the band wobbles by at most one step
     * (microseconds; invisible) instead of drifting.
     */
    fun ditherPattern(
        reqA: Long, intA: Double,
        reqB: Long, intB: Double,
        targetNs: Double,
        length: Int = 20,
    ): DitherPlan {
        require(length >= 1)
        if (intA == intB) return DitherPlan(List(length) { reqA }, intA, 0)
        val f = ((targetNs - intA) / (intB - intA)).coerceIn(0.0, 1.0)
        val nB = (f * length).roundToInt()
        val pattern = (0 until length).map { i ->
            if (((i + 1) * nB) / length > (i * nB) / length) reqB else reqA
        }
        val expected = intA + (intB - intA) * nB / length
        return DitherPlan(pattern, expected, nB)
    }
}

data class DitherPlan(
    /** Frame-duration requests, repeated in order. */
    val pattern: List<Long>,
    /** Expected mean interval in ns. */
    val expectedMeanNs: Double,
    /** How many frames in the pattern use request B. */
    val countB: Int,
)

data class FrameRecord(
    val frameNumber: Long,
    val timestampNs: Long,
    val exposureNs: Long?,
    val frameDurationNs: Long?,
    val sensitivity: Int?,
    val rollingShutterSkewNs: Long?,
    val tag: String?,
)

data class RunStats(
    val label: String,
    val plan: TimingPlan,
    val frameCount: Int,
    val droppedFrames: Long,
    val reportedExposureMeanNs: Double,
    val reportedExposureMinNs: Double,
    val reportedExposureMaxNs: Double,
    val reportedFrameDurationMeanNs: Double,
    val reportedFrameDurationMinNs: Double,
    val reportedFrameDurationMaxNs: Double,
    val intervalSpanMeanNs: Double,
    val intervalMeanNs: Double,
    val intervalStdNs: Double,
    val intervalMinNs: Double,
    val intervalMaxNs: Double,
    val effectiveFps: Double,
    val lockErrorPpm: Double,
    val bandCycleSeconds: Double,
    val rollingShutterSkewMeanNs: Double,
    val sensitivityMean: Double,
) {
    val frameDurationErrorNs: Double get() = reportedFrameDurationMeanNs - plan.frameDurationNs
    val exposureErrorNs: Double get() = reportedExposureMeanNs - plan.exposureNs

    fun report(): String = buildString {
        appendLine("== $label ==")
        appendLine("Refresh entered:     ${"%.3f".format(plan.refreshHz)} Hz  (period ${fmtUs(plan.periodNs)} µs)")
        appendLine("k (refreshes/frame): ${plan.k}")
        appendLine("Requested frame dur: ${fmtUs(plan.frameDurationNs.toDouble())} µs  (${"%.3f".format(plan.targetFps)} fps)")
        appendLine("Reported frame dur:  mean ${fmtUs(reportedFrameDurationMeanNs)}  min ${fmtUs(reportedFrameDurationMinNs)}  max ${fmtUs(reportedFrameDurationMaxNs)} µs")
        appendLine("  error vs request:  ${fmtSignedUs(frameDurationErrorNs)} µs")
        appendLine("Requested exposure:  ${fmtUs(plan.exposureNs.toDouble())} µs")
        appendLine("Reported exposure:   mean ${fmtUs(reportedExposureMeanNs)}  min ${fmtUs(reportedExposureMinNs)}  max ${fmtUs(reportedExposureMaxNs)} µs")
        appendLine("  error vs request:  ${fmtSignedUs(exposureErrorNs)} µs")
        appendLine("Frame interval (timestamps):")
        appendLine("  span mean ${fmtUs(intervalSpanMeanNs)} µs   consecutive mean ${fmtUs(intervalMeanNs)} µs")
        appendLine("  std dev ${fmtUs(intervalStdNs)} µs   min ${fmtUs(intervalMinNs)}   max ${fmtUs(intervalMaxNs)} µs")
        appendLine("Effective fps:       ${"%.3f".format(effectiveFps)}")
        appendLine("Lock error:          ${"%+.1f".format(lockErrorPpm)} ppm vs k x period")
        appendLine("Predicted band cycle vs entered rate: ${fmtSeconds(bandCycleSeconds)}")
        appendLine("Rolling shutter skew: ${fmtUs(rollingShutterSkewMeanNs)} µs   ISO ${"%.0f".format(sensitivityMean)}")
        appendLine("Frames: $frameCount   dropped: $droppedFrames")
        plan.notes.forEach { appendLine("Note: $it") }
    }

    fun tableRow(): String =
        "%8.3f %2d %10s %10s %8s %10s %7s %9s %9s %8.3f %9s".format(
            plan.refreshHz, plan.k,
            fmtUs(plan.frameDurationNs.toDouble()),
            fmtUs(reportedFrameDurationMeanNs),
            fmtSignedUs(frameDurationErrorNs),
            fmtUs(intervalSpanMeanNs),
            fmtUs(intervalStdNs),
            fmtUs(intervalMinNs),
            fmtUs(intervalMaxNs),
            effectiveFps,
            fmtSeconds(bandCycleSeconds),
        )

    companion object {
        const val TABLE_HEADER =
            "      Hz  k  req FD µs  rep FD µs  err µs  intvl µs  std µs   min µs    max µs      fps  band cyc"
    }
}

data class NudgeResult(
    val nudgeNs: Long,
    val found: Boolean,
    val nudgeFrameNumber: Long,
    val framesFromSubmit: Long,
    val reportedFrameDurationNs: Long?,
    val baselineIntervalNs: Double,
    val measuredShiftNs: Double,
    val peakOffset: Long?,
    val peakShiftNs: Double,
    val intervalsAround: List<Pair<Long, Double>>,
) {
    fun report(): String = buildString {
        appendLine("== Phase nudge: +${fmtUs(nudgeNs.toDouble())} µs ==")
        if (!found) {
            appendLine("The tagged nudge frame never came back in the results.")
            return@buildString
        }
        appendLine("Nudge frame number:   $nudgeFrameNumber")
        appendLine("Frames after submit:  $framesFromSubmit  (pipeline latency)")
        appendLine("Reported frame dur:   ${reportedFrameDurationNs?.let { fmtUs(it.toDouble()) } ?: "n/a"} µs")
        appendLine("Baseline interval:    ${fmtUs(baselineIntervalNs)} µs")
        appendLine("Shift at nudge frame: ${fmtSignedUs(measuredShiftNs)} µs (requested +${fmtUs(nudgeNs.toDouble())})")
        appendLine("Largest shift at offset ${peakOffset ?: "n/a"}: ${fmtSignedUs(peakShiftNs)} µs")
        appendLine("Interval deviation by frame offset (0 = nudge frame -> next):")
        intervalsAround.forEach { (off, dev) ->
            appendLine("  %+d: %s µs".format(off, fmtSignedUs(dev)))
        }
        val ok = abs(measuredShiftNs - nudgeNs) < max(50_000.0, nudgeNs * 0.1)
        appendLine(if (ok) "Result: nudge landed on the reported frame." else
            "Result: nudge did NOT land cleanly on the reported frame; check the offsets above.")
    }
}

internal fun fmtUs(ns: Double): String = if (ns.isNaN()) "n/a" else "%.1f".format(ns / 1000.0)
internal fun fmtSignedUs(ns: Double): String = if (ns.isNaN()) "n/a" else "%+.1f".format(ns / 1000.0)
internal fun fmtSeconds(s: Double): String = when {
    s.isNaN() -> "n/a"
    s.isInfinite() -> "locked"
    s >= 3600 -> "%.1f h".format(s / 3600)
    else -> "%.1f s".format(s)
}

private fun List<Double>.averageOrNaN(): Double = if (isEmpty()) Double.NaN else average()
private fun List<Double>.stdDevOrNaN(): Double {
    if (size < 2) return Double.NaN
    val m = average()
    return sqrt(sumOf { (it - m) * (it - m) } / size)
}
private fun List<Double>.medianOrNaN(): Double {
    if (isEmpty()) return Double.NaN
    val s = sorted()
    return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
}
