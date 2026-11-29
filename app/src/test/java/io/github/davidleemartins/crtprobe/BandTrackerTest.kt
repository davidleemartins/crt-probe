package io.github.davidleemartins.crtprobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BandTrackerTest {

    /** 360-row profile: bezel (dark) outside 20..340, lit between [litTop, litBottom), dark elsewhere. */
    private fun profile(litTop: Double, litBottom: Double, rows: Int = 360): FloatArray =
        FloatArray(rows) { i ->
            val inScreen = i in 20 until 340
            val lit = i + 0.5 > litTop && i + 0.5 < litBottom
            when {
                !inScreen -> 5f
                lit -> 220f
                else -> 50f
            }
        }

    @Test fun findsBothEdges() {
        val e = BandTracker.findEdges(profile(100.0, 220.0))
        assertEquals(220.0, e.falling, 1.5)
        assertEquals(100.0, e.rising, 1.5)
    }

    @Test fun noContrastGivesNaN() {
        val flat = FloatArray(360) { 200f }
        val e = BandTracker.findEdges(flat)
        assertTrue(e.falling.isNaN() && e.rising.isNaN())
    }

    @Test fun searchWindowIgnoresStaticBorder() {
        // Lit region reaches the bottom border: the border edge at 340 is a falling
        // edge too, but tracking near the previous band edge (250) picks the band.
        val p = profile(120.0, 252.0)
        val e = BandTracker.findEdges(p, prevFalling = 250.0)
        assertEquals(252.0, e.falling, 1.5)
    }

    @Test fun slopeOfMovingBand() {
        // Band moves up at 20 px/s, sampled every 50 ms for 2 s.
        var prevF = Double.NaN
        var prevR = Double.NaN
        val samples = (0..40).map { k ->
            val t = k * 50L
            val shift = -20.0 * t / 1000.0
            val e = BandTracker.findEdges(profile(100.0 + shift, 220.0 + shift), prevF, prevR)
            prevF = e.falling; prevR = e.rising
            BandTracker.Sample(t, e)
        }
        val s = BandTracker.slope(samples)
        assertNotNull(s)
        assertEquals(-20.0, s!!.pxPerSec, 1.0)
        assertTrue(s.points >= 30)
    }

    @Test fun twoPointCalibration() {
        // True CRT period 16,646.6 µs. Drift (px/s) = 60 * G * (f - T) with G = 0.05 px/µs.
        val g = 0.05
        val t = 16_646_600.0
        fun drift(fNs: Long) = 60.0 * g * (fNs - t) / 1000.0
        val f0 = 16_638_900L
        val delta = 20_000L
        val s0 = drift(f0)
        val s1 = drift(f0 + delta)
        assertEquals(t, BandTracker.zeroDriftFrameDuration(f0, s0, delta, s1), 1.0)
        assertEquals(g, BandTracker.pxPerMicrosecond(s0, s1, delta, 60.0), 1e-9)
    }
}
