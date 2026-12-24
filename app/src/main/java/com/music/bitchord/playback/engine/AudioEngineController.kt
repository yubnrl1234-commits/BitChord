package com.music.bitchord.playback.engine

import com.music.bitchord.playback.EqCurve
import com.music.bitchord.playback.EqLayout
import com.music.bitchord.playback.ParametricEq
import com.music.bitchord.playback.audio.AnalysisTap
import com.music.bitchord.playback.autoeq.AutoEqProfile
import com.music.bitchord.playback.parametricCurve
import kotlin.math.abs
import kotlin.math.ln
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Facade for the per-headphone audio engine.
 *
 * Owns the observable [state], device-scoped AutoEQ baselines, the live tonal
 * analyzer (fed by the active player's [AnalysisTap] every 2 s), the AutoEQ
 * policy and the per-device learner. All control work runs on
 * [controlDispatcher] (Dispatchers.Default by default); disk I/O runs on
 * [ioDispatcher] (Dispatchers.IO). The audio thread only writes into the
 * analysis tap's preallocated double buffer.
 */
class AudioEngineController(
    private val scope: CoroutineScope,
    private val prefs: EnginePreferenceStore,
    private val tasteRepository: DeviceTasteRepository? = null,
    private val catalogLoader: (() -> AutoEqCatalog?)? = null,
    private val initialCatalog: AutoEqCatalog? = null,
    private val runtimeProbe: () -> EngineRuntimeProbes = { EngineRuntimeProbes() },
    private val activeTapProvider: () -> AnalysisTap? = { null },
    private val isPlayingProvider: () -> Boolean = { false },
    private val onBypassChanged: (Boolean) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val controlDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val glideSteps: Int = DEFAULT_GLIDE_STEPS,
    private val glideStepMs: Long = DEFAULT_GLIDE_STEP_MS,
    /** Receives non-fatal failures of optional engine features (never throws into the controller). */
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    val trackContext: TrackContextProvider = TrackContextProvider.NONE,
) {
    private val _state = MutableStateFlow(AudioEngineState())
    val state: StateFlow<AudioEngineState> = _state.asStateFlow()

    private var tuningApplier: ((Boolean, EqCurve, Float) -> Unit)? = null

    private var started = false
    private var deviceInitialized = false
    private var activeIdentity: DeviceIdentity? = null
    private var catalog: AutoEqCatalog? = initialCatalog
    private var baselineProfile: AutoEqProfile? = null
    private var baselineBands: List<com.music.bitchord.playback.EqBand> = emptyList()
    private var autoMatch: AutoEqMatchState = AutoEqMatchState()

    private val tonalAnalyzer = TonalAnalyzer()
    private val policy = AutoEqPolicy(strengthPercent = prefs.autoStrength())
    private val tasteRegistry = DeviceTasteRegistry()
    private var currentModel: DeviceTasteModel? = null
    private val lastTonalVector = FloatArray(BANDS)
    private var tonalAvailable = false
    private val appliedAutoOffsets = FloatArray(BANDS)
    private val levelsScratch = FloatArray(BANDS)
    private var lastLearnedState = LearnedTasteState()

    private var userEnabled = false
    private var userCurve: EqCurve = EqCurve.FLAT
    private var userBalance = 0f
    private var lastManualBands: List<Float>? = null
    private var userEqTouchedThisTrack = false

    private var bypassed = false
    private var bypassReason: String? = null
    private var pcmState = PcmOutputState()
    private var spatialState = SpatialState()

    private var catalogJob: Job? = null
    private var tickerJob: Job? = null
    private var glideJob: Job? = null
    private var lastBypassNotified: Boolean? = null
    private var tonalDisabled = false
    private var tickerDisabled = false
    private var tuningDisabled = false
    private var runtimeDisabled = false

    private fun report(feature: String, error: Throwable) {
        try {
            onError(feature, error)
        } catch (_: Throwable) {
            // Diagnostics must never throw back into the engine.
        }
    }

    /** AutoEQ matching failure leaves AutoEQ off instead of taking the controller down. */
    private fun safeRefreshMatch() {
        try {
            refreshMatchForActiveDevice()
        } catch (t: Throwable) {
            report("autoeq", t)
            baselineProfile = null
            baselineBands = emptyList()
            autoMatch = AutoEqMatchState()
        }
    }

    // ---- Lifecycle ---------------------------------------------------------

    fun attachTuningApplier(applier: (enabled: Boolean, curve: EqCurve, balance: Float) -> Unit) {
        tuningApplier = applier
        recomputeTuning()
        publishState()
    }

    fun start() {
        if (started) return
        started = true
        if (catalog == null && catalogLoader != null) {
            catalogJob = scope.launch(ioDispatcher) {
                val loaded = try {
                    catalogLoader.invoke()
                } catch (t: Throwable) {
                    report("autoeq_catalog", t)
                    null
                }
                try {
                    withContext(controlDispatcher) {
                        catalog = loaded
                        safeRefreshMatch()
                        recomputeTuning()
                        publishState()
                    }
                } catch (t: Throwable) {
                    // Catalogue parsing/matching failed: leave AutoEQ disabled.
                    report("autoeq", t)
                    catalog = null
                    baselineProfile = null
                    baselineBands = emptyList()
                    autoMatch = AutoEqMatchState()
                    try {
                        publishState()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        safeRefreshMatch()
        refreshRuntime()
        startTicker()
    }

    fun close() {
        tickerJob?.cancel()
        catalogJob?.cancel()
        glideJob?.cancel()
        persistTasteNow()
        tasteRepository?.close()
        started = false
    }

    // ---- Device ------------------------------------------------------------

    /** Called after the service's debounced device resolution. */
    fun onActiveDeviceChanged(identity: DeviceIdentity?) {
        if (deviceInitialized && identity == activeIdentity) return
        persistTasteNow()
        deviceInitialized = true
        activeIdentity = identity
        tonalAnalyzer.reset()
        lastTonalVector.fill(0f)
        tonalAvailable = false
        userEqTouchedThisTrack = false
        policy.reset()
        appliedAutoOffsets.fill(0f)
        glideJob?.cancel()

        val key = identity?.deviceKey
        currentModel = key?.let {
            try {
                tasteRegistry.modelFor(it)
            } catch (t: Throwable) {
                report("taste_learner", t)
                null
            }
        }
        safeRefreshMatch()
        recomputeTuning()
        publishState()

        if (key != null && tasteRepository != null && currentModel != null) {
            scope.launch(ioDispatcher) {
                val loaded = try {
                    tasteRepository.load(key)
                } catch (t: Throwable) {
                    report("taste_learner", t)
                    null
                }
                try {
                    withContext(controlDispatcher) {
                        if (activeIdentity?.deviceKey == key && loaded != null) {
                            currentModel?.restore(loaded)
                            recomputeTuning()
                            publishState()
                        }
                    }
                } catch (t: Throwable) {
                    // A corrupt or incompatible learner state leaves the learner off.
                    report("taste_learner", t)
                    currentModel?.reset()
                }
            }
        }
    }

    // ---- User EQ -----------------------------------------------------------

    /** Both players' chains are fed only through here, so they always match. */
    fun setUserEq(enabled: Boolean, curve: EqCurve, balance: Float) {
        userEnabled = enabled
        userCurve = curve
        userBalance = balance
        recomputeTuning()
    }

    /** A manual slider/preset change: strong ground truth for the learner. */
    fun onManualEqChanged(bandsDb: List<Float>) {
        if (bypassed) return
        val previous = lastManualBands
        if (previous != null && previous == bandsDb) return
        lastManualBands = bandsDb.toList()
        userEqTouchedThisTrack = true
        val model = currentModel ?: return
        try {
            model.onManualEqChange(lastTonalVector, manualBandsToOctaveOffsets(bandsDb))
        } catch (t: Throwable) {
            report("taste_learner", t)
            return
        }
        recomputeTuning()
        persistTasteDebounced()
        publishState()
    }

    // ---- Track / volume signals -------------------------------------------

    /** A new track started: reset the tonal EMA and per-track touch flag. */
    fun onTrackChanged() {
        tonalAnalyzer.reset()
        lastTonalVector.fill(0f)
        tonalAvailable = false
        userEqTouchedThisTrack = false
        userEqTouchedThisTrack = false
        publishState()
    }

    /**
     * Called when a track ends or is replaced. A track listened past 60%
     * without touching EQ becomes a tiny confidence update for the learner.
     */
    fun onTrackEnded(fractionPlayed: Float) {
        if (bypassed) return
        if (fractionPlayed < TRACK_COMPLETE_FRACTION || userEqTouchedThisTrack) return
        val model = currentModel ?: return
        try {
            model.onTrackCompleted(lastTonalVector)
        } catch (t: Throwable) {
            report("taste_learner", t)
            return
        }
        recomputeTuning()
        persistTasteDebounced()
        publishState()
    }

    /** Volume drop signal; only counted by the model within 5 s of auto EQ change. */
    fun onOutputVolumeChanged(previousVolume: Float, newVolume: Float) {
        if (bypassed) return
        if (newVolume >= previousVolume) return
        val model = currentModel ?: return
        val changed = try {
            model.onVolumeDrop(clockMs(), lastTonalVector)
        } catch (t: Throwable) {
            report("taste_learner", t)
            false
        }
        if (changed) {
            recomputeTuning()
            persistTasteDebounced()
            publishState()
        }
    }

    // ---- Intents -----------------------------------------------------------

    fun setAutoEqEnabled(enabled: Boolean) {
        if (prefs.autoEqEnabled() != enabled) {
            prefs.setAutoEqEnabled(enabled)
            if (!enabled) {
                // Explicitly turning Auto-EQ off decays learned intensity.
                try {
                    currentModel?.onAutoEqDisabled()
                } catch (t: Throwable) {
                    report("taste_learner", t)
                }
                persistTasteDebounced()
                policy.reset()
                glideJob?.cancel()
                appliedAutoOffsets.fill(0f)
            } else {
                safeRefreshMatch()
            }
        }
        recomputeTuning()
        publishState()
    }

    fun setAutoStrength(percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        prefs.setAutoStrength(clamped)
        policy.setStrengthPercent(clamped)
        publishState()
    }

    fun pickAutoEqProfile(profileId: String?) {
        val key = activeIdentity?.deviceKey ?: return
        prefs.setManualProfile(key, profileId)
        policy.reset()
        glideJob?.cancel()
        appliedAutoOffsets.fill(0f)
        safeRefreshMatch()
        recomputeTuning()
        publishState()
    }

    fun setLearnedTasteEnabled(enabled: Boolean) {
        prefs.setLearnedTasteEnabled(enabled)
        recomputeTuning()
        publishState()
    }

    fun resetDeviceProfile(deviceKey: String) {
        tasteRegistry.resetDevice(deviceKey)
        if (activeIdentity?.deviceKey == deviceKey) currentModel?.reset()
        if (tasteRepository != null) tasteRepository.resetDevice(deviceKey)
        recomputeTuning()
        publishState()
    }

    fun listDeviceProfiles(): List<AutoEqProfileSummary> = try {
        catalog?.summaries().orEmpty()
    } catch (t: Throwable) {
        report("autoeq", t)
        emptyList()
    }

    /** Sample count of the active device's taste model (test visibility). */
    internal fun learnerSampleCount(): Int = currentModel?.sampleCount ?: 0

    // ---- Runtime state -----------------------------------------------------

    /** Re-reads PCM/bit-perfect/spatial status from the service. */
    fun refreshRuntime() {
        if (runtimeDisabled) return
        val probes = try {
            runtimeProbe()
        } catch (t: Throwable) {
            runtimeDisabled = true
            report("engine_runtime", t)
            return
        }
        val pcm = probes.pcm
        val nowBypassed = pcm.bitPerfectActive || pcm.dspBypassed
        if (lastBypassNotified != nowBypassed) {
            bypassed = nowBypassed
            lastBypassNotified = nowBypassed
            if (nowBypassed) {
                glideJob?.cancel()
                tonalAnalyzer.reset()
                lastTonalVector.fill(0f)
                tonalAvailable = false
            }
            try {
                onBypassChanged(nowBypassed)
            } catch (t: Throwable) {
                report("engine_controller", t)
            }
        } else {
            bypassed = nowBypassed
        }
        val reason = pcm.bypassReason ?: if (nowBypassed) "bypassed" else null
        bypassReason = reason
        pcmState = PcmOutputState(
            opened = pcm.opened,
            encoding = pcm.encoding,
            sampleRateHz = pcm.sampleRateHz,
            isFloat = pcm.isFloat,
            is16Bit = pcm.encoding == "PCM16",
            bitPerfect = pcm.bitPerfectActive,
            dspBypassed = nowBypassed,
            bypassReason = reason,
        )
        spatialState = SpatialState(
            spatializerAvailable = probes.spatial.spatializerAvailable,
            headTrackerAvailable = probes.spatial.headTrackerAvailable,
            widenerEnabled = probes.spatial.widenerEnabled,
            crossfeedEnabled = probes.spatial.crossfeedEnabled,
            crossfeedGain = probes.spatial.crossfeedGain,
        )
        publishState()
    }

    // ---- Analysis window ---------------------------------------------------

    private fun startTicker() {
        if (tickerJob != null || tickerDisabled) return
        tickerJob = scope.launch(controlDispatcher) {
            while (isActive) {
                delay(TICK_INTERVAL_MS)
                try {
                    tick()
                } catch (t: Throwable) {
                    // Last line of defence: never let a tick kill the process.
                    tickerDisabled = true
                    report("engine_controller", t)
                    return@launch
                }
            }
        }
    }

    private fun tick() {
        refreshRuntime()
        if (bypassed || tonalDisabled || tickerDisabled) return
        val tap = try {
            activeTapProvider()
        } catch (t: Throwable) {
            tonalDisabled = true
            report("tonal_tap", t)
            return
        } ?: return
        // The player providers must run on the main thread (controlDispatcher);
        // a failure disables the ticker but keeps runtime state refreshing.
        val playing = try {
            isPlayingProvider()
        } catch (t: Throwable) {
            tickerDisabled = true
            tickerJob?.cancel()
            report("engine_controller", t)
            return
        }
        if (!playing) return
        val levels = try {
            tap.readLevels(levelsScratch)
        } catch (t: Throwable) {
            tonalDisabled = true
            report("tonal_tap", t)
            return
        }
        if (!levels) return
        try {
            processAnalysisWindow(levelsScratch, TICK_SECONDS, paused = false)
        } catch (t: Throwable) {
            tonalDisabled = true
            report("tonal_learner", t)
        }
    }

    /** Control-side handling of one 2-second analysis window. */
    internal fun processAnalysisWindow(
        levelsDb: FloatArray,
        dtSeconds: Float = TICK_SECONDS,
        paused: Boolean = false,
    ) {
        if (bypassed) return
        val accepted = tonalAnalyzer.update(levelsDb, dtSeconds, paused)
        if (!accepted) return
        tonalAnalyzer.copyTonalVector(lastTonalVector)
        tonalAvailable = true

        if (prefs.autoEqEnabled() && baselineBands.isNotEmpty()) {
            val target = policy.update(lastTonalVector)
            var changed = false
            for (i in 0 until BANDS) {
                if (abs(target[i] - appliedAutoOffsets[i]) > 0.01f) {
                    changed = true
                    break
                }
            }
            if (changed) {
                currentModel?.onAutomaticEqChange(clockMs())
                glideAutoOffsets(target)
            }
        }
        recomputeTuning()
        publishState()
    }

    private fun glideAutoOffsets(target: FloatArray) {
        glideJob?.cancel()
        val targetCopy = target.copyOf()
        if (glideSteps <= 0 || glideStepMs <= 0L) {
            targetCopy.copyInto(appliedAutoOffsets)
            recomputeTuning()
            publishState()
            return
        }
        glideJob = scope.launch(controlDispatcher) {
            val start = appliedAutoOffsets.copyOf()
            for (step in 1..glideSteps) {
                delay(glideStepMs)
                val t = step.toFloat() / glideSteps
                for (i in 0 until BANDS) {
                    appliedAutoOffsets[i] = start[i] + (targetCopy[i] - start[i]) * t
                }
                recomputeTuning()
                publishState()
            }
        }
    }

    // ---- Composition -------------------------------------------------------

    private fun recomputeTuning() {
        val autoOn = prefs.autoEqEnabled()
        val baseline = if (autoOn) baselineBands else emptyList()
        val model = currentModel
        val learnedEnabled = prefs.learnedTasteEnabled()
        val learned = if (learnedEnabled && model != null) {
            model.predictOffsets(lastTonalVector)
        } else {
            LearnedOffsets(false, FloatArray(BANDS), model?.adjustmentCount ?: 0, model?.confidence ?: 0f, model?.sampleCount ?: 0)
        }
        val learnedActive = learnedEnabled && learned.active
        val correction = FloatArray(BANDS)
        for (i in 0 until BANDS) {
            var o = if (autoOn) appliedAutoOffsets[i] else 0f
            if (learnedActive) o += learned.offsetsDb[i]
            correction[i] = o.coerceIn(-MAX_CORRECTION_DB, MAX_CORRECTION_DB)
        }
        var anyCorrection = false
        for (i in 0 until BANDS) {
            if (abs(correction[i]) >= 0.005f) {
                anyCorrection = true
                break
            }
        }
        lastLearnedState = LearnedTasteState(
            active = learnedActive,
            adjustmentCount = model?.adjustmentCount ?: 0,
            confidence = model?.confidence ?: 0f,
        )
        val applier = tuningApplier ?: return
        if (tuningDisabled) return
        try {
            val userBands = if (userEnabled) userCurve.bands() else emptyList()
            if (baseline.isEmpty() && !anyCorrection && !learnedActive) {
                // Preserve the legacy curve exactly when the engine adds nothing.
                applier(userEnabled, if (userEnabled) userCurve else EqCurve.FLAT, userBalance)
            } else {
                val combined = EqBandComposer.composeEngineBands(userBands, baseline, correction)
                val curve = if (combined.isEmpty()) EqCurve.FLAT else parametricCurve(combined)
                applier(combined.isNotEmpty() || userEnabled, curve, userBalance)
            }
        } catch (t: Throwable) {
            // Leave tuning at its last good value instead of throwing on the audio path.
            tuningDisabled = true
            report("engine_tuning", t)
        }
    }

    private fun refreshMatchForActiveDevice() {
        val identity = activeIdentity
        if (identity == null) {
            baselineProfile = null
            baselineBands = emptyList()
            autoMatch = AutoEqMatchState()
            return
        }
        val manualId = prefs.manualProfileFor(identity.deviceKey)
        if (manualId == NO_CORRECTION_PROFILE) {
            baselineProfile = null
            baselineBands = emptyList()
            autoMatch = AutoEqMatchState(
                profileId = NO_CORRECTION_PROFILE,
                profileName = null,
                confidence = 0f,
                manual = true,
                applied = false,
            )
            return
        }
        if (manualId != null) {
            val profile = catalog?.profile(manualId)
            if (profile != null) {
                applyBaseline(profile, confidence = 1f, manual = true)
                return
            }
        }
        val currentCatalog = catalog
        if (currentCatalog == null) {
            baselineProfile = null
            baselineBands = emptyList()
            autoMatch = AutoEqMatchState()
            return
        }
        val result = currentCatalog.match(identity.displayName)
        val best = result.best
        if (best != null && result.autoApplicable) {
            val profile = currentCatalog.profile(best.entry.id)
            if (profile != null) {
                applyBaseline(profile, confidence = best.confidence, manual = false)
                return
            }
        }
        baselineProfile = null
        baselineBands = emptyList()
        autoMatch = AutoEqMatchState(
            profileId = best?.entry?.id,
            profileName = best?.entry?.name,
            confidence = best?.confidence ?: 0f,
            manual = false,
            applied = false,
        )
    }

    private fun applyBaseline(profile: AutoEqProfile, confidence: Float, manual: Boolean) {
        baselineProfile = profile
        baselineBands = profile.bands
        autoMatch = AutoEqMatchState(
            profileId = profile.id,
            profileName = profile.name,
            confidence = confidence,
            manual = manual,
            applied = true,
        )
    }

    private fun publishState() {
        val identity = activeIdentity
        val deviceState = identity?.let {
            ActiveDeviceState(it.displayName, it.deviceKey, it.category)
        }
        _state.value = AudioEngineState(
            activeDevice = deviceState,
            autoEqMatch = autoMatch,
            tonalSummary = TonalSummaryState(
                smoothedVectorDb = if (tonalAvailable) lastTonalVector.toList() else emptyList(),
                available = tonalAvailable,
            ),
            learnedTaste = lastLearnedState,
            pcm = pcmState,
            spatial = spatialState,
            engineBypassReason = bypassReason,
            autoEqEnabled = prefs.autoEqEnabled(),
            autoStrengthPercent = prefs.autoStrength(),
            learnedTasteEnabled = prefs.learnedTasteEnabled(),
            autoEqBaselineBands = if (prefs.autoEqEnabled() && autoMatch.applied) baselineBands else emptyList(),
        )
    }

    // ---- Persistence -------------------------------------------------------

    private fun persistTasteDebounced() {
        val key = activeIdentity?.deviceKey ?: return
        val model = currentModel ?: return
        try {
            tasteRepository?.saveDebounced(key, model.exportState())
        } catch (t: Throwable) {
            report("taste_learner", t)
        }
    }

    private fun persistTasteNow() {
        val key = activeIdentity?.deviceKey ?: return
        val model = currentModel ?: return
        val repo = tasteRepository ?: return
        val state = try {
            model.exportState()
        } catch (t: Throwable) {
            report("taste_learner", t)
            return
        }
        scope.launch(ioDispatcher) {
            try {
                repo.saveNow(key, state)
            } catch (t: Throwable) {
                report("taste_learner", t)
            }
        }
    }

    private fun manualBandsToOctaveOffsets(values: List<Float>): FloatArray {
        val freqs = EqLayout.MANUAL_BANDS_HZ
        val out = FloatArray(BANDS)
        for (i in 0 until BANDS) {
            val f = ParametricEq.OCTAVE_CENTERS_HZ[i]
            val v = when {
                f <= freqs[0] -> values.getOrElse(0) { 0f }
                f >= freqs[freqs.lastIndex] -> values.getOrElse(freqs.lastIndex) { 0f }
                else -> {
                    var lower = 0
                    for (j in 0 until freqs.size - 1) {
                        if (f >= freqs[j] && f <= freqs[j + 1]) {
                            lower = j
                            break
                        }
                    }
                    val logF = ln(f.toDouble())
                    val log0 = ln(freqs[lower].toDouble())
                    val log1 = ln(freqs[lower + 1].toDouble())
                    val t = ((logF - log0) / (log1 - log0)).toFloat().coerceIn(0f, 1f)
                    val a = values.getOrElse(lower) { 0f }
                    val b = values.getOrElse(lower + 1) { 0f }
                    a + (b - a) * t
                }
            }
            out[i] = v.coerceIn(-MAX_CORRECTION_DB, MAX_CORRECTION_DB)
        }
        return out
    }

    companion object {
        /** Manual pick that turns AutoEQ correction off for this device. */
        const val NO_CORRECTION_PROFILE = "__none__"
        const val BANDS = 10
        const val TICK_INTERVAL_MS = 2_000L
        const val TICK_SECONDS = 2f
        const val DEFAULT_GLIDE_STEPS = 6
        const val DEFAULT_GLIDE_STEP_MS = 50L
        const val MAX_CORRECTION_DB = 3f
        const val TRACK_COMPLETE_FRACTION = 0.6f
    }
}
