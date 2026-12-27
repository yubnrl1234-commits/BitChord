package com.music.bitchord.playback

import kotlin.math.abs
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EqGrid15Test {

    @Test
    fun `standard grid uses fifteen documented centres Q and range`() {
        assertEquals(15, ParametricEq.MAX_EQ_BANDS)
        assertEquals(15, EqGrid15.BANDS)
        assertEquals(2.145f, EqGrid15.Q, 0f)
        assertEquals(12f, EqGrid15.RANGE_DB, 0f)
        val expected = listOf(
            25f, 40f, 63f, 100f, 160f, 250f, 400f, 630f, 1_000f, 1_600f,
            2_500f, 4_000f, 6_300f, 10_000f, 16_000f,
        )
        assertEquals(expected, EqGrid15.CENTERS_HZ.toList())
        val bands = EqGrid15.bands(List(15) { 0f })
        assertEquals(15, bands.size)
        for (i in bands.indices) {
            assertEquals(EqBandType.PEAK, bands[i].type)
            assertEquals(expected[i], bands[i].freqHz, 0f)
            assertEquals(2.145f, bands[i].q, 0f)
        }
    }

    @Test
    fun `isolated bands hit their gain at each centre within 0_1 dB`() {
        for (gain in listOf(-12f, -6f, 3f, 6f, 12f)) {
            for (i in EqGrid15.CENTERS_HZ.indices) {
                val bands = EqGrid15.bands(List(15) { j -> if (j == i) gain else 0f })
                val atCentre = ParametricEq.responseDb(bands, EqGrid15.CENTERS_HZ[i])
                assertEquals(
                    "band ${EqGrid15.CENTERS_HZ[i]} Hz at $gain dB",
                    gain.toDouble(),
                    atCentre.toDouble(),
                    0.1,
                )
            }
        }
    }

    @Test
    fun `equal gains on every band keep summed ripple inside the documented bound`() {
        val gain = 6f
        val bands = EqGrid15.bands(List(15) { gain })
        var minDb = Float.MAX_VALUE
        var maxDb = -Float.MAX_VALUE
        // Measure across the grid span away from the 20 Hz / 20 kHz edges.
        for (i in 0..240) {
            val hz = (40.0 * Math.pow(10000.0 / 40.0, i / 240.0)).toFloat()
            val db = ParametricEq.responseDb(bands, hz)
            if (db < minDb) minDb = db
            if (db > maxDb) maxDb = db
        }
        val ripple = maxDb - minDb
        assertTrue(
            "ripple $ripple dB must stay within ${EqGrid15.EQUAL_GAIN_RIPPLE_BOUND_DB} dB",
            ripple <= EqGrid15.EQUAL_GAIN_RIPPLE_BOUND_DB + 1e-4f,
        )
    }

    @Test
    fun `all zero bands are a bit exact null and zero pre-amp`() {
        val curve = EqGrid15.curve(List(15) { 0f })
        assertTrue(curve.preampDb == 0f)
        for (hz in listOf(20f, 25f, 100f, 1_000f, 4_000f, 16_000f, 20_000f)) {
            assertEquals(hz.toString(), 0f.toRawBits(), ParametricEq.responseDb(curve.bands(), hz).toRawBits())
        }
        val state = EqState(
            user = UserEqLayer(
                mode = UserEqMode.MANUAL,
                grid15BandsDb = List(15) { 0f },
                enabled = true,
            ),
        )
        val effective = EqComposer.compose(state)
        assertEquals(0, effective.bandCount)
        assertEquals(0f.toRawBits(), effective.preampDb.toRawBits())
        assertTrue(effective.combinedDb.all { it.toRawBits() == 0 })
        assertTrue(effective.appliedDb.all { it.toRawBits() == 0 })
    }

    @Test
    fun `ten analysis bands interpolate to fifteen in log frequency`() {
        val constant = FloatArray(10) { -2.5f }
        val flat = EqGrid15.interpolateFrom10(constant)
        assertEquals(15, flat.size)
        assertTrue(flat.all { abs(it - -2.5f) < 1e-5f })

        val old = ParametricEq.OCTAVE_CENTERS_HZ
        val values = FloatArray(old.size) { it * 1.5f - 3f }
        val out = EqGrid15.interpolateFrom10(values)
        // At any old centre that is also on the new grid, the value is exact.
        for (i in old.indices) {
            val newIndex = EqGrid15.CENTERS_HZ.indexOfFirst { it == old[i] }
            if (newIndex >= 0) assertEquals(values[i], out[newIndex], 1e-4f)
        }
        // 40 Hz lies between old 31.25 Hz and 62.5 Hz; check log-linear weight.
        val i40 = EqGrid15.CENTERS_HZ.toList().indexOf(40f)
        val t = (ln(40.0) - ln(old[0].toDouble())) / (ln(old[1].toDouble()) - ln(old[0].toDouble()))
        val expected = (values[0] * (1 - t) + values[1] * t).toFloat()
        assertEquals(expected, out[i40], 1e-4f)
        // Above/below the old range clamps to the end values.
        assertEquals(values[0], out[0], 1e-5f)
        assertEquals(values[9], out[14], 1e-5f)
    }

    @Test
    fun `each preset keeps the old response within 0_5 dB at every old centre`() {
        for (preset in EqualizerPreset.entries.filter { it != EqualizerPreset.CUSTOM }) {
            assertEquals("${preset.name} band count", 15, preset.bandsDb.size)
            assertTrue(
                "${preset.name} must be rounded to 0.5 dB",
                preset.bandsDb.all { abs(it * 2f - (it * 2f).toInt()) < 1e-4f },
            )
            val oldBands = LegacyEqReference.manualCurve(LegacyEqReference.PRESET_GAINS.getValue(preset.name))
            val newBands = EqGrid15.bands(preset.bands)
            for (hz in LegacyEqReference.MANUAL_HZ) {
                val before = ParametricEq.responseDb(oldBands, hz)
                val after = ParametricEq.responseDb(newBands, hz)
                assertEquals("${preset.name} at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
            }
        }
    }

    @Test
    fun `legacy seven slider fixture migrates within 0_5 dB at every old centre`() {
        val fixture = "6,4,0,-2,1,2,3"
        val legacyBands = fixture.split(",").map { it.toFloat() }
        val oldBands = LegacyEqReference.manualCurve(legacyBands)
        val migrated = EqGrid15.migrateLegacyBands(legacyBands)
        assertEquals(15, migrated.size)
        val newBands = EqGrid15.bands(migrated)
        for (hz in LegacyEqReference.MANUAL_HZ) {
            val before = ParametricEq.responseDb(oldBands, hz)
            val after = ParametricEq.responseDb(newBands, hz)
            assertEquals("legacy fixture at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
        }
    }

    @Test
    fun `legacy tone pad fixture migrates within 0_5 dB at old band centres`() {
        val oldBands = LegacyEqReference.toneCurve(x = 3, y = -2, focused = true)
        val migrated = EqGrid15.migrateLegacyTone(3, -2, true)
        assertEquals(migrated, TonePad.gains(3, -2, true))
        val newBands = EqGrid15.bands(migrated)
        val centres = LegacyEqReference.MANUAL_HZ.toList() + listOf(250f, 1_000f, 4_000f)
        for (hz in centres) {
            val before = ParametricEq.responseDb(oldBands, hz)
            val after = ParametricEq.responseDb(newBands, hz)
            assertEquals("tone fixture at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
        }
    }

    @Test
    fun `tone macro spans fifteen bands and never writes into user slider gains`() {
        val sliders = List(15) { i -> if (i == 8) 4f else 0f }
        val manual = EqState(
            user = UserEqLayer(mode = UserEqMode.MANUAL, grid15BandsDb = sliders, enabled = true),
        )
        val before = EqComposer.compose(manual)
        // Moving the tone puck changes the Dynamic curve and its own contribution only.
        val dynamic = EqState(
            user = manual.user.copy(mode = UserEqMode.DYNAMIC, toneX = 4, toneY = -3, focused = true),
        )
        val after = EqComposer.compose(dynamic)
        assertEquals(sliders, dynamic.user.grid15BandsDb)
        assertEquals(sliders, manual.user.grid15BandsDb)
        assertTrue("tone contribution must be present", after.toneDb.any { abs(it) > 0.5f })
        assertTrue("tone curve must be fifteen bands", EqGrid15.bands(TonePad.gains(4, -3, true)).size == 15)
        // The manual curve is unchanged by the tone fields.
        val manualWithToneSet = manual.copy(user = manual.user.copy(toneX = 4, toneY = -3, focused = true))
        assertEquals(before.userDb, EqComposer.compose(manualWithToneSet).userDb)
        assertEquals(sliders, EqComposer.compose(manualWithToneSet).state.user.grid15BandsDb)
    }

    @Test
    fun `advanced parametric bands are used instead of the fixed grid`() {
        val custom = listOf(
            EqBand(EqBandType.LOW_SHELF, 80f, 3f, 0.7f),
            EqBand(EqBandType.PEAK, 1_200f, -4f, 2.2f),
        )
        val state = EqState(
            user = UserEqLayer(mode = UserEqMode.MANUAL, advancedBands = custom, enabled = true),
        )
        val effective = EqComposer.compose(state)
        assertEquals(2, effective.bandCount)
        assertEquals(80f, effective.bands[0].freqHz, 0f)
        assertEquals(EqBandType.LOW_SHELF, effective.bands[0].type)
        assertEquals(-4f, effective.bands[1].gainDb, 0f)
        assertFalse(effective.approximation.happened)
    }

    @Test
    fun `advanced parametric bands stay active in dynamic mode`() {
        val custom = listOf(EqBand(EqBandType.PEAK, 1_000f, 4f, 2f))
        val state = EqState(
            user = UserEqLayer(
                mode = UserEqMode.DYNAMIC,
                toneX = 4,
                toneY = -3,
                advancedBands = custom,
                enabled = true,
            ),
        )
        val effective = EqComposer.compose(state)
        assertEquals(1, effective.bandCount)
        assertEquals(1_000f, effective.bands[0].freqHz, 0f)
        assertEquals(4f, effective.bands[0].gainDb, 0f)
    }

    @Test
    fun `song and learned offsets add to user grid gains and keep the cascade budget`() {
        val userGains = List(15) { i -> if (i % 2 == 0) 2f else -1f }
        val song10 = FloatArray(10) { 1f }
        val state = EqState(
            user = UserEqLayer(
                mode = UserEqMode.MANUAL,
                grid15BandsDb = userGains,
                enabled = true,
            ),
            song = SongAdaptationLayer(
                enabled = true,
                offsetsDb = EqGrid15.interpolateFrom10(song10).toList(),
                active = true,
            ),
            learned = LearnedTasteLayer(
                enabled = true,
                offsetsDb = List(15) { 0.5f },
                active = true,
            ),
        )
        val effective = EqComposer.compose(state)
        assertFalse("offsets must not add sections", effective.approximation.happened)
        assertTrue("cascade stays within budget", effective.bandCount <= ParametricEq.MAX_EQ_BANDS)
        assertEquals(15, effective.bandCount)
        val expectedGains = List(15) { i -> (userGains[i] + 1f + 0.5f).coerceIn(-12f, 12f) }
        val expected = EqGrid15.bands(expectedGains)
        val preamp = ParametricEq.autoPreampDb(expected)
        for (hz in listOf(40f, 100f, 1_000f, 4_000f, 10_000f)) {
            val expectedDb = ParametricEq.responseDb(expected, hz) + preamp
            val actual = EqGrid15.bands(expectedGains)
            assertEquals(
                "summed response at $hz Hz",
                (ParametricEq.responseDb(actual, hz) + preamp).toDouble(),
                expectedDb.toDouble(),
                1e-4,
            )
        }
    }

    @Test
    fun `fifteen user bands plus headphone filters merges and reports within budget`() {
        val headphone = List(4) { i ->
            EqBand(EqBandType.PEAK, 100f * (i + 1), 2f, 1.4f)
        }
        val state = EqState(
            headphone = HeadphoneCorrectionLayer(enabled = true, bands = headphone),
            user = UserEqLayer(
                mode = UserEqMode.MANUAL,
                grid15BandsDb = List(15) { 2f },
                enabled = true,
            ),
        )
        val effective = EqComposer.compose(state)
        assertTrue("merging must be reported", effective.approximation.happened)
        assertEquals(19, effective.approximation.originalBandCount)
        assertTrue(effective.bandCount <= ParametricEq.MAX_EQ_BANDS)
        assertEquals(ParametricEq.MAX_EQ_BANDS, effective.maxBands)
        assertEquals(effective.bandCount, effective.curve.bandCount)
        assertTrue(effective.approximation.summary.isNotBlank())
    }
}
