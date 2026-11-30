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

    /** Soft (ramped) band edge like the real one: 40 rows from dark to lit. */
    private fun softProfile(edge: Double, rows: Int = 360): FloatArray =
        FloatArray(rows) { i ->
            when {
                i < 20 || i >= 340 -> 5f
                else -> (50f + 170f * ((i - (edge - 20)) / 40.0).coerceIn(0.0, 1.0).toFloat())
            }
        }

    @Test fun softEdgeInsideRegionIgnoresBorder() {
        val e = BandTracker.findEdges(softProfile(150.0), region = 30..330, span = 6, smoothRadius = 3)
        assertEquals(150.0, e.rising, 2.0)
        // The screen's bottom border (lit -> bezel at row 340) is outside the region.
        assertTrue(e.falling.isNaN())
    }

    @Test fun screenRegionFromSweep() {
        val max = FloatArray(360) { i -> if (i in 40..320) 220f else 6f }
        val r = BandTracker.screenRegion(max)!!
        assertTrue(r.first in 41..55 && r.last in 305..319)
    }

    @Test fun ditherFractionZeroesDrift() {
        // -4 px/s with A, +6 px/s with B -> 40% B.
        assertEquals(0.4, BandTracker.ditherFraction(-4.0, 6.0), 1e-9)
        val p = BandTracker.spread(8, 20)
        assertEquals(8, p.count { it })
    }

    @Test fun parkShiftTakesShortestWay() {
        // g = 0.035 px/µs, period 16639 µs -> 582 px per period.
        val g = 0.035
        val up = BandTracker.parkShiftUs(300.0, 100.0, g, 16_639.0)
        assertEquals(-200.0 / g, up, 1e-6)
        // A 500 px move is shorter the other way round (-82 px).
        val wrap = BandTracker.parkShiftUs(100.0, 600.0, g, 16_639.0)
        assertEquals((500.0 - 0.035 * 16_639.0) / g, wrap, 1e-6)
    }

    @Test fun findsThinSliver() {
        val p = FloatArray(360) { i -> if (i < 20 || i >= 340) 5f else if (i in 200..205) 90f else 210f }
        assertEquals(202.5, BandTracker.findDip(p, 30..330), 1.5)
    }

    @Test fun noSliverWhenScreenIsClean() {
        val p = FloatArray(360) { i -> if (i < 20 || i >= 340) 5f else 205f + (i % 7) }
        assertTrue(BandTracker.findDip(p, 30..330).isNaN())
    }

    @Test fun wideDarkAreaIsNotASliver() {
        val p = FloatArray(360) { i -> if (i in 60..200) 60f else 210f }
        assertTrue(BandTracker.findDip(p, 30..330).isNaN())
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
