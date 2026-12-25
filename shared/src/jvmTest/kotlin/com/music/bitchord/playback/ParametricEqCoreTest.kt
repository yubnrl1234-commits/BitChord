package com.music.bitchord.playback

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParametricEqCoreTest {

    @Test
    fun `auto pre-amp is minus the summed response peak, including overlap`() {
        val bands = listOf(
            EqBand(EqBandType.PEAK, 1_000f, 6f, 1f),
            EqBand(EqBandType.PEAK, 1_000f, 4f, 1f),
        )
        val peak = ParametricEq.peakResponseDb(bands)
        // Two coincident bells sum to +10 dB, not +6.
        assertEquals(10.0, peak.toDouble(), 0.15)
        assertEquals(-peak, ParametricEq.autoPreampDb(bands), 1e-4f)
    }

    @Test
    fun `auto pre-amp never boosts`() {
        val cut = listOf(EqBand(EqBandType.PEAK, 500f, -8f, 1.4f))
        assertEquals(0f, ParametricEq.autoPreampDb(cut), 1e-6f)
    }

    @Test
    fun `parametric curve uses full auto pre-amp and caps at fifteen bands`() {
        val bands = (0 until 17).map { i ->
            EqBand(EqBandType.PEAK, 60f * (i + 1), 2f, 1f)
        }
        val curve = parametricCurve(bands)
        assertEquals(15, curve.bandCount)
        assertEquals(15, curve.bandTypes.size)
        assertEquals(15, ParametricEq.MAX_EQ_BANDS)
        val expected = ParametricEq.autoPreampDb(bands.take(15))
        assertEquals(expected, curve.preampDb, 1e-4f)
        assertTrue(curve.preampDb <= 0f)
    }

    @Test
    fun `legacy curves keep their exact slot shapes and half-makeup pre-amp`() {
        val bands = List(EqLayout.MANUAL_COUNT) { 0f }.toMutableList()
        bands[3] = EqLayout.MANUAL_RANGE_DB
        val curve = manualCurve(bands)
        // Slot 3 is a 1 kHz bell with Q = MANUAL_Q, exactly as before.
        assertEquals(EqBandType.PEAK.ordinal, curve.bandTypes[3])
        assertEquals(EqLayout.MANUAL_BANDS_HZ[3], curve.bandFreqsHz[3], 0f)
        assertEquals(EqLayout.MANUAL_Q, curve.bandQs[3], 0f)
        assertEquals(EqLayout.MANUAL_RANGE_DB, curve.bandGainsDb[3], 0f)
        // Existing users must keep the half-boost make-up they heard before.
        assertEquals(-EqLayout.MANUAL_RANGE_DB / 2f, curve.preampDb, 0.02f)
    }

    @Test
    fun `legacy tone curve maps shelves and bells at the original frequencies`() {
        val curve = toneCurve(x = 3, y = -2, focused = true)
        val low = EqBandType.entries[curve.bandTypes[EqLayout.TONE_LOW]]
        val mid = EqBandType.entries[curve.bandTypes[EqLayout.TONE_MID]]
        val high = EqBandType.entries[curve.bandTypes[EqLayout.TONE_HIGH]]
        assertEquals(EqBandType.LOW_SHELF, low)
        assertEquals(EqBandType.PEAK, mid)
        assertEquals(EqBandType.HIGH_SHELF, high)
        assertEquals(250f, curve.bandFreqsHz[EqLayout.TONE_LOW], 0f)
        assertEquals(1_000f, curve.bandFreqsHz[EqLayout.TONE_MID], 0f)
        assertEquals(4_000f, curve.bandFreqsHz[EqLayout.TONE_HIGH], 0f)
        assertEquals(0.9f, curve.bandQs[EqLayout.TONE_LOW], 0f)
        assertEquals(2.2f, curve.bandQs[EqLayout.TONE_MID], 0f)
        assertFalse(curve.preampDb > 0f)
        assertTrue(abs(curve.bandGainsDb[EqLayout.TONE_MID]) > 0f)
    }

}
