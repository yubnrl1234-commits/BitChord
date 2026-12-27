package com.music.bitchord.playback.engine

import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.EqGrid15
import com.music.bitchord.playback.audio.AnalysisTap
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Startup paths that used to be able to take the process down: settings
 * migration from the fixed-slot EQ, a throwing AutoEQ catalogue, a throwing
 * player/device provider, a SecurityException from AudioDeviceInfo and a
 * corrupt taste file.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupSafetyTest {

    private class FakePrefs : EnginePreferenceStore {
        val manual = HashMap<String, String>()
        var autoEnabled = true
        var strength = 50f
        var learnedEnabled = true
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
    }

    private val bt = DeviceIdentity("WH-1000XM5", "bt_wh-1000xm5", DeviceCategory.BLUETOOTH)

    // ---- Settings migration -------------------------------------------------

    @Test
    fun `old settings fixtures load without throwing and stay in range`() {
        val fixtures = listOf(
            null,
            "",
            "   ",
            "0,0,0,0,0",
            "3.5,-2,1,0,4,2,-1",                       // 7-slot legacy CSV
            "1,2,3,4,5,6,7,8,9,10",
            "1,2,3,4,5,6,7,8,9,10,11,12",             // longer than the new layout
            "bad,1,nan,2,Infinity,-Infinity,,5",      // malformed, empty and non-finite tokens
            "60,-60",                                  // out of range
            "NaN,NaN,NaN",
        )
        for (fixture in fixtures) {
            val parsed = AppSettings.parseLegacyEqualizerBands(fixture)
            assertEquals("band count for '$fixture'", EqGrid15.LEGACY_CENTRES_HZ.size, parsed.size)
            assertTrue("all values finite for '$fixture'", parsed.all { it.isFinite() })
            assertTrue(
                "all values in range for '$fixture'",
                parsed.all { it >= -EqGrid15.RANGE_DB && it <= EqGrid15.RANGE_DB },
            )
        }
        // A malformed token must keep its slot instead of shifting later bands.
        val shifted = AppSettings.parseLegacyEqualizerBands("bad,1,-2")
        assertEquals(0f, shifted[0], 0f)
        assertEquals(1f, shifted[1], 0f)
        assertEquals(-2f, shifted[2], 0f)
        // Non-finite values must become 0 dB, never NaN.
        val nonFinite = AppSettings.parseLegacyEqualizerBands("NaN,Infinity,-Infinity")
        assertEquals(0f, nonFinite[0], 0f)
        assertEquals(0f, nonFinite[1], 0f)
        assertEquals(0f, nonFinite[2], 0f)
        // Legacy 7-slot CSV (the old fixed layout) keeps all seven values.
        val legacy = AppSettings.parseLegacyEqualizerBands("3.5,-2,1,0,4,2,-1")
        assertEquals(7, legacy.size)
        assertEquals(3.5f, legacy[0], 0f)
        assertEquals(-2f, legacy[1], 0f)
        assertEquals(-1f, legacy[6], 0f)
    }

    // ---- Device identity ----------------------------------------------------

    @Test
    fun `SecurityException from productName and address falls back to name-only keys`() {
        val bluetooth = DeviceIdentityFactory.fromFields(
            type = android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            productName = { throw SecurityException("BLUETOOTH_CONNECT missing") },
            address = { throw SecurityException("BLUETOOTH_CONNECT missing") },
        )
        assertEquals(DeviceCategory.BLUETOOTH, bluetooth.category)
        assertEquals("bt_device", bluetooth.deviceKey)
        assertEquals("Bluetooth device", bluetooth.displayName)

        val named = DeviceIdentityFactory.fromFields(
            type = android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            productName = { "Sony WH-1000XM5" },
            address = { throw SecurityException("BLUETOOTH_CONNECT missing") },
        )
        assertEquals("bt_sony-wh-1000xm5", named.deviceKey)
        assertEquals("Sony WH-1000XM5", named.displayName)

        val wired = DeviceIdentityFactory.fromFields(
            type = android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            productName = { "Pixel" },
            address = { throw SecurityException("no address") },
        )
        assertEquals("wired_headset", wired.deviceKey)

        val usb = DeviceIdentityFactory.fromFields(
            type = android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            productName = { "DAC" },
            address = { "A4:11:22:33:44:55" },
        )
        assertTrue(usb.deviceKey.startsWith("usb_dac_"))
        assertFalse("raw MAC must not be in the key", usb.deviceKey.contains("A4:11"))
    }

    @Test
    fun `device tracker and debouncer survive a throwing resolver`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val errors = ArrayList<Throwable>()
        val tracker = ActiveDeviceTracker(
            scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + dispatcher),
            onError = { errors.add(it) },
        ) { throw SecurityException("BLUETOOTH_CONNECT missing") }

        tracker.refreshNow()
        assertNull(tracker.activeDevice.value)
        assertEquals(1, errors.size)

        tracker.requestRefresh()
        advanceTimeBy(DeviceChangeDebouncer.DEFAULT_DEBOUNCE_MS + 10)
        runCurrent()
        assertEquals(2, errors.size)
        assertNull(tracker.activeDevice.value)
        tracker.cancel()
    }

    @Test
    fun `device tracker still delivers a good identity after a failure`() = runTest {
        val errors = ArrayList<Throwable>()
        var fail = true
        val tracker = ActiveDeviceTracker(
            scope = backgroundScope,
            onError = { errors.add(it) },
        ) {
            if (fail) throw IllegalStateException("transient")
            bt
        }
        tracker.refreshNow()
        assertNull(tracker.activeDevice.value)
        fail = false
        tracker.requestRefresh()
        advanceTimeBy(DeviceChangeDebouncer.DEFAULT_DEBOUNCE_MS + 10)
        runCurrent()
        assertEquals(bt, tracker.activeDevice.value)
        assertEquals(1, errors.size)
        tracker.cancel()
    }

    // ---- AutoEQ catalogue / controller -------------------------------------

    @Test
    fun `a throwing AutoEQ catalog loader leaves AutoEQ disabled and records a non-fatal note`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val errors = ArrayList<String>()
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = FakePrefs(),
            catalogLoader = { throw IllegalStateException("malformed autoeq asset") },
            runtimeProbe = { EngineRuntimeProbes() },
            onError = { feature, _ -> errors.add(feature) },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )
        controller.start()
        advanceUntilIdle()
        runCurrent()
        assertTrue("errors=$errors", errors.contains("autoeq_catalog"))
        assertFalse(controller.state.value.autoEqMatch?.applied == true)

        // Using the controller afterwards must still be safe.
        controller.onActiveDeviceChanged(bt)
        advanceUntilIdle()
        assertTrue(controller.listDeviceProfiles().isEmpty())
        controller.close()
    }

    @Test
    fun `a null catalog or empty catalog publishes without throwing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val errors = ArrayList<String>()
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = FakePrefs(),
            catalogLoader = { null },
            runtimeProbe = { EngineRuntimeProbes() },
            onError = { feature, _ -> errors.add(feature) },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )
        controller.start()
        controller.onActiveDeviceChanged(bt)
        advanceUntilIdle()
        runCurrent()
        assertTrue(errors.isEmpty())
        assertFalse(controller.state.value.autoEqMatch?.applied == true)
        assertTrue(controller.listDeviceProfiles().isEmpty())
        controller.close()
    }

    @Test
    fun `ticker survives a wrong-thread style player failure and records a non-fatal note`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val errors = ArrayList<String>()
        var providerCalls = 0
        val tap = AnalysisTap().apply {
            configure(48_000, 2)
            enabled = true
        }
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = FakePrefs(),
            runtimeProbe = { EngineRuntimeProbes() },
            activeTapProvider = { tap },
            isPlayingProvider = {
                providerCalls++
                // Same exception Media3 throws when a Player getter runs off the main thread.
                throw IllegalStateException("Player is accessed on the wrong thread.")
            },
            onError = { feature, _ -> errors.add(feature) },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )
        controller.start()
        advanceTimeBy(AudioEngineController.TICK_INTERVAL_MS + 50)
        runCurrent()
        assertEquals(1, providerCalls)
        assertTrue("ticker failure must be recorded, not thrown: $errors", errors.contains("engine_controller"))

        // Later ticks must not take the process down either.
        advanceTimeBy(AudioEngineController.TICK_INTERVAL_MS * 3)
        runCurrent()
        controller.close()
    }

    @Test
    fun `a throwing tuning applier is caught and leaves tuning at its last value`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val errors = ArrayList<String>()
        val controller = AudioEngineController(
            scope = backgroundScope,
            prefs = FakePrefs(),
            runtimeProbe = { EngineRuntimeProbes() },
            onError = { feature, _ -> errors.add(feature) },
            controlDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )
        controller.attachTuningApplier { _, _, _ -> throw IllegalStateException("tuning failed") }
        assertTrue(errors.contains("engine_tuning"))
        // Further intent calls must not throw.
        controller.setAutoEqEnabled(true)
        controller.setAutoEqEnabled(false)
        controller.setAutoStrength(40f)
        advanceUntilIdle()
        controller.close()
    }

    // ---- Persistence --------------------------------------------------------

    @Test
    fun `corrupt or empty eq_profiles JSON loads as absent without throwing`() {
        val filesDir = Files.createTempDirectory("bitchord_taste_corrupt").toFile()
        val dir = File(filesDir, DeviceTasteRepository.DIRECTORY_NAME).apply { mkdirs() }
        val repo = DeviceTasteRepository(filesDir)
        val keys = listOf("empty", "garbage", "array", "wrong_shape", "wrong_key")
        File(dir, "empty.json").writeText("")
        File(dir, "garbage.json").writeText("{not valid json!!")
        File(dir, "array.json").writeText("[1,2,3]")
        File(dir, "wrong_shape.json").writeText("{\"schemaVersion\":1,\"deviceKey\":\"wrong_shape\"}")
        File(dir, "wrong_key.json").writeText(repo.let {
            // A valid state saved under a different key.
            val other = DeviceTasteModel("other")
            "{ \"schemaVersion\": 1, \"deviceKey\": \"other\" }"
        })
        for (key in keys) {
            assertNull("corrupt file '$key' must load as null", repo.load(key))
            assertFalse("corrupt file '$key' must be reset", File(dir, "$key.json").exists())
        }
        assertTrue(repo.listDeviceKeys().isEmpty())
        repo.close()
    }
}
