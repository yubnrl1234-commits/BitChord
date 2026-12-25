package com.music.bitchord.playback.engine

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Disk persistence for per-device taste models:
 * `filesDir/eq_profiles/<deviceKey>.json`, with a schema version, debounced
 * writes on Dispatchers.IO and atomic replace (temp file then rename).
 */
class DeviceTasteRepository(
    filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val onError: (Throwable) -> Unit = {},
) {
    private val directory = File(filesDir, DIRECTORY_NAME)
    private val scope = CoroutineScope(
        SupervisorJob() + ioDispatcher + CoroutineExceptionHandler { _, error -> report(error) },
    )
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val pending = HashMap<String, Job>()

    /** Number of load/save failures reported through [onError] (diagnostics/tests). */
    var errorCount: Int = 0
        private set

    private fun fileFor(deviceKey: String): File = File(directory, "${safeKey(deviceKey)}.json")

    /**
     * Blocking load; call from Dispatchers.IO. Returns null when absent,
     * corrupt, for another device, or for an unknown future schema. A corrupt
     * or unsupported file is reset (deleted) for that one device and reported
     * through [onError]; this never throws.
     */
    fun load(deviceKey: String): DeviceTasteState? {
        val file = fileFor(deviceKey)
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrElse { error ->
            report(error)
            runCatching { file.delete() }
            return null
        }
        val state = runCatching {
            json.decodeFromString<DeviceTasteState>(text)
        }.getOrElse { error ->
            report(error)
            runCatching { file.delete() }
            return null
        }
        if (state.deviceKey != deviceKey) return null
        if (state.schemaVersion !in 1..DeviceTasteState.SCHEMA_VERSION) {
            report(IllegalStateException("Unsupported taste schema ${state.schemaVersion} for $deviceKey"))
            runCatching { file.delete() }
            return null
        }
        return state
    }

    /** Debounced persist: repeated calls for one device coalesce. */
    fun saveDebounced(deviceKey: String, state: DeviceTasteState) {
        synchronized(pending) { pending.remove(deviceKey)?.cancel() }
        val job = scope.launch {
            try {
                delay(debounceMs)
                writeAtomic(deviceKey, state)
            } catch (t: Throwable) {
                report(t)
            }
        }
        synchronized(pending) { pending[deviceKey] = job }
    }

    /** Immediate atomic write (used by tests and on lifecycle flush). */
    fun saveNow(deviceKey: String, state: DeviceTasteState) {
        synchronized(pending) { pending.remove(deviceKey)?.cancel() }
        writeAtomic(deviceKey, state)
    }

    private fun writeAtomic(deviceKey: String, state: DeviceTasteState) {
        try {
            if (!directory.exists()) directory.mkdirs()
            val target = fileFor(deviceKey)
            val temp = File(directory, "${safeKey(deviceKey)}.json.tmp")
            temp.writeText(json.encodeToString(state))
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            }
        } catch (t: Throwable) {
            report(t)
        }
    }

    private fun report(error: Throwable) {
        errorCount++
        try {
            onError(error)
        } catch (_: Throwable) {
        }
    }

    fun resetDevice(deviceKey: String) {
        synchronized(pending) { pending.remove(deviceKey)?.cancel() }
        scope.launch {
            try {
                fileFor(deviceKey).delete()
                File(directory, "${safeKey(deviceKey)}.json.tmp").delete()
            } catch (t: Throwable) {
                report(t)
            }
        }
    }

    /** Lists persisted device keys (file names without the .json extension). */
    fun listDeviceKeys(): List<String> =
        directory.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.map { it.name.removeSuffix(".json") }
            ?.sorted()
            .orEmpty()

    fun close() {
        scope.cancel()
    }

    private fun safeKey(deviceKey: String): String {
        val cleaned = deviceKey.lowercase().map { ch ->
            if (ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_') ch else '_'
        }.joinToString("")
        return cleaned.ifEmpty { "unknown" }
    }

    companion object {
        const val DIRECTORY_NAME = "eq_profiles"
        const val DEFAULT_DEBOUNCE_MS = 400L
    }
}
