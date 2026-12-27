package com.music.bitchord.data.settings

import com.music.bitchord.playback.EqGrid15
import com.music.bitchord.playback.ParametricEq
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqMigrationAndroidTest {

    @Test
    fun `real legacy seven slider CSV fixture migrates onto fifteen bands within 0_5 dB`() {
        val csv = "6,4,0,-2,1,2,3"
        val legacy = AppSettings.parseLegacyEqualizerBands(csv)
        assertEquals(listOf(6f, 4f, 0f, -2f, 1f, 2f, 3f), legacy)
        val migrated = AppSettings.migrateLegacyTo15(
            mode = EqualizerMode.MANUAL,
            legacyBands = legacy,
            toneX = 0,
            toneY = 0,
            focused = false,
        )
        assertEquals(15, migrated.size)
        val oldBands = EqGrid15.legacyManualBands(legacy)
        val newBands = EqGrid15.bands(migrated)
        for (hz in EqGrid15.LEGACY_CENTRES_HZ) {
            val before = ParametricEq.responseDb(oldBands, hz)
            val after = ParametricEq.responseDb(newBands, hz)
            assertEquals("migrated response at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
        }
    }

    @Test
    fun `legacy tone fixture migrates onto fifteen bands within 0_5 dB at old centres`() {
        for ((toneX, toneY, focused) in listOf(
            Triple(3, -2, true),
            Triple(-5, 5, false),
            Triple(0, 0, false),
        )) {
            val migrated = AppSettings.migrateLegacyTo15(
                mode = EqualizerMode.DYNAMIC,
                legacyBands = List(7) { 0f },
                toneX = toneX,
                toneY = toneY,
                focused = focused,
            )
            assertEquals(15, migrated.size)
            val oldBands = EqGrid15.legacyToneBands(toneX, toneY, focused)
            val newBands = EqGrid15.bands(migrated)
            val centres = EqGrid15.LEGACY_CENTRES_HZ.toList() + listOf(250f, 1_000f, 4_000f)
            for (hz in centres) {
                val before = ParametricEq.responseDb(oldBands, hz)
                val after = ParametricEq.responseDb(newBands, hz)
                assertEquals("tone $toneX/$toneY focused=$focused at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
            }
        }
    }

    @Test
    fun `user who never touched the legacy equalizer migrates to the flat grid`() {
        val migrated = AppSettings.loadOrMigrateEqualizer(
            stored15 = null,
            legacyCsv = null,
            legacyMode = EqualizerMode.DYNAMIC,
            toneX = 0,
            toneY = 0,
            focused = false,
        )
        assertEquals(List(EqGrid15.BANDS) { 0f }, migrated)
        assertTrue(migrated.all { it == 0f })
    }

    @Test
    fun `saved fifteen band settings win over legacy keys`() {
        val stored = List(EqGrid15.BANDS) { i -> (i - 7) * 0.5f }
        val loaded = AppSettings.loadOrMigrateEqualizer(
            stored15 = stored.joinToString(","),
            legacyCsv = "6,4,0,-2,1,2,3",
            legacyMode = EqualizerMode.MANUAL,
            toneX = 4,
            toneY = 0,
            focused = false,
        )
        assertEquals(stored, loaded)
    }

    @Test
    fun `malformed stored fifteen band csv falls back safely instead of throwing`() {
        val fallback = AppSettings.loadOrMigrateEqualizer(
            stored15 = "not,valid",
            legacyCsv = "6,4,0,-2,1,2,3",
            legacyMode = EqualizerMode.MANUAL,
            toneX = 0,
            toneY = 0,
            focused = false,
        )
        val expected = EqGrid15.migrateLegacyBands(listOf(6f, 4f, 0f, -2f, 1f, 2f, 3f))
        assertEquals(expected, fallback)

        val empty = AppSettings.loadOrMigrateEqualizer(
            stored15 = "",
            legacyCsv = "",
            legacyMode = EqualizerMode.MANUAL,
            toneX = 0,
            toneY = 0,
            focused = false,
        )
        assertEquals(List(EqGrid15.BANDS) { 0f }, empty)
    }

    @Test
    fun `malformed legacy csv fails safe at parse and migration`() {
        val legacy = AppSettings.parseLegacyEqualizerBands("bad,1,nan,2,Infinity,-Infinity,,5")
        assertEquals(EqGrid15.LEGACY_CENTRES_HZ.size, legacy.size)
        assertTrue(legacy.all { it.isFinite() })
        assertEquals(0f, legacy[0], 0f)
        assertEquals(1f, legacy[1], 0f)
        assertEquals(0f, legacy[2], 0f)
        assertEquals(2f, legacy[3], 0f)
        assertTrue(legacy.all { it >= -EqGrid15.RANGE_DB && it <= EqGrid15.RANGE_DB })
        val migrated = EqGrid15.migrateLegacyBands(legacy)
        assertEquals(15, migrated.size)
        assertTrue(migrated.all { it.isFinite() && it >= -EqGrid15.RANGE_DB && it <= EqGrid15.RANGE_DB })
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

    @Test
    fun `advanced parametric bands round trip and reject malformed input`() {
        val bands = listOf(
            com.music.bitchord.playback.EqBand(com.music.bitchord.playback.EqBandType.PEAK, 1_000f, 3f, 2f),
            com.music.bitchord.playback.EqBand(com.music.bitchord.playback.EqBandType.LOW_SHELF, 80f, -2f, 0.7f),
        )
        val csv = AppSettings.serializeAdvancedBands(bands)
        val parsed = AppSettings.parseAdvancedBands(csv)!!
        assertEquals(bands, parsed)
        assertNull(AppSettings.parseAdvancedBands(""))
        assertNull(AppSettings.parseAdvancedBands("PEAK,abc,1,2"))
        assertNull(AppSettings.parseAdvancedBands("NOPE,100,1,2"))
        assertNull(AppSettings.parseAdvancedBands("PEAK,100,1"))
    }
}
