package io.github.davidleemartins.crtprobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimingTest {
    private val expMin = 10_000L        // 10 µs
    private val expMax = 1_000_000_000L // 1 s

    private fun plan(hz: Double, minFd: Long = 0, k: Int? = null, periods: Int = 1) =
        Timing.plan(hz, minFd, expMin, expMax, k, periods)

    @Test fun ntsc6015UsesK2() {
        val p = plan(60.15, minFd = 33_250_000)
        assertEquals(2, p.k)
        assertEquals(33_250_208L, p.frameDurationNs)
        assertEquals(30.075, p.targetFps, 0.001)
        assertEquals(16_625_104L, p.exposureNs)
    }

    @Test fun exact60DoesNotBumpKFromFloatNoise() {
        val p = plan(60.0, minFd = 33_333_333)
        assertEquals(2, p.k)
    }

    @Test fun pal50UsesK2At25fps() {
        val p = plan(50.0, minFd = 33_333_333)
        assertEquals(2, p.k)
        assertEquals(40_000_000L, p.frameDurationNs)
        assertEquals(25.0, p.targetFps, 1e-9)
    }

    @Test fun vga70RaisesKWhenMinFrameDurationIs30fps() {
        val p = plan(70.086, minFd = 33_333_333)
        assertEquals(3, p.k)
        assertTrue(p.targetFps < 30.0)
        assertTrue(p.notes.any { it.contains("raised") })
    }

    @Test fun vga70KeepsK2WhenCameraAllowsFasterFrames() {
        val p = plan(70.086, minFd = 16_666_666)
        assertEquals(2, p.k)
    }

    @Test fun ntsc6015WithStrict30fpsMinGoesToK3() {
        val p = plan(60.15, minFd = 33_333_333)
        assertEquals(3, p.k)
    }

    @Test fun overrideBelowMinIsAllowedWithNote() {
        val p = plan(60.15, minFd = 33_333_333, k = 2)
        assertEquals(2, p.k)
        assertTrue(p.notes.isNotEmpty())
    }

    @Test fun exposureClampedToFrameDuration() {
        val p = plan(60.0, periods = 5)
        assertEquals(2, p.k)
        assertEquals(p.frameDurationNs, p.exposureNs)
    }

    @Test fun summarizeLockedRun() {
        val p = plan(60.15, minFd = 33_250_000)
        val frames = (0 until 300).map {
            FrameRecord(it.toLong(), 1_000_000_000L + it * p.frameDurationNs, p.exposureNs,
                p.frameDurationNs, 400, 10_000_000, null)
        }
        val s = Timing.summarize("t", p, frames)
        assertEquals(30.075, s.effectiveFps, 0.001)
        assertEquals(0.0, s.intervalStdNs, 1e-6)
        assertEquals(0L, s.droppedFrames)
        assertTrue(s.bandCycleSeconds > 1000)
    }

    @Test fun summarizeDetectsDrift() {
        val p = plan(60.15, minFd = 33_250_000)
        // Camera silently rounds to exactly 30 fps.
        val fd = 33_333_333L
        val frames = (0 until 300).map {
            FrameRecord(it.toLong(), it * fd, p.exposureNs, fd, 400, null, null)
        }
        val s = Timing.summarize("t", p, frames)
        // k / interval = 60.000 Hz vs entered 60.15 -> beat 0.15 Hz -> ~6.7 s cycle.
        assertEquals(6.67, s.bandCycleSeconds, 0.05)
    }

    @Test fun summarizeHandlesDroppedFrames() {
        val p = plan(60.0)
        val frames = (0 until 100).filter { it != 50 }.map {
            FrameRecord(it.toLong(), it * p.frameDurationNs, null, null, null, null, null)
        }
        val s = Timing.summarize("t", p, frames)
        assertEquals(1L, s.droppedFrames)
        assertEquals(p.targetFps, s.effectiveFps, 1e-6)
    }

    @Test fun ditherHitsTargetAverage() {
        // Camera can only make 33,311.4 or 33,322.0 µs; target 33,316.0 µs.
        val a = 33_311_400.0
        val b = 33_322_000.0
        val target = 33_316_000.0
        val d = Timing.ditherPattern(33_333_333, a, 33_344_000, b, target, length = 20)
        assertEquals(20, d.pattern.size)
        assertEquals(9, d.countB) // 4.6/10.6 * 20 = 8.68 -> 9
        assertEquals(d.countB, d.pattern.count { it == 33_344_000L })
        val mean = d.pattern.map { if (it == 33_344_000L) b else a }.average()
        assertEquals(d.expectedMeanNs, mean, 1e-6)
        // Residual is at most half a step divided by the pattern length.
        assertTrue(kotlin.math.abs(mean - target) <= (b - a) / 40 + 1e-6)
    }

    @Test fun ditherSpreadsFramesEvenly() {
        val d = Timing.ditherPattern(1, 0.0, 2, 10.0, 5.0, length = 10)
        assertEquals(5, d.countB)
        // Alternating, never two B frames in a row for a 50% mix.
        for (i in 1 until d.pattern.size) {
            assertTrue(!(d.pattern[i] == 2L && d.pattern[i - 1] == 2L))
        }
    }

    @Test fun ditherClampsOutsideRange() {
        val d = Timing.ditherPattern(1, 10.0, 2, 20.0, 5.0, length = 10)
        assertEquals(0, d.countB)
    }

    @Test fun scaledRequestCorrectsFastSensor() {
        // Requesting 40,000 µs gave 39,973.8 µs; aim for exactly 40,000 µs.
        val next = Timing.scaledRequest(40_000_000, 39_973_800.0, 40_000_000.0)
        assertEquals(40_026_217L, next)
    }

    @Test fun medianIgnoresDoubledFrame() {
        val frames = (0 until 50).map { n ->
            val t = n * 33_311_400L + (if (n >= 25) 33_311_400L else 0L)
            FrameRecord(n.toLong(), t, null, null, null, null, null)
        }
        assertEquals(33_311_400.0, Timing.medianInterval(frames), 1.0)
    }

    @Test fun nudgeAnalysisFindsShift() {
        val base = 33_333_333L
        val nudge = 500_000L
        var t = 0L
        val frames = (0 until 40).map { n ->
            val tag = if (n == 20) Timing.NUDGE_TAG else null
            val rec = FrameRecord(n.toLong(), t, null, if (tag != null) base + nudge else base, null, null, tag)
            t += if (tag != null) base + nudge else base
            rec
        }
        val r = Timing.analyzeNudge(frames, nudge, lastFrameAtSubmit = 17)
        assertTrue(r.found)
        assertEquals(3L, r.framesFromSubmit)
        assertEquals(nudge.toDouble(), r.measuredShiftNs, 1.0)
        assertEquals(0L, r.peakOffset)
    }
}
