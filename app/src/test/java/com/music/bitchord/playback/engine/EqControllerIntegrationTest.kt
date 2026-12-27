package com.music.bitchord.playback.engine

import com.music.bitchord.playback.EqCurve
import com.music.bitchord.playback.EqualizerPreset
import com.music.bitchord.playback.UserEqLayer
import com.music.bitchord.playback.UserEqMode
import com.music.bitchord.playback.autoeq.AutoEqIndexEntry
import com.music.bitchord.playback.autoeq.AutoEqParser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EqControllerIntegrationTest {

    private class FakePrefs : EnginePreferenceStore {
        val manual = HashMap<String, String>()
        var autoEnabled = true
        var strength = 50f
        var learnedEnabled = true
        var songEnabled = true
        override fun manualProfileFor(deviceKey: String): String? = manual[deviceKey]
        override fun setManualProfile(deviceKey: String, profileId: String?) {
            if (profileId == null) manual.remove(deviceKey) else manual[deviceKey] = profileId
        }
        override fun autoEqEnabled(): Boolean = autoEnabled
        override fun setAutoEqEnabled(enabled: Boolean) { autoEnabled = enabled }
        override fun autoStrength(): Float = strength
        override fun setAutoStrength(percent: Float) { strength = percent }
        override fun learnedTasteEnabled(): Boolean = learnedEnabled
        override fun setLearnedTasteEnabled(enabled: Boolean) { learnedEnabled = enabled }
        override fun songAdaptationEnabled(): Boolean = songEnabled
        override fun setSongAdaptationEnabled(enabled: Boolean) { songEnabled = enabled }
    }

    private class Harness(
        val controller: AudioEngineController,
        val prefs: FakePrefs,
    ) {
        var appliedEnabled: Boolean? = null
        var appliedCurve: EqCurve? = null
        var appliedBalance: Float = 0f
    }

    private fun catalog(): AutoEqCatalog {
        val xm5 = """
            Preamp: -5.0 dB
            Filter 1: ON LSC Fc 105 Hz Gain 5.0 dB Q 0.7
            Filter 2: ON PK Fc 3000 Hz Gain -2.0 dB Q 1.4
        """.trimIndent()
        val entries = listOf(AutoEqIndexEntry("xm5", "Sony WH-1000XM5", "oratory1990"))
        return AutoEqCatalog(
            entries = entries,
            profiles = mapOf("xm5" to AutoEqParser.parseProfile("xm5", "Sony WH-1000XM5", "oratory1990", xm5)),
        )
    }

    private fun build(
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        prefs: FakePrefs = FakePrefs(),
    ): Harness {
        val controller = AudioEngineController(
            scope = scope,
            prefs = prefs,
            initialCatalog = catalog(),
            runtimeProbe = { EngineRuntimeProbes() },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            glideSteps = 0,
            glideStepMs = 0L,
        )
        val harness = Harness(controller, prefs)
        controller.attachTuningApplier { enabled, curve, balance ->
            harness.appliedEnabled = enabled
            harness.appliedCurve = curve
            harness.appliedBalance = balance
        }
        return harness
    }

    private val xm5 = DeviceIdentity("WH-1000XM5", "bt_wh-1000xm5_a3f9c2", DeviceCategory.BLUETOOTH)

    @Test
    fun `preset and reset edit only the user layer and leave other layers untouched`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val h = build(backgroundScope, dispatcher)
        h.controller.start()
        h.controller.onActiveDeviceChanged(xm5)
        h.controller.setUserEqLayer(
            UserEqLayer(
                presetId = EqualizerPreset.FLAT.name,
                mode = UserEqMode.MANUAL,
                grid15BandsDb = EqualizerPreset.FLAT.bands,
                enabled = true,
            ),
            0f,
        )
        val before = h.controller.effectiveEq.value
        assertTrue(before.headphoneEnabled)

        h.controller.setUserEqLayer(
            UserEqLayer(
                presetId = EqualizerPreset.BASS_BOOST.name,
                mode = UserEqMode.MANUAL,
                grid15BandsDb = EqualizerPreset.BASS_BOOST.bands,
                enabled = true,
            ),
            0f,
        )
        val afterPreset = h.controller.effectiveEq.value
        assertEquals(before.state.headphone, afterPreset.state.headphone)
        assertEquals(before.state.song, afterPreset.state.song)
        assertEquals(before.state.learned, afterPreset.state.learned)
        assertEquals(before.headphoneDb, afterPreset.headphoneDb)
        assertEquals(before.songDb, afterPreset.songDb)
        assertEquals(before.learnedDb, afterPreset.learnedDb)
        assertTrue("user curve must change with the preset", before.userDb != afterPreset.userDb)
        // Both player processors receive the composed curve, not the raw preset.
        assertEquals(afterPreset.curve.bands(), h.appliedCurve!!.bands())
        assertEquals(afterPreset.preampDb, h.appliedCurve!!.preampDb, 1e-6f)
        assertTrue(afterPreset.presetNotice.contains("User EQ"))
        assertTrue(afterPreset.resetNotice.contains("kept", ignoreCase = true))

        h.controller.setUserEqLayer(
            UserEqLayer(
                presetId = EqualizerPreset.FLAT.name,
                mode = UserEqMode.MANUAL,
                grid15BandsDb = EqualizerPreset.FLAT.bands,
                enabled = true,
            ),
            0f,
        )
        val afterReset = h.controller.effectiveEq.value
        assertEquals(afterPreset.state.headphone, afterReset.state.headphone)
        assertEquals(afterPreset.state.song, afterReset.state.song)
        assertEquals(afterPreset.state.learned, afterReset.state.learned)
        assertEquals(afterPreset.headphoneDb, afterReset.headphoneDb)
        assertEquals(afterPreset.learnedDb, afterReset.learnedDb)
    }

    @Test
    fun `live song adaptation changes only its own layer and never writes user sliders`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val h = build(backgroundScope, dispatcher)
        h.controller.start()
        h.controller.onActiveDeviceChanged(xm5)
        val userLayer = UserEqLayer(
            presetId = EqualizerPreset.CUSTOM.name,
            mode = UserEqMode.MANUAL,
            grid15BandsDb = listOf(3f, 2f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            enabled = true,
        )
        h.controller.setUserEqLayer(userLayer, 0f)
        val userBefore = h.controller.effectiveEq.value.state.user

        val levels = FloatArray(10) { -30f }
        levels[0] = -18f
        repeat(3) { h.controller.processAnalysisWindow(levels) }

        val effective = h.controller.effectiveEq.value
        assertEquals(userBefore, effective.state.user)
        assertTrue("song layer must have live offsets", effective.state.song.offsetsDb.any { kotlin.math.abs(it) > 0.01f })
        assertTrue(effective.songEnabled)
        // The composed curve sent to the players changed without touching the user layer.
        assertEquals(effective.state.user, h.controller.effectiveEq.value.state.user)
        assertEquals(effective.curve.bands(), h.appliedCurve!!.bands())
    }

    @Test
    fun `learner target for a slider move excludes live adaptation that was active`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val levels = FloatArray(10) { -30f }
        levels[0] = -18f
        val bands = listOf(0f, 0f, 0f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)

        val withAdaptation = build(backgroundScope, dispatcher)
        withAdaptation.controller.start()
        withAdaptation.controller.onActiveDeviceChanged(xm5)
        repeat(3) { withAdaptation.controller.processAnalysisWindow(levels) }
        assertTrue(
            "live adaptation must be active before the slider moves",
            withAdaptation.controller.effectiveEq.value.state.song.offsetsDb.any { kotlin.math.abs(it) > 0.01f },
        )
        withAdaptation.controller.onManualEqChanged(bands)
        val targetWithAdaptation = withAdaptation.controller.lastManualLearnerTargetDb()!!

        val withoutAdaptation = build(backgroundScope, dispatcher)
        withoutAdaptation.controller.start()
        withoutAdaptation.controller.onActiveDeviceChanged(xm5)
        withoutAdaptation.controller.setSongAdaptationEnabled(false)
        repeat(3) { withoutAdaptation.controller.processAnalysisWindow(levels) }
        withoutAdaptation.controller.onManualEqChanged(bands)
        val targetWithoutAdaptation = withoutAdaptation.controller.lastManualLearnerTargetDb()!!

        assertArrayEquals(targetWithoutAdaptation, targetWithAdaptation, 0.01f)
    }

    @Test
    fun `layer toggles update effective curve and pre-amp immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val h = build(backgroundScope, dispatcher)
        h.controller.start()
        h.controller.onActiveDeviceChanged(xm5)
        h.controller.setUserEqLayer(
            UserEqLayer(
                presetId = EqualizerPreset.LOUDNESS.name,
                mode = UserEqMode.MANUAL,
                grid15BandsDb = EqualizerPreset.LOUDNESS.bands,
                enabled = true,
            ),
            0f,
        )
        val all = h.controller.effectiveEq.value
        assertTrue(all.headphoneEnabled)
        assertTrue(all.userEnabled)
        assertTrue(all.preampDb <= 0f)
        assertTrue(all.appliedDb.maxOrNull()!! <= 0.05f)

        h.controller.setAutoEqEnabled(false)
        val noHeadphone = h.controller.effectiveEq.value
        assertFalse(noHeadphone.headphoneEnabled)
        assertEquals(all.userDb, noHeadphone.userDb)
        assertEquals(all.state.user, noHeadphone.state.user)
        // Turning the other layers off leaves the user's 15-band curve and
        // its auto pre-amp untouched.
        assertTrue(noHeadphone.userEnabled)
        assertEquals(noHeadphone, h.controller.state.value.effectiveEq)

        h.controller.setLearnedTasteEnabled(false)
        val noTaste = h.controller.effectiveEq.value
        assertFalse(noTaste.learnedEnabled)
        assertFalse(h.controller.state.value.learnedTaste.active)
        assertEquals(noHeadphone.userDb, noTaste.userDb)
        assertTrue(noTaste.userEnabled)
    }
}
