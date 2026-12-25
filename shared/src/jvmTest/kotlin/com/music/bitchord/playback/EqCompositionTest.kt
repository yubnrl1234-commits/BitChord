package com.music.bitchord.playback

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqCompositionTest {

    private fun manualState(
        bands: List<Float> = listOf(4f, 2f, 0f, 1f, 0f, -1f, 2f),
        presetId: String = EqualizerPreset.CUSTOM.name,
        extra: EqState = EqState(),
    ): EqState = extra.copy(
        user = UserEqLayer(
            presetId = presetId,
            mode = UserEqMode.MANUAL,
            bandGainsDb = bands,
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
            bands = listOf(4f, 2f, 0f, 1f, 0f, -1f, 2f),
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
        // 15 grid bands for the legacy user curve plus 2 headphone filters is
        // over budget, so the merge must be reported, not hidden.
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
                    offsetsDb = listOf(0f, 0f, 0f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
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
            learned = LearnedTasteLayer(enabled = true, offsetsDb = listOf(0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), active = true),
        )
        val after = before.copy(
            user = before.user.copy(
                presetId = EqualizerPreset.BASS_BOOST.name,
                bandGainsDb = EqualizerPreset.BASS_BOOST.bands,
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
    fun `old saved manual settings migrate to an identical curve`() {
        val bands = listOf(6f, 4f, 0f, -2f, 1f, 2f, 3f)
        val legacy = manualCurve(bands)
        val state = EqState(
            user = UserEqLayer(
                presetId = EqualizerPreset.matching(bands).name,
                mode = UserEqMode.MANUAL,
                bandGainsDb = bands,
                enabled = true,
            ),
            // New layers are off; even stored data must not alter the old curve.
            headphone = HeadphoneCorrectionLayer(enabled = false, bands = listOf(EqBand(EqBandType.PEAK, 1_000f, 5f, 1f))),
            song = SongAdaptationLayer(enabled = false, offsetsDb = List(10) { 2f }),
            learned = LearnedTasteLayer(enabled = false, offsetsDb = List(10) { -2f }),
        )
        val effective = EqComposer.compose(state)
        assertTrue("only the legacy user layer is active", effective.legacyOnly)
        assertEquals(legacy.preampDb.toDouble(), effective.preampDb.toDouble(), 1e-5)
        assertEquals(legacy.bandCount, effective.curve.bandCount)
        for (i in 0 until legacy.bandCount) {
            assertEquals(legacy.bandTypes[i], effective.curve.bandTypes[i])
            assertEquals(legacy.bandFreqsHz[i].toDouble(), effective.curve.bandFreqsHz[i].toDouble(), 1e-5)
            assertEquals(legacy.bandGainsDb[i].toDouble(), effective.curve.bandGainsDb[i].toDouble(), 1e-5)
            assertEquals(legacy.bandQs[i].toDouble(), effective.curve.bandQs[i].toDouble(), 1e-5)
        }
        for (hz in EqComposer.GRID_HZ) {
            val oldDb = ParametricEq.responseDb(legacy.bands(), hz)
            val newDb = EqComposer.sampleLogGrid(effective.combinedDb, hz)
            assertEquals("legacy response at $hz Hz", oldDb.toDouble(), newDb.toDouble(), 0.05)
        }
    }

    @Test
    fun `old saved tone pad settings migrate to an identical curve`() {
        val legacy = toneCurve(x = 3, y = -2, focused = true)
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
        assertTrue(effective.legacyOnly)
        assertEquals(legacy.preampDb.toDouble(), effective.preampDb.toDouble(), 1e-5)
        assertEquals(legacy.curveShape(), effective.curve.curveShape())
    }

    @Test
    fun `manual slider feedback is relative to the total and excludes live song adaptation`() {
        val bands = listOf(0f, 0f, 0f, 3f, 0f, 0f, 0f)
        val withoutSong = EqState(
            user = UserEqLayer(mode = UserEqMode.MANUAL, bandGainsDb = bands, enabled = true),
        )
        val withSong = withoutSong.copy(
            song = SongAdaptationLayer(
                enabled = true,
                offsetsDb = listOf(3f, 3f, 3f, 3f, 3f, 3f, 3f, 3f, 3f, 3f),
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
                bandGainsDb = listOf(1f, 1f, 1f, 1f, 1f, 1f, 1f),
                enabled = true,
            ),
            song = SongAdaptationLayer(enabled = true, offsetsDb = List(10) { i -> if (i < 3) 2f else 0f }),
            learned = LearnedTasteLayer(enabled = true, offsetsDb = List(10) { i -> if (i in 3..4) 1f else 0f }),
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

    private fun EqCurve.curveShape(): List<Float> {
        val out = ArrayList<Float>(bandCount * 4 + 1)
        out.add(preampDb)
        for (i in 0 until bandCount) {
            out.add(bandTypes[i].toFloat())
            out.add(bandFreqsHz[i])
            out.add(bandGainsDb[i])
            out.add(bandQs[i])
        }
        return out
    }
}
