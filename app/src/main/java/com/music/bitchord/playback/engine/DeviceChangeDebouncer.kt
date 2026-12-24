package com.music.bitchord.playback.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coalesces rapid output-device events (a Bluetooth headset often arrives as
 * A2DP then LE, or disconnects then reconnects) into one settled callback
 * about [delayMs] after the last event.
 */
class DeviceChangeDebouncer(
    private val scope: CoroutineScope,
    private val delayMs: Long = DEFAULT_DEBOUNCE_MS,
    private val onError: (Throwable) -> Unit = {},
    private val onSettled: (DeviceIdentity?) -> Unit,
) {
    private var pending: Job? = null

    fun submit(resolve: () -> DeviceIdentity?) {
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            val resolved = try {
                resolve()
            } catch (t: Throwable) {
                reportError(t)
                return@launch
            }
            try {
                onSettled(resolved)
            } catch (t: Throwable) {
                reportError(t)
            }
        }
    }

    private fun reportError(error: Throwable) {
        try {
            onError(error)
        } catch (_: Throwable) {
        }
    }

    fun cancel() {
        pending?.cancel()
        pending = null
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 500L
    }
}
