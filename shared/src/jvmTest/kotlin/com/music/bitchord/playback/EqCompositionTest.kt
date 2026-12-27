package com.music.bitchord.playback

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqCompositionTest {

    private val migratedFixture: List<Float> = EqGrid15.migrateLegacyBands(listOf(6f, 4f, 0f, -2f, 1f, 2f, 3f))

    private fun manualState(
        bands: List<Float> = migratedFixture,
        presetId: String = EqualizerPreset.CUSTOM.name,
        extra: EqState = EqState(),
    ): EqState = extra.copy(
        user = UserEqLayer(
            presetId = presetId,
            mode = UserEqMode.MANUAL,
            grid15BandsDb = bands,
            enabled = true,
        ),
    )

    private fun withThreeLayers(): EqState {
        val headphone = HeadphoneCorrectionLayer(
            profileId = "xm5",
            profileName = "Test HP",
            enabled = true,
            bands = listOf(
                EqBand(EqBandType.LOW_SHELF, 105f, 4f, 0.7f),
                EqBand(EqBandType.PEAK, 1_000f, -2f, 1.4f),
            ),
        )
        val song = SongAdaptationLayer(
            enabled = true,
            strengthPercent = 50f,
            offsetsDb = List(15) { i -> if (i == 1) 2f else 0f },
            active = true,
        )
        return manualState(
            extra = EqState(headphone = headphone, song = song),
        )
    }

    @Test
    fun `layer composition sums layer responses on the shared grid within the cascade tolerance`() {
        val state = withThreeLayers()
        val effective = EqComposer.compose(state)
        // The cascade is the real sum of the composed bands, and the layer
        // sum agrees except for the small overlap between cascaded bells.
        for (i in effective.gridHz.indices) {
            val exact = ParametricEq.responseDb(effective.bands, effective.gridHz[i])
            assertEquals("cascade at ${effective.gridHz[i]} Hz", exact.toDouble(), effective.combinedDb[i].toDouble(), 0.01)
            // Live and learned layers add to the user grid gains instead of
            // adding filters; the cascade peak therefore stays within budget.
            assertTrue(effective.bandCount <= ParametricEq.MAX_EQ_BANDS)
            assertEquals(effective.bandCount, effective.curve.bandCount)
        }
        // 15 grid bands plus 2 headphone filters is over budget, so the merge
        // must be reported, not hidden.
        assertTrue(effective.approximation.happened)
        assertTrue(effective.bandCount <= ParametricEq.MAX_EQ_BANDS)
        assertTrue(effective.approximation.summary.isNotBlank())
    }

    @Test
    fun `pre-amp prevents any positive peak in the total response`() {
        val state = withThreeLayers().let { s ->
            s.copy(
                learned = LearnedTasteLayer(
                    enabled = true,
                    offsetsDb = List(15) { i -> if (i == 3) 2f else 0f },
                    active = true,
                ),
            )
        }
        val effective = EqComposer.compose(state)
        assertTrue("pre-amp must not boost: ${effective.preampDb}", effective.preampDb <= 0f)
        assertTrue("pre-amp must cover the total boost", effective.preampDb <= -3f)
        for (value in effective.appliedDb) {
            assertTrue("applied response $value dB must stay at or below 0 dB", value <= 0.05f)
        }
        val cascadePeak = ParametricEq.peakResponseDb(effective.bands) + effective.preampDb
        assertTrue("cascade peak $cascadePeak dB must stay at or below 0 dB", cascadePeak <= 0.001f)
    }

    @Test
    fun `toggling a layer changes only its contribution`() {
        val on = withThreeLayers()
        val off = on.copy(headphone = on.headphone.copy(enabled = false))
        val effectiveOn = EqComposer.compose(on)
        val effectiveOff = EqComposer.compose(off)

        assertEquals(effectiveOn.headphoneDb, effectiveOff.headphoneDb)
        assertEquals(effectiveOn.userDb, effectiveOff.userDb)
        assertEquals(effectiveOn.songDb, effectiveOff.songDb)
        assertEquals(effectiveOn.learnedDb, effectiveOff.learnedDb)
        assertTrue(effectiveOn.headphoneEnabled)
        assertFalse(effectiveOff.headphoneEnabled)
        assertFalse(effectiveOff.layers.first { it.layer == EqLayer.HEADPHONE }.enabled)

        // With the headphone layer off, only the user grid and song offsets remain.
        assertTrue(effectiveOff.bands.none { it.freqHz == 105f && it.type == EqBandType.LOW_SHELF })
        for (i in effectiveOff.gridHz.indices) {
            val exact = ParametricEq.responseDb(effectiveOff.bands, effectiveOff.gridHz[i])
            assertEquals("off grid point $i", exact.toDouble(), effectiveOff.combinedDb[i].toDouble(), 0.01)
        }

        // Toggling song adaptation removes its offset from the grid gains.
        val noSong = EqComposer.compose(on.copy(song = on.song.copy(enabled = false)))
        assertTrue(noSong.approximation.originalBandCount <= effectiveOn.approximation.originalBandCount)
        for (i in noSong.gridHz.indices) {
            val exact = ParametricEq.responseDb(noSong.bands, noSong.gridHz[i])
            assertEquals("no-song grid point $i", exact.toDouble(), noSong.combinedDb[i].toDouble(), 0.01)
        }
        val onSongPeak = effectiveOn.songDb.maxOrNull() ?: 0f
        assertTrue("song layer must carry the live offset", onSongPeak > 0.5f)
    }

    @Test
    fun `preset change leaves other layers untouched and carries the user layer notice`() {
        val before = withThreeLayers().copy(
            learned = LearnedTasteLayer(enabled = true, offsetsDb = List(15) { i -> if (i == 1) 1f else 0f }, active = true),
        )
        val after = before.copy(
            user = before.user.copy(
                presetId = EqualizerPreset.BASS_BOOST.name,
                grid15BandsDb = EqualizerPreset.BASS_BOOST.bands,
            ),
        )
        val effectiveBefore = EqComposer.compose(before)
        val effectiveAfter = EqComposer.compose(after)

        assertEquals(before.headphone, after.headphone)
        assertEquals(before.song, after.song)
        assertEquals(before.learned, after.learned)
        assertEquals(effectiveBefore.headphoneDb, effectiveAfter.headphoneDb)
        assertEquals(effectiveBefore.songDb, effectiveAfter.songDb)
        assertEquals(effectiveBefore.learnedDb, effectiveAfter.learnedDb)
        assertTrue(effectiveAfter.presetNotice.contains("User EQ"))
        assertTrue(effectiveAfter.presetNotice.contains("Headphone", ignoreCase = true))
        assertTrue(effectiveAfter.presetNotice.contains("learned taste", ignoreCase = true))
        assertTrue(effectiveAfter.resetNotice.contains("User EQ"))
        assertTrue(effectiveAfter.resetNotice.contains("kept", ignoreCase = true))
    }

    @Test
    fun `old saved manual settings migrate to the new fifteen band curve`() {
        val legacyBands = listOf(6f, 4f, 0f, -2f, 1f, 2f, 3f)
        val migrated = EqGrid15.migrateLegacyBands(legacyBands)
        val state = EqState(
            user = UserEqLayer(
                presetId = EqualizerPreset.matching(migrated).name,
                mode = UserEqMode.MANUAL,
                grid15BandsDb = migrated,
                enabled = true,
            ),
            // New layers are off; even stored data must not alter the old curve.
            headphone = HeadphoneCorrectionLayer(enabled = false, bands = listOf(EqBand(EqBandType.PEAK, 1_000f, 5f, 1f))),
            song = SongAdaptationLayer(enabled = false, offsetsDb = List(10) { 2f }),
            learned = LearnedTasteLayer(enabled = false, offsetsDb = List(10) { -2f }),
        )
        val effective = EqComposer.compose(state)
        val oldBands = LegacyEqReference.manualCurve(legacyBands)
        for (hz in LegacyEqReference.MANUAL_HZ) {
            val before = ParametricEq.responseDb(oldBands, hz)
            val after = EqComposer.sampleLogGrid(effective.combinedDb, hz)
            assertEquals("migrated response at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
        }
        // The composed curve is the 15-band grid curve itself; no legacy path remains.
        val expected = EqGrid15.curve(migrated)
        assertEquals(expected.preampDb.toDouble(), effective.preampDb.toDouble(), 1e-4)
        assertEquals(expected.bandCount, effective.curve.bandCount)
        for (i in 0 until expected.bandCount) {
            assertEquals(expected.bandFreqsHz[i].toDouble(), effective.curve.bandFreqsHz[i].toDouble(), 1e-5)
        }
    }

    @Test
    fun `old saved tone pad settings migrate to a fifteen band curve within 0_5 dB`() {
        val state = EqState(
            user = UserEqLayer(
                mode = UserEqMode.DYNAMIC,
                toneX = 3,
                toneY = -2,
                focused = true,
                enabled = true,
            ),
        )
        val effective = EqComposer.compose(state)
        assertEquals(15, effective.bandCount)
        assertTrue(effective.toneDb.any { abs(it) > 0.5f })
        val oldBands = LegacyEqReference.toneCurve(3, -2, focused = true)
        val centres = LegacyEqReference.MANUAL_HZ.toList() + listOf(250f, 1_000f, 4_000f)
        for (hz in centres) {
            val before = ParametricEq.responseDb(oldBands, hz)
            val after = EqComposer.sampleLogGrid(effective.combinedDb, hz)
            assertEquals("tone migration at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
        }
    }

    @Test
    fun `tone pad macro never overwrites user bands or presets`() {
        val presetBands = EqualizerPreset.ROCK.bands
        val base = EqState(
            user = UserEqLayer(
                presetId = EqualizerPreset.ROCK.name,
                mode = UserEqMode.MANUAL,
                grid15BandsDb = presetBands,
                enabled = true,
            ),
        )
        val manual = EqComposer.compose(base)
        // Tone puck moved while Manual is active: the user layer is unchanged.
        val moved = base.copy(user = base.user.copy(toneX = 5, toneY = -4, focused = true))
        val manualAfterMove = EqComposer.compose(moved)
        assertEquals(presetBands, manualAfterMove.state.user.grid15BandsDb)
        assertEquals(EqualizerPreset.ROCK, EqualizerPreset.matching(manualAfterMove.state.user.grid15BandsDb))
        assertEquals(manual.userDb, manualAfterMove.userDb)
        assertTrue("tone contribution is still computed separately", manualAfterMove.toneDb.any { abs(it) > 0.5f })
        // Switching to Dynamic uses the tone macro; the saved band gains survive.
        val dynamic = moved.copy(user = moved.user.copy(mode = UserEqMode.DYNAMIC))
        val dynamicEffective = EqComposer.compose(dynamic)
        assertEquals(presetBands, dynamicEffective.state.user.grid15BandsDb)
        assertTrue(dynamicEffective.userDb.any { abs(it) > 0.5f })
    }

    @Test
    fun `manual slider feedback is relative to the total and excludes live song adaptation`() {
        val bands = List(15) { i -> if (i == 8) 3f else 0f }
        val withoutSong = EqState(
            user = UserEqLayer(mode = UserEqMode.MANUAL, grid15BandsDb = bands, enabled = true),
        )
        val withSong = withoutSong.copy(
            song = SongAdaptationLayer(
                enabled = true,
                offsetsDb = List(15) { 3f },
                active = true,
            ),
        )
        val feedbackNoSong = EqComposer.manualUserFeedbackOctaveDb(withoutSong, bands)
        val feedbackWithSong = EqComposer.manualUserFeedbackOctaveDb(withSong, bands)
        val userLayer = EqComposer.compose(withSong).userDb
        val centers = ParametricEq.OCTAVE_CENTERS_HZ
        for (i in centers.indices) {
            // The live adaptation cancels out and is not learned twice.
            assertEquals(
                "octave ${centers[i]} Hz must not include song adaptation",
                feedbackNoSong[i].toDouble(),
                feedbackWithSong[i].toDouble(),
                0.01,
            )
            assertEquals(
                "feedback equals the user layer at ${centers[i]} Hz",
                EqComposer.sampleLogGrid(userLayer, centers[i]).toDouble(),
                feedbackWithSong[i].toDouble(),
                0.05,
            )
        }
        // Sanity: the extra +3 dB live adaptation was really present in the total.
        val total = EqComposer.compose(withSong).combinedDb
        val totalNoSong = EqComposer.compose(withoutSong).combinedDb
        var maxDifference = 0f
        for (i in total.indices) {
            maxDifference = maxOf(maxDifference, abs(total[i] - totalNoSong[i]))
        }
        assertTrue("song adaptation must be active in the total", maxDifference > 0.5f)
    }

    @Test
    fun `too many bands are approximated, reported, and never dropped silently`() {
        val octaves = ParametricEq.OCTAVE_CENTERS_HZ
        val headphoneBands = List(8) { i ->
            EqBand(EqBandType.PEAK, octaves[i], 1f, 1f)
        }
        val state = EqState(
            headphone = HeadphoneCorrectionLayer(enabled = true, bands = headphoneBands),
            user = UserEqLayer(
                mode = UserEqMode.MANUAL,
                grid15BandsDb = List(15) { 1f },
                enabled = true,
            ),
            song = SongAdaptationLayer(enabled = true, offsetsDb = List(15) { i -> if (i < 3) 2f else 0f }),
            learned = LearnedTasteLayer(enabled = true, offsetsDb = List(15) { i -> if (i in 3..4) 1f else 0f }),
        )
        val effective = EqComposer.compose(state)
        val info = effective.approximation
        assertTrue("approximation must be reported", info.happened)
        assertTrue("original count ${info.originalBandCount} must exceed the budget", info.originalBandCount > ParametricEq.MAX_EQ_BANDS)
        assertTrue("band count ${effective.bandCount} must fit the engine", effective.bandCount <= ParametricEq.MAX_BANDS)
        assertEquals(effective.bandCount, info.outputBandCount)
        assertEquals(effective.bandCount, effective.curve.bandCount)
        assertEquals(ParametricEq.MAX_BANDS, effective.maxBands)
        assertNotNull(info.summary)
        assertTrue(info.summary.isNotBlank())
        assertTrue(info.documentedErrorBoundDb > 0f)
        assertEquals(info.maxErrorDb <= info.documentedErrorBoundDb + 1e-4f, info.withinDocumentedBound)
        assertTrue("output must contain bands, not silently drop everything", effective.bandCount > 0)
    }

    @Test
    fun `legacy default settings compose to the idle flat curve`() {
        val state = EqState()
        val effective = EqComposer.compose(state)
        assertFalse(effective.enabled)
        assertEquals(0, effective.bandCount)
        assertEquals(EqCurve.FLAT.preampDb.toRawBits(), effective.curve.preampDb.toRawBits())
        assertEquals(0, effective.curve.bandCount)
        assertTrue(effective.combinedDb.all { it.toRawBits() == 0 })
    }
}
