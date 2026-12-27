package com.music.bitchord.playback.engine

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarEqTest {

    @Test
    fun `device categories map to the documented target families`() {
        assertEquals(AutoEqCategory.CAR, AutoEqTargets.categoryFor(DeviceCategory.CAR_BLUETOOTH))
        assertEquals(AutoEqCategory.CAR, AutoEqTargets.categoryFor(DeviceCategory.CAR_PROJECTION))
        assertEquals(AutoEqCategory.SPEAKER, AutoEqTargets.categoryFor(DeviceCategory.BUILTIN_SPEAKER))
        assertEquals(AutoEqCategory.HEADPHONES, AutoEqTargets.categoryFor(DeviceCategory.BLUETOOTH))
        assertEquals(AutoEqCategory.HEADPHONES, AutoEqTargets.categoryFor(DeviceCategory.WIRED))
        assertEquals(AutoEqCategory.HEADPHONES, AutoEqTargets.categoryFor(DeviceCategory.USB))
        assertEquals(AutoEqCategory.HEADPHONES, AutoEqTargets.categoryFor(DeviceCategory.OTHER))
    }

    @Test
    fun `car house curve is conservative with gentler low bass and a slight presence lift`() {
        val car = AutoEqTargets.categoryCurve(AutoEqCategory.CAR)
        assertEquals(AutoEqTuning.BANDS, car.size)
        // Low-bass (31.5, 63, 125 Hz) and low-mid offsets are gentle cuts for cabin gain.
        assertTrue(car[0] < 0f && car[1] < 0f && car[2] < 0f)
        assertTrue(car.all { abs(it) <= 1f })
        // Presence lift around 2-8 kHz, small and positive.
        assertTrue(car[6] > 0f && car[7] > 0f && car[8] > 0f)
        assertTrue(car[6] <= 1f && car[7] <= 1f && car[8] <= 1f)
        // Headphones stay neutral; speaker stays near neutral too.
        assertTrue(AutoEqTargets.categoryCurve(AutoEqCategory.HEADPHONES).all { it == 0f })
        assertTrue(AutoEqTargets.categoryCurve(AutoEqCategory.SPEAKER).all { abs(it) <= 1f })
        // A returned curve is a copy.
        car[0] = 99f
        assertEquals(-0.4f, AutoEqTargets.categoryCurve(AutoEqCategory.CAR)[0], 1e-6f)
    }

    @Test
    fun `category target lookup adds the house curve to the existing target and style curve`() {
        val style = AutoEqStyle.ROCK_METAL
        val headBase = AutoEqTargets.targetDb(AutoEqTarget.NEUTRAL, style, 0.4f)
        val car = AutoEqTargets.targetDb(AutoEqCategory.CAR, AutoEqTarget.NEUTRAL, style, 0.4f)
        val house = AutoEqTargets.categoryCurve(AutoEqCategory.CAR)
        for (i in 0 until AutoEqTuning.BANDS) {
            assertEquals(headBase[i] + house[i], car[i], 1e-5f)
        }
        // The old three-argument overload is unchanged (headphones, no house curve).
        val legacy = AutoEqTargets.targetDb(AutoEqTarget.NEUTRAL, style, 0.4f)
        assertTrue(headBase.contentEquals(legacy))
        // Same at confidence 0 for robustness.
        assertTrue(AutoEqTargets.targetDb(AutoEqCategory.CAR, AutoEqTarget.NEUTRAL, style, 0f).isNotEmpty())
    }

    @Test
    fun `car default range is 2 dB and the user can still raise it to the existing maximum`() {
        assertEquals(2f, AutoEqTuning.CAR_DEFAULT_RANGE_DB, 0f)
        assertEquals(50f, AutoEqTuning.CAR_DEFAULT_INTENSITY_PERCENT, 0f)
        val policy = AutoEqPolicy(
            strengthPercent = AutoEqTuning.CAR_DEFAULT_INTENSITY_PERCENT,
            targetCurveDb = AutoEqTargets.targetDb(AutoEqCategory.CAR, AutoEqTarget.NEUTRAL, AutoEqStyle.NEUTRAL, 0f),
            maxAdjustmentDb = AutoEqTuning.CAR_DEFAULT_RANGE_DB,
        )
        assertEquals(2f, policy.rangeDb(), 0f)
        val bass = FloatArray(AutoEqTuning.BANDS).also { it[0] = 8f }
        repeat(4) { policy.update(bass) }
        assertTrue(policy.currentOffsets().all { abs(it) <= 2f + 1e-4f })

        // The user raises the cap: it is no longer held at 2 dB, and the maximum is unchanged.
        policy.setRangeDb(AutoEqTuning.MAX_RANGE_DB)
        assertEquals(AutoEqTuning.MAX_RANGE_DB, policy.rangeDb(), 0f)
        repeat(4) { policy.update(bass) }
        assertTrue(policy.currentOffsets()[0] < -2f)
        assertTrue(policy.currentOffsets().all { abs(it) <= AutoEqTuning.MAX_RANGE_DB + 1e-4f })
    }

    @Test
    fun `car effect defaults are conservative and loudness normalisation is not part of the profile`() {
        val defaults = DeviceEffectProfiles.carDefaults()
        assertFalse(defaults.spatialAudio)
        assertFalse(defaults.crossfeedEnabled)
        assertEquals(com.music.bitchord.playback.dsp.CrossfeedPreset.OFF, defaults.crossfeedPreset)
        assertFalse(defaults.convolverEnabled)
        assertTrue(defaults.autoEqEnabled)
        assertEquals(50f, defaults.autoStrengthPercent, 0f)
        assertEquals(2f, defaults.autoRangeDb, 0f)
    }

    @Test
    fun `effect profile round trips and rejects malformed text without throwing`() {
        val profile = DeviceEffectProfile(
            spatialAudio = true,
            crossfeedEnabled = true,
            crossfeedPreset = com.music.bitchord.playback.dsp.CrossfeedPreset.CHU_MOY,
            convolverEnabled = true,
            autoEqEnabled = false,
            autoStrengthPercent = 73f,
            autoRangeDb = 4.5f,
        )
        val text = DeviceEffectProfiles.serialize(profile)
        assertEquals(profile, DeviceEffectProfiles.parse(text))
        // Values outside the legal ranges are clamped, not accepted.
        val clamped = DeviceEffectProfiles.parse("1;0;0;OFF;0;1;250;99")!!
        assertEquals(100f, clamped.autoStrengthPercent, 0f)
        assertEquals(AutoEqTuning.MAX_RANGE_DB, clamped.autoRangeDb, 0f)
        // Malformed or unknown data gives null so the caller can fall back safely.
        assertNull(DeviceEffectProfiles.parse(null))
        assertNull(DeviceEffectProfiles.parse(""))
        assertNull(DeviceEffectProfiles.parse("garbage"))
        assertNull(DeviceEffectProfiles.parse("1;0;0;NOT_A_PRESET;0;1;50;2"))
        assertNull(DeviceEffectProfiles.parse("1;0;0;OFF;0;1;NaN;2"))
        assertNull(DeviceEffectProfiles.parse("2;0;0;OFF;0;1;50;2"))
    }

    @Test
    fun `car and headphone profiles are isolated even when feature vectors and targets differ`() {
        val registry = DeviceTasteRegistry()
        val carKey = "car_bt_honda-civic_12ab34"
        val headphoneKey = "bt_wh-1000xm5_a3f9c2"
        val car = registry.modelFor(carKey)
        val headphone = registry.modelFor(headphoneKey)
        val carVec = FloatArray(10) { i -> ((i % 3) - 1) * 2f }
        val carTarget = FloatArray(10) { i -> if (i == 0) 1.5f else 0f }
        val hpVec = FloatArray(10) { i -> (2 - (i % 3)) * 2f }
        val hpTarget = FloatArray(10) { i -> if (i == 1) -2f else 0f }

        repeat(10) { car.onManualEqChange(carVec, carTarget) }
        assertTrue(car.predictOffsets(carVec).active)
        assertEquals(0, headphone.adjustmentCount)
        assertFalse(headphone.predictOffsets(carVec).active)

        repeat(6) { headphone.onManualEqChange(hpVec, hpTarget) }
        val carAfter = car.weightsCopy()
        repeat(6) { headphone.onManualEqChange(hpVec, hpTarget) }
        assertTrue(carAfter.contentEquals(car.weightsCopy()))
        assertEquals(10, car.adjustmentCount)
        assertEquals(12, headphone.adjustmentCount)

        // The same model class with the unchanged schema round trips the car key.
        val state = car.exportState()
        assertEquals(DeviceTasteState.SCHEMA_VERSION, state.schemaVersion)
        val json = kotlinx.serialization.json.Json.encodeToString(DeviceTasteState.serializer(), state)
        val decoded = kotlinx.serialization.json.Json.decodeFromString(DeviceTasteState.serializer(), json)
        assertEquals(carKey, decoded.deviceKey)
        val restored = DeviceTasteModel(carKey)
        assertTrue(restored.restore(decoded))
        assertTrue(car.weightsCopy().contentEquals(restored.weightsCopy()))
        assertEquals(car.adjustmentCount, restored.adjustmentCount)
    }
}
