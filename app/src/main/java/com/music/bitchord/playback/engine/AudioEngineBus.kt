package com.music.bitchord.playback.engine

import com.music.bitchord.crash.CrashReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Thin UI bridge to the service-owned [AudioEngineController].
 *
 * Mirroring [DspStatusBus], this exposes the controller's state stream and
 * forwards the handful of user intents the Sound screen needs. The controller
 * stays private in PlaybackService; this object never creates a second one.
 */
object AudioEngineBus {
    private val _state = MutableStateFlow(AudioEngineState())
    val state: StateFlow<AudioEngineState> = _state.asStateFlow()

    private var controller: AudioEngineController? = null
    private var collectJob: Job? = null

    fun attach(controller: AudioEngineController, scope: CoroutineScope) {
        if (this.controller === controller) return
        collectJob?.cancel()
        this.controller = controller
        _state.value = controller.state.value
        collectJob = scope.launch {
            controller.state.collect { _state.value = it }
        }
    }

    fun detach(controller: AudioEngineController) {
        if (this.controller !== controller) return
        collectJob?.cancel()
        collectJob = null
        this.controller = null
    }

    private inline fun withController(block: (AudioEngineController) -> Unit) {
        val current = controller ?: return
        try {
            block(current)
        } catch (t: Throwable) {
            // A UI intent must never take the screen down; leave the engine as is.
            CrashReporter.nonFatal("engine_controller", t)
        }
    }

    fun setAutoEqEnabled(enabled: Boolean) {
        withController { it.setAutoEqEnabled(enabled) }
    }

    fun setAutoStrength(percent: Float) {
        withController { it.setAutoStrength(percent) }
    }

    fun pickAutoEqProfile(profileId: String?) {
        withController { it.pickAutoEqProfile(profileId) }
    }

    fun setLearnedTasteEnabled(enabled: Boolean) {
        withController { it.setLearnedTasteEnabled(enabled) }
    }

    fun resetDeviceProfile(deviceKey: String) {
        withController { it.resetDeviceProfile(deviceKey) }
    }

    fun listDeviceProfiles(): List<AutoEqProfileSummary> = try {
        controller?.listDeviceProfiles().orEmpty()
    } catch (t: Throwable) {
        CrashReporter.nonFatal("autoeq_catalog", t)
        emptyList()
    }
}
