package com.music.bitchord.ui.sound

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.EqualizerMode
import com.music.bitchord.playback.EqualizerPreset
import com.music.bitchord.playback.dsp.CrossfeedPreset
import com.music.bitchord.playback.dsp.DspStatus
import com.music.bitchord.playback.dsp.WarmthModel
import com.music.bitchord.playback.engine.AudioEngineBus
import com.music.bitchord.playback.engine.AudioEngineState
import com.music.bitchord.playback.engine.AutoEqProfileSummary
import com.music.bitchord.playback.engine.AutoEqTarget
import com.music.bitchord.playback.dsp.DspStatusBus
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Narrow backend contract the Sound screen depends on; fakeable in unit tests. */
interface SoundBackend {
    val engineState: StateFlow<AudioEngineState>
    val dspStatus: StateFlow<DspStatus>
    val streamInfo: StateFlow<SoundStreamInfo>
    val controls: StateFlow<SoundControls>

    fun hasBluetoothPermission(): Boolean

    // Engine intents
    fun setAutoEqEnabled(enabled: Boolean)
    fun setAutoStrength(percent: Float)
    fun setAutoRangeDb(db: Float) {}
    fun setAutoTarget(target: AutoEqTarget) {}
    fun setAutoEqCompare(active: Boolean) {}
    fun pickAutoEqProfile(profileId: String?)
    fun setLearnedTasteEnabled(enabled: Boolean)
    fun resetDeviceProfile(deviceKey: String)
    fun listDeviceProfiles(): List<AutoEqProfileSummary>

    // DSP / EQ settings
    fun setSpatialAudio(value: Boolean)
    fun setCrossfeedEnabled(value: Boolean)
    fun setCrossfeedPreset(value: CrossfeedPreset)
    fun setCrossfeedCutoffHz(value: Float)
    fun setCrossfeedLevelDb(value: Float)
    fun setConvolverEnabled(value: Boolean)
    fun setConvolverIrPath(value: String)
    fun setConvolverMix(value: Float)
    fun setWarmthEnabled(value: Boolean)
    fun setWarmthModel(value: WarmthModel)
    fun setWarmthDrive(value: Float)
    fun setWarmthTone(value: Float)
    fun setWarmthMix(value: Float)
    fun setSubHarmonicEnabled(value: Boolean)
    fun setSubHarmonicLevel(value: Float)
    fun setTransientEnabled(value: Boolean)
    fun setTransientAttack(value: Float)
    fun setTransientSustain(value: Float)
    fun setLoudnessCompEnabled(value: Boolean)
    fun setLoudnessCompStrength(value: Float)
    fun setLoudnessCompReference(value: Float)
    fun setEqualizerEnabled(value: Boolean)
    fun setEqualizerMode(value: EqualizerMode)
    fun setEqualizerTone(x: Int, y: Int)
    fun setEqualizerFocused(value: Boolean)
    fun setEqualizerBands(values: List<Float>)
    fun setEqualizerPreset(preset: EqualizerPreset)
}

/** Impulse-response import lives behind this so tests can simulate the content resolver. */
interface SoundIrRepository {
    suspend fun import(uri: String): IrImportOutcome
    suspend fun info(path: String): SoundIrInfo?
    suspend fun delete(path: String)
}

/** Production backend: AppSettings, AudioEngineBus, DspStatusBus and the permission check. */
class AndroidSoundBackend(context: Context) : SoundBackend {
    private val app = context.applicationContext
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            com.music.bitchord.crash.CrashReporter.nonFatal("sound_screen", error)
        },
    )
    private val _controls = MutableStateFlow(readControls())

    override val engineState: StateFlow<AudioEngineState> = AudioEngineBus.state
    override val dspStatus: StateFlow<DspStatus> = DspStatusBus.status
    override val streamInfo: StateFlow<SoundStreamInfo> = NerdStats.current
        .map { snapshot ->
            SoundStreamInfo(
                multichannel = (snapshot?.channels ?: 2) > 2,
                dolbyAtmos = snapshot?.isDolbyAtmos == true,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, SoundStreamInfo())
    override val controls: StateFlow<SoundControls> = _controls.asStateFlow()

    init {
        watch(AppSettings.spatialAudio) { copy(spatialAudio = it) }
        watch(AppSettings.crossfeedEnabled) { copy(crossfeedEnabled = it) }
        watch(AppSettings.crossfeedPreset) { copy(crossfeedPreset = it) }
        watch(AppSettings.crossfeedCutoffHz) { copy(crossfeedCutoffHz = it) }
        watch(AppSettings.crossfeedLevelDb) { copy(crossfeedLevelDb = it) }
        watch(AppSettings.convolverEnabled) { copy(convolverEnabled = it) }
        watch(AppSettings.convolverIrPath) { copy(convolverIrPath = it) }
        watch(AppSettings.convolverMix) { copy(convolverMix = it) }
        watch(AppSettings.warmthEnabled) { copy(warmthEnabled = it) }
        watch(AppSettings.warmthModel) { copy(warmthModel = it) }
        watch(AppSettings.warmthDrive) { copy(warmthDrive = it) }
        watch(AppSettings.warmthTone) { copy(warmthTone = it) }
        watch(AppSettings.warmthMix) { copy(warmthMix = it) }
        watch(AppSettings.subHarmonicEnabled) { copy(subHarmonicEnabled = it) }
        watch(AppSettings.subHarmonicLevel) { copy(subHarmonicLevel = it) }
        watch(AppSettings.transientEnabled) { copy(transientEnabled = it) }
        watch(AppSettings.transientAttack) { copy(transientAttack = it) }
        watch(AppSettings.transientSustain) { copy(transientSustain = it) }
        watch(AppSettings.loudnessCompEnabled) { copy(loudnessCompEnabled = it) }
        watch(AppSettings.loudnessCompStrength) { copy(loudnessCompStrength = it) }
        watch(AppSettings.loudnessCompReference) { copy(loudnessCompReference = it) }
        watch(AppSettings.equalizerEnabled) { copy(equalizerEnabled = it) }
        watch(AppSettings.equalizerMode) { copy(equalizerMode = it) }
        watch(AppSettings.equalizerToneX) { copy(equalizerToneX = it) }
        watch(AppSettings.equalizerToneY) { copy(equalizerToneY = it) }
        watch(AppSettings.equalizerFocused) { copy(equalizerFocused = it) }
        watch(AppSettings.equalizerBalance) { copy(equalizerBalance = it) }
        watch(AppSettings.equalizerBands) { copy(equalizerBands = it) }
        watch(AppSettings.equalizerPreset) { copy(equalizerPreset = it) }
    }

    private fun <T> watch(flow: Flow<T>, apply: SoundControls.(T) -> SoundControls) {
        scope.launch {
            flow.collect { value -> _controls.update { it.apply(value) } }
        }
    }

    private fun readControls(): SoundControls = SoundControls(
        spatialAudio = AppSettings.spatialAudio.value,
        crossfeedEnabled = AppSettings.crossfeedEnabled.value,
        crossfeedPreset = AppSettings.crossfeedPreset.value,
        crossfeedCutoffHz = AppSettings.crossfeedCutoffHz.value,
        crossfeedLevelDb = AppSettings.crossfeedLevelDb.value,
        convolverEnabled = AppSettings.convolverEnabled.value,
        convolverIrPath = AppSettings.convolverIrPath.value,
        convolverMix = AppSettings.convolverMix.value,
        warmthEnabled = AppSettings.warmthEnabled.value,
        warmthModel = AppSettings.warmthModel.value,
        warmthDrive = AppSettings.warmthDrive.value,
        warmthTone = AppSettings.warmthTone.value,
        warmthMix = AppSettings.warmthMix.value,
        subHarmonicEnabled = AppSettings.subHarmonicEnabled.value,
        subHarmonicLevel = AppSettings.subHarmonicLevel.value,
        transientEnabled = AppSettings.transientEnabled.value,
        transientAttack = AppSettings.transientAttack.value,
        transientSustain = AppSettings.transientSustain.value,
        loudnessCompEnabled = AppSettings.loudnessCompEnabled.value,
        loudnessCompStrength = AppSettings.loudnessCompStrength.value,
        loudnessCompReference = AppSettings.loudnessCompReference.value,
        equalizerEnabled = AppSettings.equalizerEnabled.value,
        equalizerMode = AppSettings.equalizerMode.value,
        equalizerToneX = AppSettings.equalizerToneX.value,
        equalizerToneY = AppSettings.equalizerToneY.value,
        equalizerFocused = AppSettings.equalizerFocused.value,
        equalizerBalance = AppSettings.equalizerBalance.value,
        equalizerBands = AppSettings.equalizerBands.value,
        equalizerPreset = AppSettings.equalizerPreset.value,
    )

    override fun hasBluetoothPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun setAutoEqEnabled(enabled: Boolean) = AudioEngineBus.setAutoEqEnabled(enabled)
    override fun setAutoStrength(percent: Float) = AudioEngineBus.setAutoStrength(percent)
    override fun setAutoRangeDb(db: Float) = AudioEngineBus.setAutoRangeDb(db)
    override fun setAutoTarget(target: AutoEqTarget) = AudioEngineBus.setAutoTarget(target)
    override fun setAutoEqCompare(active: Boolean) = AudioEngineBus.setAutoEqCompare(active)
    override fun pickAutoEqProfile(profileId: String?) = AudioEngineBus.pickAutoEqProfile(profileId)
    override fun setLearnedTasteEnabled(enabled: Boolean) = AudioEngineBus.setLearnedTasteEnabled(enabled)
    override fun resetDeviceProfile(deviceKey: String) = AudioEngineBus.resetDeviceProfile(deviceKey)
    override fun listDeviceProfiles(): List<AutoEqProfileSummary> = AudioEngineBus.listDeviceProfiles()

    override fun setSpatialAudio(value: Boolean) {
        AppSettings.setSpatialAudio(value)
        AudioEngineBus.onEffectsChanged()
    }
    override fun setCrossfeedEnabled(value: Boolean) {
        AppSettings.setCrossfeedEnabled(value)
        AudioEngineBus.onEffectsChanged()
    }
    override fun setCrossfeedPreset(value: CrossfeedPreset) {
        AppSettings.setCrossfeedPreset(value)
        AudioEngineBus.onEffectsChanged()
    }
    override fun setCrossfeedCutoffHz(value: Float) = AppSettings.setCrossfeedCutoffHz(value)
    override fun setCrossfeedLevelDb(value: Float) = AppSettings.setCrossfeedLevelDb(value)
    override fun setConvolverEnabled(value: Boolean) {
        AppSettings.setConvolverEnabled(value)
        AudioEngineBus.onEffectsChanged()
    }
    override fun setConvolverIrPath(value: String) = AppSettings.setConvolverIrPath(value)
    override fun setConvolverMix(value: Float) = AppSettings.setConvolverMix(value)
    override fun setWarmthEnabled(value: Boolean) = AppSettings.setWarmthEnabled(value)
    override fun setWarmthModel(value: WarmthModel) = AppSettings.setWarmthModel(value)
    override fun setWarmthDrive(value: Float) = AppSettings.setWarmthDrive(value)
    override fun setWarmthTone(value: Float) = AppSettings.setWarmthTone(value)
    override fun setWarmthMix(value: Float) = AppSettings.setWarmthMix(value)
    override fun setSubHarmonicEnabled(value: Boolean) = AppSettings.setSubHarmonicEnabled(value)
    override fun setSubHarmonicLevel(value: Float) = AppSettings.setSubHarmonicLevel(value)
    override fun setTransientEnabled(value: Boolean) = AppSettings.setTransientEnabled(value)
    override fun setTransientAttack(value: Float) = AppSettings.setTransientAttack(value)
    override fun setTransientSustain(value: Float) = AppSettings.setTransientSustain(value)
    override fun setLoudnessCompEnabled(value: Boolean) = AppSettings.setLoudnessCompEnabled(value)
    override fun setLoudnessCompStrength(value: Float) = AppSettings.setLoudnessCompStrength(value)
    override fun setLoudnessCompReference(value: Float) = AppSettings.setLoudnessCompReference(value)
    override fun setEqualizerEnabled(value: Boolean) = AppSettings.setEqualizerEnabled(value)
    override fun setEqualizerMode(value: EqualizerMode) = AppSettings.setEqualizerMode(value)
    override fun setEqualizerTone(x: Int, y: Int) = AppSettings.setEqualizerTone(x, y)
    override fun setEqualizerFocused(value: Boolean) = AppSettings.setEqualizerFocused(value)
    override fun setEqualizerBands(values: List<Float>) = AppSettings.setEqualizerBands(values)
    override fun setEqualizerPreset(preset: EqualizerPreset) = AppSettings.setEqualizerPreset(preset)
}

/** Copies picked documents into `filesDir/impulse_responses`; only the stored path is kept. */
class AndroidSoundIrRepository(context: Context) : SoundIrRepository {
    private val app = context.applicationContext
    private val store = ImpulseResponseStore(File(app.filesDir, IMPULSE_RESPONSE_DIR))

    override suspend fun import(uri: String): IrImportOutcome = withContext(Dispatchers.IO) {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull()
            ?: return@withContext IrImportOutcome.Error(IrImportError.UNSUPPORTED_FORMAT)
        val name = displayName(parsed)
            ?: parsed.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "impulse_response.wav"
        store.import(open = { app.contentResolver.openInputStream(parsed) }, displayName = name)
    }

    override suspend fun info(path: String): SoundIrInfo? = withContext(Dispatchers.IO) {
        store.infoFor(path)
    }

    override suspend fun delete(path: String) {
        withContext(Dispatchers.IO) { store.delete(path) }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    companion object {
        const val IMPULSE_RESPONSE_DIR = "impulse_responses"
    }
}
