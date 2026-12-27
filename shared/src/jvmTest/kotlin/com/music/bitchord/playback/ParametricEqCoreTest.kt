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
    fun `curve supports peak low shelf and high shelf bands`() {
        val bands = listOf(
            EqBand(EqBandType.LOW_SHELF, 100f, 4f, 0.7f),
            EqBand(EqBandType.PEAK, 1_000f, -3f, 2f),
            EqBand(EqBandType.HIGH_SHELF, 8_000f, 2f, 0.7f),
        )
        val curve = EqCurve.ofBands(bands)
        assertEquals(3, curve.bandCount)
        assertEquals(EqBandType.LOW_SHELF.ordinal, curve.bandTypes[0])
        assertEquals(EqBandType.PEAK.ordinal, curve.bandTypes[1])
        assertEquals(EqBandType.HIGH_SHELF.ordinal, curve.bandTypes[2])
        assertEquals(100f, curve.bandFreqsHz[0], 0f)
        assertEquals(-3f, curve.bandGainsDb[1], 0f)
        assertEquals(2f, curve.bandQs[1], 0f)
        assertEquals(ParametricEq.autoPreampDb(bands), curve.preampDb, 1e-4f)
        assertFalse(curve.preampDb > 0f)
    }

    @Test
    fun `grid curve uses the standard layout and full auto pre-amp`() {
        val gains = List(15) { i -> if (i == 8) 6f else 0f }
        val curve = EqGrid15.curve(gains)
        assertEquals(15, curve.bandCount)
        for (i in 0 until 15) {
            assertEquals(EqBandType.PEAK.ordinal, curve.bandTypes[i])
            assertEquals(EqGrid15.CENTERS_HZ[i], curve.bandFreqsHz[i], 0f)
            assertEquals(EqGrid15.Q, curve.bandQs[i], 0f)
        }
        assertEquals(-6f, curve.preampDb, 0.05f)
        assertTrue(abs(ParametricEq.responseDb(curve.bands(), 1_000f) + curve.preampDb) < 0.05f)
    }

    @Test
    fun `tone macro is a fifteen band 15-grid curve of peaks`() {
        val curve = TonePad.curve(x = 3, y = -2, focused = true)
        assertEquals(15, curve.bandCount)
        for (i in 0 until curve.bandCount) {
            assertEquals(EqBandType.PEAK.ordinal, curve.bandTypes[i])
            assertEquals(EqGrid15.CENTERS_HZ[i], curve.bandFreqsHz[i], 0f)
        }
        assertFalse(curve.preampDb > 0f)
        assertTrue(curve.bandGainsDb.any { abs(it) > 0.5f })
    }
}
