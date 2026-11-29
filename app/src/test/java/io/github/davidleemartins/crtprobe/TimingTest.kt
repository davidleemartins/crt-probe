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
