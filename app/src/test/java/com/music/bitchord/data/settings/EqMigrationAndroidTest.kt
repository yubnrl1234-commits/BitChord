package com.music.bitchord.data.settings

import com.music.bitchord.playback.EqGrid15
import com.music.bitchord.playback.EqLayout
import com.music.bitchord.playback.ParametricEq
import com.music.bitchord.playback.manualCurve
import com.music.bitchord.playback.toneCurve
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqMigrationAndroidTest {

    @Test
    fun `real legacy seven slider CSV fixture migrates onto fifteen bands within 0_5 dB`() {
        val csv = "6,4,0,-2,1,2,3"
        val legacy = AppSettings.parseEqualizerBands(csv)
        assertEquals(listOf(6f, 4f, 0f, -2f, 1f, 2f, 3f), legacy)
        val migrated = AppSettings.migrateLegacyTo15(
            mode = EqualizerMode.MANUAL,
            legacyBands = legacy,
            toneX = 0,
            toneY = 0,
            focused = false,
        )
        assertEquals(15, migrated.size)
        val oldCurve = manualCurve(legacy)
        val newBands = EqGrid15.bands(migrated)
        for (hz in EqLayout.MANUAL_BANDS_HZ) {
            val before = ParametricEq.responseDb(oldCurve.bands(), hz)
            val after = ParametricEq.responseDb(newBands, hz)
            assertEquals("migrated response at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
        }
    }

    @Test
    fun `legacy tone fixture migrates onto fifteen bands within 0_5 dB at old centres`() {
        val migrated = AppSettings.migrateLegacyTo15(
            mode = EqualizerMode.DYNAMIC,
            legacyBands = List(7) { 0f },
            toneX = 3,
            toneY = -2,
            focused = true,
        )
        assertEquals(15, migrated.size)
        val oldCurve = toneCurve(3, -2, true)
        val newBands = EqGrid15.bands(migrated)
        val centres = EqLayout.MANUAL_BANDS_HZ.toList() + listOf(250f, 1_000f, 4_000f)
        for (hz in centres) {
            val before = ParametricEq.responseDb(oldCurve.bands(), hz)
            val after = ParametricEq.responseDb(newBands, hz)
            assertEquals("tone migration at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
        }
    }

    @Test
    fun `malformed fifteen band csv fails safe and is parsed only when all values are valid`() {
        assertNull("empty", AppSettings.parseEqualizer15Bands(null))
        assertNull("blank", AppSettings.parseEqualizer15Bands(""))
        assertNull("wrong length", AppSettings.parseEqualizer15Bands("1,2,3"))
        assertNull("too long", AppSettings.parseEqualizer15Bands(List(16) { "1" }.joinToString(",")))
        assertNull("non numeric", AppSettings.parseEqualizer15Bands(List(15) { if (it == 4) "oops" else "1" }.joinToString(",")))
        assertNull("NaN", AppSettings.parseEqualizer15Bands(List(15) { if (it == 4) "NaN" else "1" }.joinToString(",")))
        val parsed = AppSettings.parseEqualizer15Bands(
            List(15) { i -> if (i == 0) "20" else if (i == 1) "-20" else "1.5" }.joinToString(",")
        )
        assertTrue(parsed != null && parsed.size == 15)
        assertEquals(12f, parsed!![0], 0f)
        assertEquals(-12f, parsed[1], 0f)
        assertEquals(1.5f, parsed[2], 0f)
        assertTrue(abs(parsed[14] - 1.5f) < 1e-5f)
    }
}
