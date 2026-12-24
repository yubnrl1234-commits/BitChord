package com.music.bitchord.playback.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks the active output device using the service's existing
 * [android.media.AudioDeviceCallback] events. Changes are debounced by
 * [DeviceChangeDebouncer.DEFAULT_DEBOUNCE_MS] before [activeDevice] updates.
 */
class ActiveDeviceTracker(
    scope: CoroutineScope,
    private val onError: (Throwable) -> Unit = {},
    private val resolve: () -> DeviceIdentity?,
) {
    private val _activeDevice = MutableStateFlow<DeviceIdentity?>(null)
    val activeDevice: StateFlow<DeviceIdentity?> = _activeDevice.asStateFlow()

    private val debouncer = DeviceChangeDebouncer(scope, onError = onError) { _activeDevice.value = it }

    /** Called from the existing AudioDeviceCallback; coalesces bursts. */
    fun requestRefresh() {
        debouncer.submit(resolve)
    }

    /** Immediate resolution for first start, before any device event arrives. */
    fun refreshNow() {
        debouncer.cancel()
        _activeDevice.value = try {
            resolve()
        } catch (t: Throwable) {
            try {
                onError(t)
            } catch (_: Throwable) {
            }
            null
        }
    }

    fun cancel() {
        debouncer.cancel()
    }
}
