package com.music.bitchord.playback.engine

import com.music.bitchord.crash.CrashReporter
import com.music.bitchord.playback.EffectiveEq
import com.music.bitchord.playback.EqComposer
import com.music.bitchord.playback.EqState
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

    /** Composed four-layer equaliser curve for the EQ screen. */
    private val _effectiveEq = MutableStateFlow(EqComposer.compose(EqState()))
    val effectiveEq: StateFlow<EffectiveEq> = _effectiveEq.asStateFlow()

    private var controller: AudioEngineController? = null
    private var collectJob: Job? = null
    private var eqCollectJob: Job? = null

    fun attach(controller: AudioEngineController, scope: CoroutineScope) {
        if (this.controller === controller) return
        collectJob?.cancel()
        eqCollectJob?.cancel()
        this.controller = controller
        _state.value = controller.state.value
        _effectiveEq.value = controller.effectiveEq.value
        collectJob = scope.launch {
            controller.state.collect { _state.value = it }
        }
        eqCollectJob = scope.launch {
            controller.effectiveEq.collect { _effectiveEq.value = it }
        }
    }

    fun detach(controller: AudioEngineController) {
        if (this.controller !== controller) return
        collectJob?.cancel()
        eqCollectJob?.cancel()
        collectJob = null
        eqCollectJob = null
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

    fun setSongAdaptationEnabled(enabled: Boolean) {
        withController { it.setSongAdaptationEnabled(enabled) }
    }

    fun setAutoRangeDb(db: Float) {
        withController { it.setAutoRangeDb(db) }
    }

    fun setAutoTarget(target: AutoEqTarget) {
        withController { it.setAutoTarget(target) }
    }

    /** Sound controls changed for the active device; persist them into its profile. */
    fun onEffectsChanged() {
        withController { it.onEffectsChanged() }
    }

    fun setAutoEqCompare(active: Boolean) {
        withController { it.setAutoEqCompare(active) }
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
