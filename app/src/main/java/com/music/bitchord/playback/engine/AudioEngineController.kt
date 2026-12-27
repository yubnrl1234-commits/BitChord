package com.music.bitchord.playback.engine

import com.music.bitchord.playback.EffectiveEq
import com.music.bitchord.playback.EqGrid15
import com.music.bitchord.playback.engine.AutoEqActivity
import com.music.bitchord.playback.engine.AutoEqReason
import com.music.bitchord.playback.engine.AutoEqStyle
import com.music.bitchord.playback.engine.AutoEqTarget
import com.music.bitchord.playback.engine.AutoEqTargets
import com.music.bitchord.playback.engine.AutoEqTuning
import com.music.bitchord.playback.engine.StyleMatch
import com.music.bitchord.playback.engine.StyleResolver
import com.music.bitchord.playback.EqComposer
import com.music.bitchord.playback.EqCurve
import com.music.bitchord.playback.EqState
import com.music.bitchord.playback.HeadphoneCorrectionLayer
import com.music.bitchord.playback.LearnedTasteLayer
import com.music.bitchord.playback.SongAdaptationLayer
import com.music.bitchord.playback.UserEqLayer
import com.music.bitchord.playback.UserEqMode
import com.music.bitchord.playback.audio.AnalysisTap
import com.music.bitchord.playback.autoeq.AutoEqProfile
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
    /** Snapshot of the current effect settings (widener, crossfeed, room, Auto-EQ settings). */
    private val currentEffects: () -> DeviceEffectProfile = { DeviceEffectProfile() },
    /** Applies the non-Auto-EQ effect settings (widener, crossfeed, room) through AppSettings. */
    private val applyEffects: (DeviceEffectProfile) -> Unit = {},
) {
    private val _state = MutableStateFlow(AudioEngineState())
    val state: StateFlow<AudioEngineState> = _state.asStateFlow()

    /** Composed four-layer curve for the screen and the audio applier. */
    private val _effectiveEq = MutableStateFlow(EqComposer.compose(EqState()))
    val effectiveEq: StateFlow<EffectiveEq> = _effectiveEq.asStateFlow()

    /** Single source of truth for the equaliser layers. */
    private var eqState: EqState = EqState()
    private var lastManualLearnerTarget: FloatArray? = null

    private var tuningApplier: ((Boolean, EqCurve, Float, Int) -> Unit)? = null

    /** Sound controls as they were before the first device profile was applied. */
    private var globalDefaultEffects: DeviceEffectProfile? = null
    private var lastSavedEffects: DeviceEffectProfile? = null
    private var lastSavedEffectsKey: String? = null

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

    private var lastManualBands: List<Float>? = null
    private var userEqTouchedThisTrack = false

    /** Live song adaptation: current track, style, compare and observable state. */
    private var currentTrackId: String? = null
    private var currentStyle: StyleMatch = StyleMatch()
    private var compareActive = false
    private var audioFlowing = false
    private var lastPolicyChangeMs = -1L
    private var autoEqError: String? = null
    private val lastPolicyTargetScratch = FloatArray(BANDS)
    private val lastLearnerScratch15 = FloatArray(EqGrid15.BANDS)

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
        tuningApplier = { enabled, curve, balance, _ -> applier(enabled, curve, balance) }
        recomputeTuning()
        publishState()
    }

    /** Timed variant: the fourth argument is the glide time in ms. */
    fun attachTimedTuningApplier(applier: (enabled: Boolean, curve: EqCurve, balance: Float, glideMs: Int) -> Unit) {
        tuningApplier = applier
        recomputeTuning()
        publishState()
    }

    /** True when the live layer should run: Auto-EQ on and song layer on. */
    private fun adaptationEnabled(): Boolean = prefs.autoEqEnabled() && prefs.songAdaptationEnabled()

    /** Target family for the active output category; headphones until a device is known. */
    private fun activeAutoCategory(): AutoEqCategory {
        val category = activeIdentity?.category ?: return AutoEqCategory.HEADPHONES
        return try {
            AutoEqTargets.categoryFor(category)
        } catch (t: Throwable) {
            report("autoeq", t)
            AutoEqCategory.HEADPHONES
        }
    }

    private fun syncPolicyConfig() {
        val target = prefs.autoTarget()
        val curve = AutoEqTargets.targetDb(activeAutoCategory(), target, currentStyle.style, currentStyle.confidence)
        curve.copyInto(lastPolicyTargetScratch)
        policy.setTargetCurve(curve)
        policy.setRangeDb(prefs.autoRangeDb())
        policy.setIntensityPercent(prefs.autoStrength())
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
        saveActiveDeviceEffects()
        persistTasteNow()
        tasteRepository?.close()
        started = false
    }

    // ---- Device ------------------------------------------------------------

    /** Called after the service's debounced device resolution. */
    fun onActiveDeviceChanged(identity: DeviceIdentity?) {
        if (deviceInitialized && identity == activeIdentity) return
        persistTasteNow()
        val leavingCar = activeIdentity?.category?.isCar == true
        loadGlobalDefaultsIfNeeded()
        // Save what the previous device was using before this device gets a chance to change it.
        if (deviceInitialized) saveActiveDeviceEffects()
        deviceInitialized = true
        activeIdentity = identity
        lastSavedEffects = null
        lastSavedEffectsKey = null
        applyDeviceEffects(identity, leavingCar)
        tonalAnalyzer.reset()
        lastTonalVector.fill(0f)
        tonalAvailable = false
        userEqTouchedThisTrack = false
        policy.reset()
        appliedAutoOffsets.fill(0f)
        glideJob?.cancel()
        audioFlowing = false
        lastPolicyChangeMs = -1L
        autoEqError = null
        syncPolicyConfig()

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
                            val restored = try {
                                currentModel?.restore(loaded) == true
                            } catch (t: Throwable) {
                                report("taste_migration", t)
                                false
                            }
                            if (!restored) {
                                report(
                                    "taste_migration",
                                    IllegalStateException("Could not migrate taste state for $key"),
                                )
                                currentModel?.reset()
                                tasteRepository?.resetDevice(key)
                            }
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

    // ---- Per-device effect profiles ---------------------------------------

    private fun snapshotEffects(): DeviceEffectProfile = try {
        DeviceEffectProfiles.sanitize(
            currentEffects().copy(
                autoEqEnabled = prefs.autoEqEnabled(),
                autoStrengthPercent = prefs.autoStrength(),
                autoRangeDb = prefs.autoRangeDb(),
            ),
        )
    } catch (t: Throwable) {
        report("device_effects", t)
        DeviceEffectProfile()
    }

    /** Called by the sound controls when widener/crossfeed/room changes while a device is active. */
    fun onEffectsChanged() {
        saveActiveDeviceEffects()
    }

    /**
     * Loads the pre-car global snapshot when the previous session ended inside
     * a car, or takes a fresh snapshot outside a car. Persisting both the
     * snapshot and the flag keeps a car profile from becoming the global
     * default after the app is closed while the car is still connected.
     */
    private fun loadGlobalDefaultsIfNeeded() {
        if (globalDefaultEffects != null) return
        val carOverride = try {
            prefs.carEffectsActive()
        } catch (t: Throwable) {
            report("device_effects", t)
            false
        }
        var stored: DeviceEffectProfile? = null
        if (carOverride) {
            val raw = try {
                prefs.globalEffectProfile()
            } catch (t: Throwable) {
                report("device_effects", t)
                null
            }
            stored = DeviceEffectProfiles.parse(raw)
            if (!raw.isNullOrBlank() && stored == null) {
                report("device_effects", IllegalArgumentException("Saved global effect profile is corrupt"))
            }
        }
        globalDefaultEffects = stored ?: snapshotEffects()
    }

    /** Records whether the stored global effect values are a car override, keeping the snapshot. */
    private fun markCarEffectsActive(active: Boolean) {
        try {
            if (active) {
                val snapshot = globalDefaultEffects ?: snapshotEffects().also { globalDefaultEffects = it }
                prefs.setGlobalEffectProfile(DeviceEffectProfiles.serialize(snapshot))
            }
            prefs.setCarEffectsActive(active)
        } catch (t: Throwable) {
            report("device_effects", t)
        }
    }

    /** Persists the active device's current effects into that device's own profile. */
    private fun saveActiveDeviceEffects() {
        val key = activeIdentity?.deviceKey ?: return
        val profile = snapshotEffects()
        if (lastSavedEffectsKey == key && lastSavedEffects == profile) return
        try {
            prefs.setDeviceEffectProfile(key, DeviceEffectProfiles.serialize(profile))
            lastSavedEffectsKey = key
            lastSavedEffects = profile
        } catch (t: Throwable) {
            report("device_effects", t)
        }
    }

    /**
     * Restores the new device's saved effect profile. A car with no profile
     * yet gets the conservative car defaults; a non-car device with no
     * profile keeps the current settings unless we are leaving a car, in
     * which case the pre-car global snapshot is restored. A device supplying
     * one only changes the runtime values; global defaults are kept in
     * [globalDefaultEffects], never overwritten by car defaults.
     */
    private fun applyDeviceEffects(identity: DeviceIdentity?, leavingCar: Boolean) {
        if (identity == null) return
        val raw = try {
            prefs.deviceEffectProfile(identity.deviceKey)
        } catch (t: Throwable) {
            report("device_effects", t)
            null
        }
        val saved = DeviceEffectProfiles.parse(raw)
        val carOverride = try {
            prefs.carEffectsActive()
        } catch (t: Throwable) {
            report("device_effects", t)
            false
        }
        val effective = when {
            saved != null -> saved
            identity.category.isCar -> DeviceEffectProfiles.carDefaults()
            leavingCar || carOverride -> globalDefaultEffects
            else -> null
        } ?: return
        if (identity.category.isCar) markCarEffectsActive(true)
        try {
            prefs.setAutoEqEnabled(effective.autoEqEnabled)
            prefs.setAutoStrength(effective.autoStrengthPercent)
            prefs.setAutoRangeDb(effective.autoRangeDb)
        } catch (t: Throwable) {
            report("device_effects", t)
        }
        try {
            applyEffects(effective)
        } catch (t: Throwable) {
            report("device_effects", t)
        }
        if (!identity.category.isCar) markCarEffectsActive(false)
        // Persist a car's defaults immediately so its profile exists even if the
        // app closes before the next tick. A restored profile is written back
        // clamped; global settings restored for an unseen non-car device are not
        // stored as that device's own profile.
        if (saved != null || identity.category.isCar) {
            try {
                prefs.setDeviceEffectProfile(identity.deviceKey, DeviceEffectProfiles.serialize(effective))
                lastSavedEffectsKey = identity.deviceKey
                lastSavedEffects = effective
            } catch (t: Throwable) {
                report("device_effects", t)
            }
        }
    }

    // ---- User EQ -----------------------------------------------------------

    /**
     * Updates only the user layer from the preset/tone/slider controls. The
     * other three layers are never modified here.
     */
    fun setUserEqLayer(layer: UserEqLayer, balance: Float) {
        eqState = eqState.copy(
            user = layer,
            balance = balance.coerceIn(-1f, 1f),
        )
        recomputeTuning()
        publishState()
    }

    /**
     * A manual slider/preset change: strong ground truth for the learner. The
     * target is the user layer's response relative to the total curve at this
     * moment, with the other layers subtracted, so live song adaptation that
     * was active when the slider moved is not counted a second time.
     */
    fun onManualEqChanged(bandsDb: List<Float>) {
        if (bypassed) return
        val previous = lastManualBands
        if (previous != null && previous == bandsDb) return
        lastManualBands = bandsDb.toList()
        userEqTouchedThisTrack = true
        eqState = eqState.copy(
            user = eqState.user.copy(
                mode = UserEqMode.MANUAL,
                grid15BandsDb = EqGrid15.sanitizeGains(bandsDb),
                advancedBands = emptyList(),
            ),
        )
        val feedback = EqComposer.manualUserFeedbackOctaveDb(eqState, bandsDb)
        lastManualLearnerTarget = feedback.copyOf()
        val model = currentModel
        if (model != null) {
            try {
                model.onManualEqChange(learnerTonalInput15(), EqGrid15.interpolateFrom10(feedback))
            } catch (t: Throwable) {
                report("taste_learner", t)
                recomputeTuning()
                publishState()
                return
            }
            persistTasteDebounced()
        }
        recomputeTuning()
        publishState()
    }

    /** Test visibility: octave target last sent to the learner for a slider move. */
    internal fun lastManualLearnerTargetDb(): FloatArray? = lastManualLearnerTarget?.copyOf()

    // ---- Track / volume signals -------------------------------------------

    /**
     * A new track started: reset the tonal EMA, pending policy and applied
     * song offsets, then resolve the new track's style and re-warm. Called for
     * ordinary transitions and for crossfade handoffs through
     * [onTrackBecameCurrent].
     */
    fun onTrackChanged(trackId: String? = null) {
        currentTrackId = trackId
        tonalAnalyzer.reset()
        lastTonalVector.fill(0f)
        tonalAvailable = false
        audioFlowing = false
        userEqTouchedThisTrack = false
        lastPolicyChangeMs = -1L
        policy.reset()
        currentStyle = resolveStyleForTrack(null)
        syncPolicyConfig()
        glideAutoOffsets(FloatArray(BANDS))
        recomputeTuning()
        publishState()
    }

    private fun resolveStyleForTrack(tonal: FloatArray?): StyleMatch {
        val id = currentTrackId
        val genre = id?.let {
            try {
                trackContext.genreFor(it)
            } catch (t: Throwable) {
                report("auto_style", t)
                null
            }
        }
        if (genre != null) return StyleResolver.resolve(genre, null, null, null)
        if (tonal == null) return StyleMatch()
        val features = id?.let {
            try {
                trackContext.featuresFor(it)
            } catch (t: Throwable) {
                report("auto_style", t)
                null
            }
        }
        val vocal = try {
            id?.let { trackContext.vocalProbabilityFor(it) }
        } catch (t: Throwable) {
            report("auto_style", t)
            null
        } ?: features?.vocalProbability
        return StyleResolver.resolve(
            genre = null,
            tonalDb = tonal,
            bpm = features?.bpm,
            energy = features?.energy,
            lowBandEnergy = features?.lowBandEnergy,
            vocalProbability = vocal,
        )
    }

    /** 10-band tonal vector after the live layer: what the learner sees. */
    private fun learnerTonalInput10(): FloatArray {
        for (i in 0 until BANDS) lastPolicyTargetScratch[i] = lastTonalVector[i] + appliedAutoOffsets[i]
        return lastPolicyTargetScratch
    }

    /** Same vector interpolated onto the 15-band grid the v2 learner uses. */
    private fun learnerTonalInput15(): FloatArray {
        val source = learnerTonalInput10()
        val interpolated = EqGrid15.interpolateFrom10(source)
        interpolated.copyInto(lastLearnerScratch15)
        return lastLearnerScratch15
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
            model.onTrackCompleted(learnerTonalInput15())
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
                resetAutoAdaptation()
            } else {
                safeRefreshMatch()
                tonalAnalyzer.reset()
                lastTonalVector.fill(0f)
                tonalAvailable = false
                audioFlowing = false
                policy.reset()
                lastPolicyChangeMs = -1L
                autoEqError = null
                syncPolicyConfig()
            }
        }
        saveActiveDeviceEffects()
        recomputeTuning()
        publishState()
    }

    private fun resetAutoAdaptation() {
        policy.reset()
        glideJob?.cancel()
        appliedAutoOffsets.fill(0f)
        audioFlowing = false
        lastPolicyChangeMs = -1L
        tonalAnalyzer.reset()
        lastTonalVector.fill(0f)
        tonalAvailable = false
    }

    /** Live intensity 0..100 %. */
    fun setAutoStrength(percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        prefs.setAutoStrength(clamped)
        policy.setIntensityPercent(clamped)
        saveActiveDeviceEffects()
        recomputeTuning()
        publishState()
    }

    /** Range cap in dB, 3 default up to 6 advanced. */
    fun setAutoRangeDb(db: Float) {
        val clamped = db.coerceIn(AutoEqTuning.MIN_RANGE_DB, AutoEqTuning.MAX_RANGE_DB)
        prefs.setAutoRangeDb(clamped)
        policy.setRangeDb(clamped)
        if (glideJob?.isActive != true) {
            policy.currentOffsets().copyInto(appliedAutoOffsets)
        }
        saveActiveDeviceEffects()
        recomputeTuning()
        publishState()
    }

    /** Target choice for the live layer. */
    fun setAutoTarget(target: AutoEqTarget) {
        prefs.setAutoTarget(target)
        syncPolicyConfig()
        recomputeTuning()
        publishState()
    }

    /** Compare: hold true to hear the track without the auto layers. */
    fun setAutoEqCompare(active: Boolean) {
        if (compareActive == active) return
        compareActive = active
        recomputeTuning(glideMsOverride = AutoEqTuning.COMPARE_SMOOTHING_MS)
        publishState()
    }

    /** Toggles the live song adaptation layer without touching the other layers. */
    fun setSongAdaptationEnabled(enabled: Boolean) {
        if (prefs.songAdaptationEnabled() == enabled) {
            recomputeTuning()
            publishState()
            return
        }
        prefs.setSongAdaptationEnabled(enabled)
        if (!enabled) {
            resetAutoAdaptation()
        } else {
            policy.reset()
            tonalAnalyzer.reset()
            lastTonalVector.fill(0f)
            tonalAvailable = false
            audioFlowing = false
            lastPolicyChangeMs = -1L
            autoEqError = null
            syncPolicyConfig()
        }
        recomputeTuning()
        publishState()
    }

    fun pickAutoEqProfile(profileId: String?) {
        val identity = activeIdentity ?: return
        // Cars have no measured AutoEQ profile: the baseline stays flat.
        if (identity.category.isCar) return
        val key = identity.deviceKey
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
                audioFlowing = false
                policy.reset()
                appliedAutoOffsets.fill(0f)
                lastPolicyChangeMs = -1L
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
        saveActiveDeviceEffects()
        if (!adaptationEnabled()) {
            if (audioFlowing) {
                audioFlowing = false
                publishState()
            }
            return
        }
        if (bypassed) {
            publishState()
            return
        }
        if (tonalDisabled || tickerDisabled) {
            publishState()
            return
        }
        val tap = try {
            activeTapProvider()
        } catch (t: Throwable) {
            tonalDisabled = true
            autoEqError = t.message ?: "tap unavailable"
            report("tonal_tap", t)
            publishState()
            return
        } ?: run {
            if (audioFlowing) {
                audioFlowing = false
                publishState()
            }
            return
        }
        // The player providers must run on the main thread (controlDispatcher);
        // a failure disables the ticker but keeps runtime state refreshing.
        val playing = try {
            isPlayingProvider()
        } catch (t: Throwable) {
            tickerDisabled = true
            autoEqError = t.message ?: "player state unavailable"
            tickerJob?.cancel()
            report("engine_controller", t)
            publishState()
            return
        }
        if (!playing) {
            // Pause or a silent player: report NO_AUDIO instead of returning
            // without a trace, so the screen says why nothing is changing.
            if (audioFlowing || lastActivityReason() != AutoEqReason.NO_AUDIO) {
                audioFlowing = false
                publishState()
            }
            return
        }
        val levels = try {
            tap.readLevels(levelsScratch)
        } catch (t: Throwable) {
            tonalDisabled = true
            autoEqError = t.message ?: "tap read failed"
            report("tonal_tap", t)
            publishState()
            return
        }
        if (!levels) {
            audioFlowing = false
            publishState()
            return
        }
        try {
            processAnalysisWindow(levelsScratch, TICK_SECONDS, paused = false)
        } catch (t: Throwable) {
            tonalDisabled = true
            autoEqError = t.message ?: "analysis failed"
            report("tonal_learner", t)
            publishState()
        }
    }

    private fun lastActivityReason(): AutoEqReason = _state.value.autoEqActivity.reason

    /** Control-side handling of one 2-second analysis window. */
    internal fun processAnalysisWindow(
        levelsDb: FloatArray,
        dtSeconds: Float = TICK_SECONDS,
        paused: Boolean = false,
    ) {
        if (bypassed) {
            audioFlowing = false
            publishState()
            return
        }
        if (!adaptationEnabled()) {
            audioFlowing = false
            publishState()
            return
        }
        val accepted = tonalAnalyzer.update(levelsDb, dtSeconds, paused)
        if (!accepted) {
            audioFlowing = false
            publishState()
            return
        }
        audioFlowing = true
        autoEqError = null
        tonalAnalyzer.copyTonalVector(lastTonalVector)
        tonalAvailable = true

        // Style uses metadata first; a centroid match needs the live tonal
        // vector, so resolve again once the first window is in.
        currentStyle = resolveStyleForTrack(lastTonalVector)
        syncPolicyConfig()
        val target = policy.update(lastTonalVector)
        var changed = false
        for (i in 0 until BANDS) {
            if (abs(target[i] - appliedAutoOffsets[i]) > 0.01f) {
                changed = true
                break
            }
        }
        if (changed) {
            val now = clockMs()
            lastPolicyChangeMs = now
            currentModel?.onAutomaticEqChange(now)
            glideAutoOffsets(target)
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

    private fun recomputeTuning(glideMsOverride: Int? = null) {
        val autoOn = prefs.autoEqEnabled() && !compareActive
        val learnedEnabled = prefs.learnedTasteEnabled() && !compareActive
        val songEnabled = prefs.songAdaptationEnabled() && prefs.autoEqEnabled() && !compareActive
        val model = currentModel
        val learned = if (model != null) {
            model.predictOffsets(learnerTonalInput15())
        } else {
            LearnedOffsets(false, FloatArray(EqGrid15.BANDS), 0, 0f, 0)
        }
        lastLearnedState = LearnedTasteState(
            active = learnedEnabled && learned.active,
            adjustmentCount = model?.adjustmentCount ?: 0,
            confidence = model?.confidence ?: 0f,
        )
        var songActive = false
        for (i in 0 until BANDS) {
            if (abs(appliedAutoOffsets[i]) >= 0.01f) {
                songActive = true
                break
            }
        }
        eqState = eqState.copy(
            headphone = HeadphoneCorrectionLayer(
                profileId = autoMatch.profileId,
                profileName = autoMatch.profileName,
                enabled = autoOn,
                bands = baselineBands,
            ),
            song = SongAdaptationLayer(
                enabled = songEnabled,
                strengthPercent = prefs.autoStrength(),
                offsetsDb = EqGrid15.interpolateFrom10(appliedAutoOffsets).toList(),
                active = songActive,
            ),
            learned = LearnedTasteLayer(
                enabled = learnedEnabled,
                offsetsDb = learned.offsetsDb.toList(),
                active = learned.active,
                confidence = model?.confidence ?: 0f,
                adjustmentCount = model?.adjustmentCount ?: 0,
            ),
        )
        val effective = EqComposer.compose(eqState)
        _effectiveEq.value = effective
        val applier = tuningApplier ?: return
        if (tuningDisabled) return
        val glideMs = glideMsOverride ?: AutoEqTuning.SMOOTHING_MS
        try {
            applier(effective.enabled, effective.curve, eqState.balance.coerceIn(-1f, 1f), glideMs)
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
        if (identity.category.isCar) {
            baselineProfile = null
            baselineBands = emptyList()
            autoMatch = AutoEqMatchState(noMeasuredProfile = true)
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
            autoRangeDb = prefs.autoRangeDb(),
            autoTarget = prefs.autoTarget(),
            autoCategory = activeAutoCategory(),
            autoEqActivity = buildActivity(),
            learnedTasteEnabled = prefs.learnedTasteEnabled(),
            autoEqBaselineBands = if (prefs.autoEqEnabled() && autoMatch.applied) baselineBands else emptyList(),
            effectiveEq = _effectiveEq.value,
        )
    }

    /** Builds the observable "why is nothing changing?" snapshot. */
    private fun buildActivity(): AutoEqActivity {
        val targetChoice = prefs.autoTarget()
        val style = currentStyle
        val category = activeAutoCategory()
        val targetDb = AutoEqTargets.targetDb(category, targetChoice, style.style, style.confidence)
        val raw = if (tonalAnalyzer.available) policy.rawOffsets() else FloatArray(BANDS)
        val finals = policy.currentOffsets()
        val pending = policy.pendingWindows()
        val audio = audioFlowing || tonalAnalyzer.available
        val bitPerfectBypass = pcmState.bitPerfect ||
            bypassReason?.contains("bit-perfect", ignoreCase = true) == true
        val errorText = autoEqError
        val reason = when {
            !adaptationEnabled() -> AutoEqReason.OFF
            bypassed -> if (bitPerfectBypass) AutoEqReason.BYPASSED_BIT_PERFECT else AutoEqReason.BYPASSED_PASSTHROUGH
            errorText != null || tonalDisabled || tickerDisabled || tuningDisabled -> AutoEqReason.ERROR
            !audio -> AutoEqReason.NO_AUDIO
            !tonalAnalyzer.available || tonalAnalyzer.windowCount < AutoEqTuning.CONSECUTIVE_WINDOWS -> AutoEqReason.WARMING_UP
            policy.withinDeadband() -> {
                if (policy.maxPendingWindows() > 0) AutoEqReason.WARMING_UP else AutoEqReason.WITHIN_DEADBAND
            }
            else -> AutoEqReason.ACTIVE
        }
        val elapsed = if (lastPolicyChangeMs < 0L) -1L else (clockMs() - lastPolicyChangeMs).coerceAtLeast(0L)
        return AutoEqActivity(
            reason = reason,
            smoothedTonalDb = if (tonalAnalyzer.available) lastTonalVector.toList() else List(BANDS) { 0f },
            targetDb = targetDb.toList(),
            rawOffsetsDb = raw.toList(),
            finalOffsetsDb = finals.toList(),
            consecutiveWindowsOverThreshold = policy.maxPendingWindows(),
            pendingWindows = pending.toList(),
            timeSinceLastChangeMs = elapsed,
            style = if (style.confidence >= AutoEqTuning.MIN_STYLE_CONFIDENCE) style.style else AutoEqStyle.NEUTRAL,
            styleConfidence = style.confidence,
            targetChoice = targetChoice,
            category = category,
            intensityPercent = prefs.autoStrength(),
            rangeDb = prefs.autoRangeDb(),
            compareActive = compareActive,
            detail = when (reason) {
                AutoEqReason.BYPASSED_BIT_PERFECT, AutoEqReason.BYPASSED_PASSTHROUGH -> bypassReason
                AutoEqReason.ERROR -> errorText ?: "engine error"
                else -> null
            },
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
