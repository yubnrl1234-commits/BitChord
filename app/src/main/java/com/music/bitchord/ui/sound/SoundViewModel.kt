package com.music.bitchord.ui.sound

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.music.bitchord.playback.EqualizerPreset
import com.music.bitchord.playback.dsp.CrossfeedPreset
import com.music.bitchord.playback.dsp.WarmthModel
import com.music.bitchord.playback.engine.AutoEqProfileSummary
import com.music.bitchord.playback.engine.AutoEqTarget
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns all Sound screen logic: collects backend flows, merges optimistic slider
 * values, debounces writes (~100 ms), applies/undoes profile batches and
 * imports impulse responses off the main thread.
 */
class SoundViewModel(
    private val backend: SoundBackend,
    private val irRepository: SoundIrRepository,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private enum class SliderKey {
        CROSSFEED_CUTOFF,
        CROSSFEED_LEVEL,
        CONVOLVER_MIX,
        WARMTH_DRIVE,
        WARMTH_TONE,
        WARMTH_MIX,
        SUB_HARMONIC_LEVEL,
        TRANSIENT_ATTACK,
        TRANSIENT_SUSTAIN,
        LOUDNESS_COMP_STRENGTH,
        LOUDNESS_COMP_REFERENCE,
    }

    private val _pending = MutableStateFlow<Map<SliderKey, Float>>(emptyMap())
    private val _pendingAutoStrength = MutableStateFlow<Float?>(null)
    private val _pendingAutoRange = MutableStateFlow<Float?>(null)
    private val _pendingBands = MutableStateFlow<List<Float>?>(null)
    private val _profiles = MutableStateFlow<List<AutoEqProfileSummary>>(emptyList())
    private val _permissionGranted = MutableStateFlow(backend.hasBluetoothPermission())
    private val _irInfo = MutableStateFlow<SoundIrInfo?>(null)
    private val _irError = MutableStateFlow<IrImportError?>(null)
    private val _irImporting = MutableStateFlow(false)
    private val _undo = MutableStateFlow<SoundUndo?>(null)

    private val sliderJobs = mutableMapOf<SliderKey, Job>()
    private var autoStrengthJob: Job? = null
    private var autoRangeJob: Job? = null
    private var bandsJob: Job? = null
    private var undoSeq = 0L

    private val effectiveControls: StateFlow<SoundControls> = combine(
        backend.controls,
        _pending,
        _pendingBands,
    ) { controls, pending, bands ->
        var merged = controls.withPending(pending)
        if (bands != null) {
            merged = merged.copy(
                equalizerBands = bands,
                equalizerPreset = EqualizerPreset.matching(bands),
            )
        }
        merged
    }.stateIn(viewModelScope, SharingStarted.Eagerly, backend.controls.value)

    private val effectiveEngine = combine(backend.engineState, _pendingAutoStrength, _pendingAutoRange) { engine, auto, range ->
        var out = engine
        if (auto != null) out = out.copy(autoStrengthPercent = auto)
        if (range != null) out = out.copy(autoRangeDb = range)
        out
    }.stateIn(viewModelScope, SharingStarted.Eagerly, backend.engineState.value)

    private data class RuntimePart(
        val engine: com.music.bitchord.playback.engine.AudioEngineState,
        val dsp: com.music.bitchord.playback.dsp.DspStatus,
        val stream: SoundStreamInfo,
    )

    private data class SettingsPart(
        val controls: SoundControls,
        val profiles: List<AutoEqProfileSummary>,
        val irInfo: SoundIrInfo?,
    )

    private data class MiscPart(
        val irError: IrImportError?,
        val irImporting: Boolean,
        val permissionGranted: Boolean,
        val undo: SoundUndo?,
    )

    private val runtimePart = combine(effectiveEngine, backend.dspStatus, backend.streamInfo) { engine, dsp, stream ->
        RuntimePart(engine, dsp, stream)
    }
    private val settingsPart = combine(effectiveControls, _profiles, _irInfo) { controls, profiles, irInfo ->
        SettingsPart(controls, profiles, irInfo)
    }
    private val miscPart = combine(_irError, _irImporting, _permissionGranted, _undo) { error, importing, permission, undo ->
        MiscPart(error, importing, permission, undo)
    }

    val state: StateFlow<SoundUiState> = combine(runtimePart, settingsPart, miscPart) { runtime, settings, misc ->
        buildUiState(
            engine = runtime.engine,
            dsp = runtime.dsp,
            stream = runtime.stream,
            controls = settings.controls,
            profiles = settings.profiles,
            irInfo = settings.irInfo,
            irError = misc.irError,
            irImporting = misc.irImporting,
            permissionGranted = misc.permissionGranted,
            undo = misc.undo,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        buildUiState(
            engine = effectiveEngine.value,
            dsp = backend.dspStatus.value,
            stream = backend.streamInfo.value,
            controls = effectiveControls.value,
            profiles = _profiles.value,
            irInfo = _irInfo.value,
            irError = _irError.value,
            irImporting = _irImporting.value,
            permissionGranted = _permissionGranted.value,
            undo = _undo.value,
        ),
    )

    init {
        refreshProfiles()
        viewModelScope.launch {
            backend.engineState.map { it.activeDevice?.deviceKey }.distinctUntilChanged().collect {
                refreshProfiles()
            }
        }
        viewModelScope.launch {
            backend.engineState
                .map { it.autoEqMatch?.profileId to it.autoEqMatch?.profileName }
                .distinctUntilChanged()
                .collect {
                    if (_profiles.value.isEmpty() || it.first != null) refreshProfiles()
                }
        }
        viewModelScope.launch {
            backend.controls.map { it.convolverIrPath }.distinctUntilChanged().collect { path ->
                if (path.isBlank()) {
                    _irInfo.value = null
                } else {
                    _irInfo.value = withContext(ioDispatcher) { irRepository.info(path) }
                }
            }
        }
    }

    fun onIntent(intent: SoundIntent) {
        when (intent) {
            is SoundIntent.ApplyProfile -> applyProfile(intent.profile)
            SoundIntent.UndoProfile -> undoProfile()
            SoundIntent.DismissUndo -> _undo.value = null

            is SoundIntent.SetAutoEqEnabled -> backend.setAutoEqEnabled(intent.enabled)
            is SoundIntent.SetAutoStrength -> setAutoStrengthDebounced(intent.percent)
            is SoundIntent.SetAutoRangeDb -> setAutoRangeDebounced(intent.db)
            is SoundIntent.SetAutoTarget -> backend.setAutoTarget(intent.target)
            is SoundIntent.SetAutoEqCompare -> backend.setAutoEqCompare(intent.active)
            is SoundIntent.SetLearnedTasteEnabled -> backend.setLearnedTasteEnabled(intent.enabled)
            SoundIntent.ResetLearnedTaste -> {
                backend.engineState.value.activeDevice?.deviceKey?.let(backend::resetDeviceProfile)
            }
            SoundIntent.RefreshProfiles -> refreshProfiles()
            is SoundIntent.PickAutoEqProfile -> backend.pickAutoEqProfile(intent.profileId)
            is SoundIntent.BluetoothPermissionResult -> _permissionGranted.value = intent.granted
            SoundIntent.RefreshBluetoothPermission -> _permissionGranted.value = backend.hasBluetoothPermission()

            is SoundIntent.SetEqualizerEnabled -> backend.setEqualizerEnabled(intent.enabled)
            is SoundIntent.SetEqualizerMode -> backend.setEqualizerMode(intent.mode)
            is SoundIntent.SetEqualizerFocused -> backend.setEqualizerFocused(intent.focused)
            is SoundIntent.SetEqualizerTone -> backend.setEqualizerTone(intent.x, intent.y)
            is SoundIntent.SetEqualizerBands -> setEqualizerBandsDebounced(intent.bands)
            SoundIntent.ResetEqualizerBands -> resetEqualizerBands()

            is SoundIntent.SetSpaceMode -> setSpaceMode(intent.mode)
            is SoundIntent.SetCrossfeedPreset -> setCrossfeedPreset(intent.preset)
            is SoundIntent.SetCrossfeedCutoff -> setCrossfeedCutoffDebounced(intent.hz)
            is SoundIntent.SetCrossfeedLevel -> setCrossfeedLevelDebounced(intent.db)
            is SoundIntent.ImportImpulseResponse -> importImpulseResponse(intent.uri)
            SoundIntent.RemoveImpulseResponse -> removeImpulseResponse()
            SoundIntent.DismissIrError -> _irError.value = null
            is SoundIntent.SetConvolverMix -> setSliderDebounced(SliderKey.CONVOLVER_MIX, intent.percent.coerceIn(0f, 100f)) {
                backend.setConvolverMix(it)
            }

            is SoundIntent.SetWarmth -> setWarmth(intent.choice)
            is SoundIntent.SetWarmthDrive -> setSliderDebounced(SliderKey.WARMTH_DRIVE, intent.percent.coerceIn(0f, 100f)) {
                backend.setWarmthDrive(it)
            }
            is SoundIntent.SetWarmthTone -> setSliderDebounced(SliderKey.WARMTH_TONE, intent.percent.coerceIn(0f, 100f)) {
                backend.setWarmthTone(it)
            }
            is SoundIntent.SetWarmthMix -> setSliderDebounced(SliderKey.WARMTH_MIX, intent.percent.coerceIn(0f, 100f)) {
                backend.setWarmthMix(it)
            }
            is SoundIntent.SetSubHarmonicEnabled -> backend.setSubHarmonicEnabled(intent.enabled)
            is SoundIntent.SetSubHarmonicLevel -> setSliderDebounced(SliderKey.SUB_HARMONIC_LEVEL, intent.percent.coerceIn(0f, 100f)) {
                backend.setSubHarmonicLevel(it)
            }
            is SoundIntent.SetTransientEnabled -> backend.setTransientEnabled(intent.enabled)
            is SoundIntent.SetTransientAttack -> setSliderDebounced(SliderKey.TRANSIENT_ATTACK, intent.percent.coerceIn(-100f, 100f)) {
                backend.setTransientAttack(it)
            }
            is SoundIntent.SetTransientSustain -> setSliderDebounced(SliderKey.TRANSIENT_SUSTAIN, intent.percent.coerceIn(-100f, 100f)) {
                backend.setTransientSustain(it)
            }

            is SoundIntent.SetLoudnessCompEnabled -> backend.setLoudnessCompEnabled(intent.enabled)
            is SoundIntent.SetLoudnessCompStrength -> setSliderDebounced(SliderKey.LOUDNESS_COMP_STRENGTH, intent.percent.coerceIn(0f, 100f)) {
                backend.setLoudnessCompStrength(it)
            }
            is SoundIntent.SetLoudnessCompReference -> setSliderDebounced(SliderKey.LOUDNESS_COMP_REFERENCE, intent.percent.coerceIn(0f, 100f)) {
                backend.setLoudnessCompReference(it)
            }
        }
    }

    // ---- Profiles ----------------------------------------------------------

    private fun applyProfile(profile: SoundProfile) {
        val values = SoundProfiles.valuesFor(profile) ?: return
        val previous = effectiveControls.value
        cancelSliderWrites()
        _undo.value = SoundUndo(++undoSeq, profile, previous)
        writeProfileValues(values)
    }

    private fun undoProfile() {
        val undo = _undo.value ?: return
        cancelSliderWrites()
        _undo.value = null
        writeProfileValues(SoundProfiles.fromControls(undo.previous))
    }

    private fun writeProfileValues(values: SoundProfileValues) {
        backend.setWarmthEnabled(values.warmthEnabled)
        backend.setWarmthModel(values.warmthModel)
        backend.setWarmthDrive(values.warmthDrive)
        backend.setWarmthMix(values.warmthMix)
        backend.setSubHarmonicEnabled(values.subHarmonicEnabled)
        backend.setSubHarmonicLevel(values.subHarmonicLevel)
        backend.setTransientEnabled(values.transientEnabled)
        backend.setTransientAttack(values.transientAttack)
        backend.setTransientSustain(values.transientSustain)
        backend.setLoudnessCompEnabled(values.loudnessCompEnabled)
        backend.setLoudnessCompStrength(values.loudnessCompStrength)
    }

    private fun cancelSliderWrites() {
        sliderJobs.values.forEach { it.cancel() }
        sliderJobs.clear()
        autoStrengthJob?.cancel()
        autoStrengthJob = null
        autoRangeJob?.cancel()
        autoRangeJob = null
        _pending.value = emptyMap()
        _pendingAutoStrength.value = null
        _pendingAutoRange.value = null
    }

    // ---- Debounced sliders -------------------------------------------------

    private fun setAutoRangeDebounced(db: Float) {
        val value = db.coerceIn(com.music.bitchord.playback.engine.AutoEqTuning.MIN_RANGE_DB, com.music.bitchord.playback.engine.AutoEqTuning.MAX_RANGE_DB)
        _pendingAutoRange.value = value
        autoRangeJob?.cancel()
        autoRangeJob = viewModelScope.launch {
            delay(debounceMs)
            backend.setAutoRangeDb(value)
            withTimeoutOrNull(SETTLE_WAIT_MS) {
                backend.engineState.first { abs(it.autoRangeDb - value) < 0.05f }
            }
            _pendingAutoRange.value = null
        }
    }

    private fun setAutoStrengthDebounced(percent: Float) {
        val value = percent.coerceIn(0f, 100f)
        _pendingAutoStrength.value = value
        autoStrengthJob?.cancel()
        autoStrengthJob = viewModelScope.launch {
            delay(debounceMs)
            backend.setAutoStrength(value)
            withTimeoutOrNull(SETTLE_WAIT_MS) {
                backend.engineState.first { abs(it.autoStrengthPercent - value) < 0.5f }
            }
            _pendingAutoStrength.value = null
        }
    }

    private fun setSliderDebounced(key: SliderKey, value: Float, apply: (Float) -> Unit) {
        _pending.update { it + (key to value) }
        sliderJobs[key]?.cancel()
        sliderJobs[key] = viewModelScope.launch {
            delay(debounceMs)
            apply(value)
            withTimeoutOrNull(SETTLE_WAIT_MS) {
                backend.controls.first { controls -> sliderMatches(key, controls, value) }
            }
            _pending.update { it - key }
        }
    }

    private fun setEqualizerBandsDebounced(bands: List<Float>) {
        val clamped = bands.map { it.coerceIn(-EQ_MAX_DB, EQ_MAX_DB) }
        _pendingBands.value = clamped
        bandsJob?.cancel()
        bandsJob = viewModelScope.launch {
            delay(debounceMs)
            backend.setEqualizerBands(clamped)
            withTimeoutOrNull(SETTLE_WAIT_MS) {
                backend.controls.first { c ->
                    c.equalizerBands.size == clamped.size &&
                        c.equalizerBands.indices.all { abs(c.equalizerBands[it] - clamped[it]) < 0.05f }
                }
            }
            _pendingBands.value = null
        }
    }

    private fun resetEqualizerBands() {
        bandsJob?.cancel()
        bandsJob = null
        _pendingBands.value = null
        backend.setEqualizerPreset(EqualizerPreset.FLAT)
    }

    private fun sliderMatches(key: SliderKey, controls: SoundControls, value: Float): Boolean {
        val actual = when (key) {
            SliderKey.CROSSFEED_CUTOFF -> controls.crossfeedCutoffHz
            SliderKey.CROSSFEED_LEVEL -> controls.crossfeedLevelDb
            SliderKey.CONVOLVER_MIX -> controls.convolverMix
            SliderKey.WARMTH_DRIVE -> controls.warmthDrive
            SliderKey.WARMTH_TONE -> controls.warmthTone
            SliderKey.WARMTH_MIX -> controls.warmthMix
            SliderKey.SUB_HARMONIC_LEVEL -> controls.subHarmonicLevel
            SliderKey.TRANSIENT_ATTACK -> controls.transientAttack
            SliderKey.TRANSIENT_SUSTAIN -> controls.transientSustain
            SliderKey.LOUDNESS_COMP_STRENGTH -> controls.loudnessCompStrength
            SliderKey.LOUDNESS_COMP_REFERENCE -> controls.loudnessCompReference
        }
        return abs(actual - value) < 0.5f
    }

    private fun SoundControls.withPending(pending: Map<SliderKey, Float>): SoundControls {
        if (pending.isEmpty()) return this
        var c = this
        pending[SliderKey.CROSSFEED_CUTOFF]?.let { c = c.copy(crossfeedCutoffHz = it) }
        pending[SliderKey.CROSSFEED_LEVEL]?.let { c = c.copy(crossfeedLevelDb = it) }
        pending[SliderKey.CONVOLVER_MIX]?.let { c = c.copy(convolverMix = it) }
        pending[SliderKey.WARMTH_DRIVE]?.let { c = c.copy(warmthDrive = it) }
        pending[SliderKey.WARMTH_TONE]?.let { c = c.copy(warmthTone = it) }
        pending[SliderKey.WARMTH_MIX]?.let { c = c.copy(warmthMix = it) }
        pending[SliderKey.SUB_HARMONIC_LEVEL]?.let { c = c.copy(subHarmonicLevel = it) }
        pending[SliderKey.TRANSIENT_ATTACK]?.let { c = c.copy(transientAttack = it) }
        pending[SliderKey.TRANSIENT_SUSTAIN]?.let { c = c.copy(transientSustain = it) }
        pending[SliderKey.LOUDNESS_COMP_STRENGTH]?.let { c = c.copy(loudnessCompStrength = it) }
        pending[SliderKey.LOUDNESS_COMP_REFERENCE]?.let { c = c.copy(loudnessCompReference = it) }
        return c
    }

    // ---- Space -------------------------------------------------------------

    private fun setSpaceMode(mode: SoundSpaceMode) {
        when (mode) {
            SoundSpaceMode.OFF -> {
                backend.setCrossfeedEnabled(false)
                backend.setSpatialAudio(false)
                backend.setConvolverEnabled(false)
            }
            SoundSpaceMode.CROSSFEED -> {
                backend.setSpatialAudio(false)
                backend.setConvolverEnabled(false)
                backend.setCrossfeedEnabled(true)
                val preset = effectiveControls.value.crossfeedPreset
                if (preset == CrossfeedPreset.OFF) backend.setCrossfeedPreset(CrossfeedPreset.DEFAULT)
            }
            SoundSpaceMode.WIDEN -> {
                backend.setCrossfeedEnabled(false)
                backend.setCrossfeedPreset(CrossfeedPreset.OFF)
                backend.setConvolverEnabled(false)
                backend.setSpatialAudio(true)
            }
            SoundSpaceMode.ROOM -> {
                backend.setCrossfeedEnabled(false)
                backend.setCrossfeedPreset(CrossfeedPreset.OFF)
                backend.setSpatialAudio(false)
                backend.setConvolverEnabled(true)
            }
        }
    }

    private fun setCrossfeedPreset(preset: CrossfeedPreset) {
        if (preset == CrossfeedPreset.OFF) {
            backend.setCrossfeedPreset(CrossfeedPreset.OFF)
            backend.setCrossfeedEnabled(false)
            return
        }
        backend.setSpatialAudio(false)
        backend.setConvolverEnabled(false)
        backend.setCrossfeedEnabled(true)
        backend.setCrossfeedPreset(preset)
    }

    private fun setCrossfeedCutoffDebounced(hz: Float) {
        backend.setCrossfeedPreset(CrossfeedPreset.CUSTOM)
        backend.setCrossfeedEnabled(true)
        val value = hz.coerceIn(300f, 2000f)
        setSliderDebounced(SliderKey.CROSSFEED_CUTOFF, value) { backend.setCrossfeedCutoffHz(it) }
    }

    private fun setCrossfeedLevelDebounced(db: Float) {
        backend.setCrossfeedPreset(CrossfeedPreset.CUSTOM)
        backend.setCrossfeedEnabled(true)
        val value = db.coerceIn(1f, 15f)
        setSliderDebounced(SliderKey.CROSSFEED_LEVEL, value) { backend.setCrossfeedLevelDb(it) }
    }

    private fun importImpulseResponse(uri: String) {
        if (_irImporting.value) return
        _irImporting.value = true
        _irError.value = null
        viewModelScope.launch {
            val outcome = withContext(ioDispatcher) { irRepository.import(uri) }
            when (outcome) {
                is IrImportOutcome.Success -> {
                    _irInfo.value = outcome.info
                    backend.setSpatialAudio(false)
                    backend.setCrossfeedEnabled(false)
                    backend.setCrossfeedPreset(CrossfeedPreset.OFF)
                    backend.setConvolverIrPath(outcome.path)
                    backend.setConvolverEnabled(true)
                }
                is IrImportOutcome.Error -> _irError.value = outcome.reason
            }
            _irImporting.value = false
        }
    }

    private fun removeImpulseResponse() {
        val path = effectiveControls.value.convolverIrPath
        _irError.value = null
        viewModelScope.launch {
            if (path.isNotBlank()) {
                withContext(ioDispatcher) { irRepository.delete(path) }
            }
            _irInfo.value = null
            backend.setConvolverIrPath("")
            backend.setConvolverEnabled(true)
        }
    }

    // ---- Character ---------------------------------------------------------

    private fun setWarmth(choice: SoundWarmthChoice) {
        when (choice) {
            SoundWarmthChoice.OFF -> backend.setWarmthEnabled(false)
            SoundWarmthChoice.TUBE -> {
                backend.setWarmthModel(WarmthModel.TUBE)
                backend.setWarmthEnabled(true)
                if (effectiveControls.value.warmthDrive <= 0f) backend.setWarmthDrive(DEFAULT_WARMTH_DRIVE)
            }
            SoundWarmthChoice.TAPE -> {
                backend.setWarmthModel(WarmthModel.TAPE)
                backend.setWarmthEnabled(true)
                if (effectiveControls.value.warmthDrive <= 0f) backend.setWarmthDrive(DEFAULT_WARMTH_DRIVE)
            }
        }
    }

    private fun refreshProfiles() {
        _profiles.value = backend.listDeviceProfiles()
    }

    private fun buildUiState(
        engine: com.music.bitchord.playback.engine.AudioEngineState,
        dsp: com.music.bitchord.playback.dsp.DspStatus,
        stream: SoundStreamInfo,
        controls: SoundControls,
        profiles: List<AutoEqProfileSummary>,
        irInfo: SoundIrInfo?,
        irError: IrImportError?,
        irImporting: Boolean,
        permissionGranted: Boolean,
        undo: SoundUndo?,
    ): SoundUiState {
        val stageUnsupported = listOf("spatial_widener", "crossfeed", "convolver").any {
            dsp.stage(it)?.bypassReason == "unsupported format"
        }
        return SoundUiState(
            engine = engine,
            dsp = dsp,
            controls = controls,
            profiles = profiles,
            selectedProfile = SoundProfiles.match(controls),
            spaceMode = controls.spaceMode,
            bypassMode = bypassModeFor(engine, dsp),
            spaceUnavailable = stream.spaceUnavailable || stageUnsupported,
            spaceUnavailableAtmos = stream.dolbyAtmos,
            subBassRouteLimited = dsp.stages.isNotEmpty() && !dsp.subBassRouteHint,
            bluetoothPermissionGranted = permissionGranted,
            bluetoothPermissionCard = needsBluetoothPermissionCard(engine, permissionGranted),
            irInfo = if (controls.convolverIrPath.isNotBlank()) irInfo else null,
            irError = irError,
            irImporting = irImporting,
            undo = undo,
        )
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 100L
        private const val SETTLE_WAIT_MS = 250L
        private const val EQ_MAX_DB = 12f
        private const val DEFAULT_WARMTH_DRIVE = 25f

        fun factory(context: Context): ViewModelProvider.Factory {
            val app = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SoundViewModel(AndroidSoundBackend(app), AndroidSoundIrRepository(app)) as T
            }
        }
    }
}
