package com.music.bitchord.playback.engine

import com.music.bitchord.playback.dsp.CrossfeedPreset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarOutputTest {

    private class FakePrefs : EnginePreferenceStore {
        val profiles = HashMap<String, String>()
        val manual = HashMap<String, String>()
        var autoEnabled = false
        var strength = 60f
        var range = 3f
        var learnedEnabled = true
        var throwOnProfile = false
        var globalProfile: String? = null
        var carActive = false

        override fun manualProfileFor(deviceKey: String): String? = manual[deviceKey]
        override fun setManualProfile(deviceKey: String, profileId: String?) {
            if (profileId == null) manual.remove(deviceKey) else manual[deviceKey] = profileId
        }
        override fun autoEqEnabled(): Boolean = autoEnabled
        override fun setAutoEqEnabled(enabled: Boolean) { autoEnabled = enabled }
        override fun autoStrength(): Float = strength
        override fun setAutoStrength(percent: Float) { strength = percent }
        override fun autoRangeDb(): Float = range
        override fun setAutoRangeDb(db: Float) { range = db }
        override fun learnedTasteEnabled(): Boolean = learnedEnabled
        override fun setLearnedTasteEnabled(enabled: Boolean) { learnedEnabled = enabled }
        override fun deviceEffectProfile(deviceKey: String): String? {
            if (throwOnProfile) throw SecurityException("blocked")
            return profiles[deviceKey]
        }
        override fun setDeviceEffectProfile(deviceKey: String, profile: String) {
            profiles[deviceKey] = profile
        }
        override fun globalEffectProfile(): String? = globalProfile
        override fun setGlobalEffectProfile(profile: String) { globalProfile = profile }
        override fun carEffectsActive(): Boolean = carActive
        override fun setCarEffectsActive(active: Boolean) { carActive = active }
    }

    private val carKey = "car_bt_honda-civic_1234ab"
    private val car = DeviceIdentity("Honda Civic", carKey, DeviceCategory.CAR_BLUETOOTH)
    private val xm5 = DeviceIdentity("WH-1000XM5", "bt_wh-1000xm5_a3f9c2", DeviceCategory.BLUETOOTH)

    @Test
    fun `bluetooth car class is detected and hashed like any other Bluetooth device`() {
        val d = DeviceDescriptor(
            category = DeviceCategory.BLUETOOTH,
            productName = "Honda Civic",
            address = "AA:BB:CC:DD:EE:FF",
            carAudio = true,
        )
        val identity = DeviceIdentityFactory.identity(d)
        assertEquals(DeviceCategory.CAR_BLUETOOTH, identity.category)
        val hash = DeviceIdentityFactory.addressHash("AA:BB:CC:DD:EE:FF")
        assertNotNull(hash)
        assertEquals("car_bt_honda-civic_$hash", identity.deviceKey)
        assertTrue(identity.deviceKey.startsWith("car_bt_"))
        assertFalse(identity.deviceKey.contains("AA:BB", ignoreCase = true))
        assertEquals(DeviceCategory.BLUETOOTH, DeviceIdentityFactory.identity(d.copy(carAudio = false)).category)
    }

    @Test
    fun `projection car is detected from CarConnection states and from automotive feature`() {
        fun detect(state: Int?, automotive: Boolean = false, uiModeCar: Boolean = false): CarDecision =
            CarDetection.decide(DeviceCategory.USB, CarSignals(connectionState = state, automotive = automotive, uiModeCar = uiModeCar))

        for (state in listOf(CarDetection.CONNECTION_PROJECTED, CarDetection.CONNECTION_NATIVE)) {
            val d = detect(state)
            assertEquals(DeviceCategory.CAR_PROJECTION, d.category)
            assertFalse(d.uncertain)
            assertTrue(d.reason.startsWith("car_connection"))
        }
        assertEquals(DeviceCategory.CAR_PROJECTION, detect(CarDetection.CONNECTION_NOT_CONNECTED, automotive = true).category)
        // No signal at all keeps the old category and explains why.
        val none = detect(CarDetection.CONNECTION_NOT_CONNECTED)
        assertEquals(DeviceCategory.USB, none.category)
        assertFalse(none.uncertain)
        assertTrue(none.reason.contains("not_connected"))
    }

    @Test
    fun `ui mode car alone is a weak signal that falls back to previous behaviour`() {
        val d = CarDetection.decide(
            DeviceCategory.BLUETOOTH,
            CarSignals(connectionState = CarDetection.CONNECTION_NOT_CONNECTED, uiModeCar = true),
        )
        assertEquals(DeviceCategory.BLUETOOTH, d.category)
        assertTrue(d.uncertain)
        assertTrue(d.reason.contains("ui_mode_car_only"))
        // Missing CarConnection is reported too.
        val missing = CarDetection.decide(DeviceCategory.USB, CarSignals(uiModeCar = true))
        assertEquals(DeviceCategory.USB, missing.category)
        assertTrue(missing.reason.contains("unavailable"))
    }

    @Test
    fun `projection car key uses a car name only when one exists and is otherwise generic`() {
        val generic = DeviceIdentity(
            "Android Auto",
            DeviceIdentityFactory.deviceKey(
                DeviceDescriptor(DeviceCategory.OTHER, productName = "Pixel USB", connectionState = CarDetection.CONNECTION_PROJECTED),
            ),
            DeviceCategory.CAR_PROJECTION,
        )
        assertEquals("car_projection_android_auto", generic.deviceKey)
        val named = DeviceIdentityFactory.deviceKey(
            DeviceDescriptor(
                DeviceCategory.OTHER,
                productName = "Pixel USB",
                connectionState = CarDetection.CONNECTION_PROJECTED,
                carName = "Honda Civic",
            ),
        )
        assertEquals("car_projection_honda-civic", named)
    }

    @Test
    fun `key is stable for the same car across address formatting and different cars differ`() {
        fun key(name: String, addr: String) = DeviceIdentityFactory.deviceKey(
            DeviceDescriptor(DeviceCategory.BLUETOOTH, productName = name, address = addr, carAudio = true),
        )
        val a = key("Honda Civic", "aa:bb:cc:dd:ee:ff")
        val b = key("  Honda   Civic ", "AA-BB-CC-DD-EE-FF")
        assertEquals(a, b)
        assertFalse(a == key("Toyota Corolla", "aa:bb:cc:dd:ee:ff"))
        assertFalse(a == key("Honda Civic", "11:22:33:44:55:66"))
        // Android 12+ anonymised address has no hash, so the key stays usable without permission.
        assertEquals("car_bt_honda-civic", key("Honda Civic", "02:00:00:00:00:00"))
    }

    @Test
    fun `SecurityException from product name and address falls back to a name-only key`() {
        val identity = DeviceIdentityFactory.fromFields(
            type = 0, // TYPE_UNKNOWN
            productName = { throw SecurityException("BLUETOOTH_CONNECT missing") },
            address = { throw SecurityException("BLUETOOTH_CONNECT missing") },
        )
        assertEquals("other_device", identity.deviceKey)
        assertEquals(DeviceCategory.OTHER, identity.category)

        val bt = DeviceIdentityFactory.fromFields(
            type = 8, // TYPE_BLUETOOTH_A2DP
            productName = { throw SecurityException("BLUETOOTH_CONNECT missing") },
            address = { throw SecurityException("BLUETOOTH_CONNECT missing") },
        )
        assertEquals("bt_device", bt.deviceKey)
        assertEquals(DeviceCategory.BLUETOOTH, bt.category)
        // Car class cannot be read without permission, so the device keeps old behaviour.
        val carAttempt = DeviceIdentityFactory.fromFields(
            type = 8,
            productName = { throw SecurityException("BLUETOOTH_CONNECT missing") },
            address = { throw SecurityException("BLUETOOTH_CONNECT missing") },
            carSignals = CarSignals(uiModeCar = true),
        )
        assertEquals(DeviceCategory.BLUETOOTH, carAttempt.category)
    }

    @Test
    fun `car gets flat baseline car targets and conservative defaults without overwriting global settings`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakePrefs()
        val global = DeviceEffectProfile(
            spatialAudio = true,
            crossfeedEnabled = true,
            crossfeedPreset = CrossfeedPreset.JAN_MEIER,
            convolverEnabled = true,
            autoEqEnabled = false,
            autoStrengthPercent = 60f,
            autoRangeDb = 3f,
        )
        val effectsHolder = arrayOf(global)
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = prefs,
            runtimeProbe = { EngineRuntimeProbes() },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            glideSteps = 1,
            glideStepMs = 1L,
            currentEffects = { effectsHolder[0] },
            applyEffects = { effectsHolder[0] = it },
        )
        controller.start()

        controller.onActiveDeviceChanged(car)
        runCurrent()
        val state = controller.state.value
        assertEquals(DeviceCategory.CAR_BLUETOOTH, state.activeDevice!!.category)
        assertTrue(state.autoEqMatch!!.noMeasuredProfile)
        assertFalse(state.autoEqMatch!!.applied)
        assertEquals(AutoEqCategory.CAR, state.autoEqActivity?.category)
        assertEquals(AutoEqCategory.CAR, state.autoCategory)

        assertEquals(DeviceEffectProfiles.carDefaults(), effectsHolder[0])
        assertFalse(effectsHolder[0].spatialAudio)
        assertFalse(effectsHolder[0].crossfeedEnabled)
        assertEquals(CrossfeedPreset.OFF, effectsHolder[0].crossfeedPreset)
        assertFalse(effectsHolder[0].convolverEnabled)
        assertTrue(prefs.autoEqEnabled())
        assertEquals(50f, prefs.autoStrength(), 0f)
        assertEquals(2f, prefs.autoRangeDb(), 0f)

        // No measured profile can be picked for a car.
        controller.pickAutoEqProfile("hd650")
        runCurrent()
        assertNull(prefs.manualProfileFor(carKey))
        assertTrue(controller.state.value.autoEqMatch!!.noMeasuredProfile)

        // Car defaults are stored in the car's own profile, not in the global settings.
        val saved = DeviceEffectProfiles.parse(prefs.deviceEffectProfile(carKey))
        assertEquals(DeviceEffectProfiles.carDefaults(), saved)
        assertEquals(1, prefs.profiles.size)
    }

    @Test
    fun `leaving a car restores global settings and returning restores the car's own edits`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakePrefs()
        val global = DeviceEffectProfile(
            spatialAudio = true,
            crossfeedEnabled = true,
            crossfeedPreset = CrossfeedPreset.JAN_MEIER,
            convolverEnabled = true,
            autoEqEnabled = false,
            autoStrengthPercent = 60f,
            autoRangeDb = 3f,
        )
        val effectsHolder = arrayOf(global)
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = prefs,
            runtimeProbe = { EngineRuntimeProbes() },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            glideSteps = 1,
            glideStepMs = 1L,
            currentEffects = { effectsHolder[0] },
            applyEffects = { effectsHolder[0] = it },
        )
        controller.start()

        controller.onActiveDeviceChanged(car)
        runCurrent()
        assertEquals(DeviceEffectProfiles.carDefaults(), effectsHolder[0])
        // User changes something inside the car and raises intensity.
        effectsHolder[0] = effectsHolder[0].copy(spatialAudio = true)
        controller.onEffectsChanged()
        controller.setAutoStrength(70f)
        runCurrent()
        val carProfile = DeviceEffectProfiles.parse(prefs.deviceEffectProfile(carKey))!!
        assertTrue(carProfile.spatialAudio)
        assertEquals(70f, carProfile.autoStrengthPercent, 0f)
        assertEquals(2f, carProfile.autoRangeDb, 0f)

        // Switch to headphones: the pre-car global settings come back.
        controller.onActiveDeviceChanged(xm5)
        runCurrent()
        assertEquals(global, effectsHolder[0])
        assertFalse(prefs.autoEqEnabled())
        assertEquals(60f, prefs.autoStrength(), 0f)
        assertEquals(3f, prefs.autoRangeDb(), 0f)
        assertFalse(controller.state.value.autoEqMatch!!.noMeasuredProfile)
        assertEquals(AutoEqCategory.HEADPHONES, controller.state.value.autoEqActivity?.category)

        // Back to the car: the car's edited profile comes back, not the defaults.
        controller.onActiveDeviceChanged(car)
        runCurrent()
        assertEquals(carProfile, effectsHolder[0])
        assertTrue(prefs.autoEqEnabled())
        assertEquals(70f, prefs.autoStrength(), 0f)
        assertEquals(2f, prefs.autoRangeDb(), 0f)
    }

    @Test
    fun `car settings do not become global defaults after a restart inside the car`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakePrefs()
        val global = DeviceEffectProfile(
            spatialAudio = true,
            crossfeedEnabled = true,
            crossfeedPreset = CrossfeedPreset.JAN_MEIER,
            convolverEnabled = true,
            autoEqEnabled = false,
            autoStrengthPercent = 60f,
            autoRangeDb = 3f,
        )
        val effectsHolder = arrayOf(global)
        fun newController() = AudioEngineController(
            scope = backgroundScope,
            prefs = prefs,
            runtimeProbe = { EngineRuntimeProbes() },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            glideSteps = 1,
            glideStepMs = 1L,
            currentEffects = { effectsHolder[0] },
            applyEffects = { effectsHolder[0] = it },
        )

        val first = newController()
        first.start()
        first.onActiveDeviceChanged(car)
        runCurrent()
        assertEquals(DeviceEffectProfiles.carDefaults(), effectsHolder[0])
        assertTrue(prefs.carActive)
        assertEquals(global, DeviceEffectProfiles.parse(prefs.globalProfile))
        // The app is closed while the car is still the active output.
        first.close()
        assertTrue(prefs.carActive)

        // Next launch: the persisted AppSettings still hold the car's values,
        // then a headphone with no profile of its own becomes active.
        effectsHolder[0] = DeviceEffectProfiles.carDefaults()
        val second = newController()
        second.start()
        second.onActiveDeviceChanged(xm5)
        runCurrent()
        assertEquals(global, effectsHolder[0])
        assertFalse(prefs.autoEqEnabled())
        assertEquals(60f, prefs.autoStrength(), 0f)
        assertEquals(3f, prefs.autoRangeDb(), 0f)
        assertFalse(prefs.carActive)

        // Entering the car again keeps the restored globals as its restore point.
        second.onActiveDeviceChanged(car)
        runCurrent()
        assertEquals(DeviceEffectProfiles.carDefaults(), effectsHolder[0])
        assertTrue(prefs.carActive)
        assertEquals(global, DeviceEffectProfiles.parse(prefs.globalProfile))
    }

    @Test
    fun `two cars do not leak profiles into each other and user range above 2 dB is kept`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakePrefs()
        val effectsHolder = arrayOf(DeviceEffectProfile(autoEqEnabled = true, autoStrengthPercent = 60f, autoRangeDb = 3f))
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = prefs,
            runtimeProbe = { EngineRuntimeProbes() },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            glideSteps = 1,
            glideStepMs = 1L,
            currentEffects = { effectsHolder[0] },
            applyEffects = { effectsHolder[0] = it },
        )
        controller.start()
        val otherCar = DeviceIdentity("Toyota Corolla", "car_bt_toyota-corolla_abcdef", DeviceCategory.CAR_BLUETOOTH)

        controller.onActiveDeviceChanged(car)
        runCurrent()
        controller.setAutoRangeDb(4f)
        controller.setAutoEqEnabled(false)
        runCurrent()

        controller.onActiveDeviceChanged(otherCar)
        runCurrent()
        // Second car gets defaults, not the first car's overrides.
        assertTrue(prefs.autoEqEnabled())
        assertEquals(50f, prefs.autoStrength(), 0f)
        assertEquals(2f, prefs.autoRangeDb(), 0f)
        assertEquals(DeviceEffectProfiles.carDefaults(), effectsHolder[0])

        controller.onActiveDeviceChanged(car)
        runCurrent()
        assertFalse(prefs.autoEqEnabled())
        assertEquals(4f, prefs.autoRangeDb(), 0f)
    }

    @Test
    fun `profile read that throws SecurityException falls back to car defaults and headphone baseline`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakePrefs().apply { throwOnProfile = true }
        val effectsHolder = arrayOf(DeviceEffectProfile(spatialAudio = true))
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = prefs,
            runtimeProbe = { EngineRuntimeProbes() },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            glideSteps = 1,
            glideStepMs = 1L,
            currentEffects = { effectsHolder[0] },
            applyEffects = { effectsHolder[0] = it },
        )
        controller.start()
        controller.onActiveDeviceChanged(car)
        runCurrent()
        assertEquals(DeviceEffectProfiles.carDefaults(), effectsHolder[0])
        controller.onActiveDeviceChanged(xm5)
        runCurrent()
        assertFalse(controller.state.value.autoEqMatch!!.noMeasuredProfile)
    }
}
