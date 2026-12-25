package com.music.bitchord.playback.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceTasteRepositoryTest {

    @Test
    fun `saves atomically with schema version, debounced on IO dispatcher`() = runTest {
        val filesDir = Files.createTempDirectory("bitchord_taste").toFile()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = DeviceTasteRepository(filesDir, ioDispatcher = dispatcher, debounceMs = 400)
        val key = "bt_wh-1000xm5_a3f9c2"
        val modelA = DeviceTasteModel(key)
        repeat(6) { modelA.onManualEqChange(FloatArray(10), FloatArray(10)) }
        val first = modelA.exportState()
        val modelB = DeviceTasteModel(key)
        repeat(8) { modelB.onManualEqChange(FloatArray(10), FloatArray(10)) }
        val second = modelB.exportState()

        repo.saveDebounced(key, first)
        advanceTimeBy(200)
        runCurrent()
        repo.saveDebounced(key, second)
        advanceTimeBy(399)
        runCurrent()
        val file = java.io.File(filesDir, "eq_profiles/$key.json")
        assertFalse("debounced write must not land early", file.exists())

        advanceTimeBy(2)
        runCurrent()
        assertTrue(file.isFile)
        assertFalse("temp file must be renamed away", java.io.File(filesDir, "eq_profiles/$key.json.tmp").exists())
        val text = file.readText()
        assertTrue(text.contains("\"schemaVersion\":2"))
        assertFalse("raw MAC-like address must never be in the file name", file.name.contains("A4"))

        val loaded = repo.load(key)
        assertNotNull(loaded)
        assertEquals(key, loaded!!.deviceKey)
        assertEquals(DeviceTasteState.SCHEMA_VERSION, loaded.schemaVersion)
        assertEquals(second.adjustmentCount, loaded.adjustmentCount)
        assertEquals(second.sampleCount, loaded.sampleCount)

        repo.resetDevice(key)
        advanceUntilIdle()
        assertNull(repo.load(key))
        repo.close()
    }

    @Test
    fun `load rejects a state saved for another device`() {
        val filesDir = Files.createTempDirectory("bitchord_taste2").toFile()
        val repo = DeviceTasteRepository(filesDir)
        val model = DeviceTasteModel("usb_a")
        repo.saveNow("usb_a", model.exportState().copy(deviceKey = "usb_b"))
        assertNull(repo.load("usb_a"))
        repo.close()
    }

    @Test
    fun `v1 taste file loads and is migrated onto fifteen bands`() {
        val filesDir = Files.createTempDirectory("bitchord_taste_v1").toFile()
        val repo = DeviceTasteRepository(filesDir)
        val key = "usb_dac"
        val dir = java.io.File(filesDir, "eq_profiles").apply { mkdirs() }
        val weights = (0 until 10 * 11).joinToString(",") { "0.25" }
        val cov = (0 until 11 * 11).joinToString(",") { "0.0" }
        java.io.File(dir, "$key.json").writeText(
            """{"schemaVersion":1,"deviceKey":"$key","weights":[$weights],"covariance":[$cov],""" +
                """"sampleCount":4,"adjustmentCount":4,"confidence":0.5,"lastAutoEqChangeMs":-1,"lastVolumeDropAppliedMs":-1}"""
        )
        val loaded = repo.load(key)
        assertNotNull(loaded)
        assertEquals(1, loaded!!.schemaVersion)
        val model = DeviceTasteModel(key)
        assertTrue("restore failed: schema=${loaded.schemaVersion} key=${loaded.deviceKey} w=${loaded.weights.size} c=${loaded.covariance.size}", model.restore(loaded))
        assertEquals(2, DeviceTasteState.SCHEMA_VERSION)
        assertEquals(15 * 16, model.exportState().weights.size)
        assertEquals(0, repo.errorCount)
        repo.close()
    }

    @Test
    fun `corrupt empty and future files reset only that device without throwing`() {
        val filesDir = Files.createTempDirectory("bitchord_taste_bad").toFile()
        val repo = DeviceTasteRepository(filesDir)
        val dir = java.io.File(filesDir, "eq_profiles").apply { mkdirs() }
        val goodKey = "good_device"
        val good = DeviceTasteModel(goodKey)
        repeat(6) { good.onManualEqChange(FloatArray(15), FloatArray(15) { 1f }) }
        repo.saveNow(goodKey, good.exportState())

        for ((key, text) in listOf(
            "corrupt" to "not json at all {{{",
            "empty" to "",
            "future" to """{"schemaVersion":99,"deviceKey":"future","weights":[]}""",
        )) {
            java.io.File(dir, "$key.json").writeText(text)
            assertNull(repo.load(key))
            assertFalse("bad file for $key must be reset", java.io.File(dir, "$key.json").exists())
        }
        assertTrue(repo.errorCount >= 3)
        val stillThere = repo.load(goodKey)
        assertNotNull("other devices must not be touched", stillThere)
        assertEquals(goodKey, stillThere!!.deviceKey)
        repo.close()
    }
}
