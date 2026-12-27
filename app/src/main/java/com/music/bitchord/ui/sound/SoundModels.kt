package com.music.bitchord.ui.sound

import com.music.bitchord.data.settings.EqualizerMode
import com.music.bitchord.playback.EqGrid15
import com.music.bitchord.playback.EqualizerPreset
import com.music.bitchord.playback.dsp.AnalogWarmthSettings
import com.music.bitchord.playback.dsp.ConvolverSettings
import com.music.bitchord.playback.dsp.CrossfeedPreset
import com.music.bitchord.playback.dsp.CrossfeedSettings
import com.music.bitchord.playback.dsp.DspStatus
import com.music.bitchord.playback.dsp.LoudnessCompensationSettings
import com.music.bitchord.playback.dsp.SubHarmonicSettings
import com.music.bitchord.playback.dsp.TransientDesignerSettings
import com.music.bitchord.playback.dsp.WarmthModel
import com.music.bitchord.playback.engine.AudioEngineState
import com.music.bitchord.playback.engine.AutoEqProfileSummary
import com.music.bitchord.playback.engine.AutoEqTarget
import com.music.bitchord.playback.engine.DeviceCategory
import kotlin.math.abs

/** The four mutually exclusive choices of the Space picker. */
enum class SoundSpaceMode { OFF, CROSSFEED, WIDEN, ROOM }

/** The three-state Warmth picker: Off, Tube or Tape. */
enum class SoundWarmthChoice { OFF, TUBE, TAPE }

/** Chain-wide bypass modes that hide every effect control. */
enum class SoundBypassMode { BIT_PERFECT, PASSTHROUGH }

/** Preset sound profiles; [CUSTOM] is derived, never applied from the table. */
enum class SoundProfile { FLAT, WARM, BASS, VOCAL, CUSTOM }

/** What is actually playing, as far as Space availability is concerned. */
data class SoundStreamInfo(
    val multichannel: Boolean = false,
    val dolbyAtmos: Boolean = false,
) {
    val spaceUnavailable: Boolean get() = multichannel || dolbyAtmos
}

/** Snapshot of every AppSettings value the Sound screen observes. */
data class SoundControls(
    // Space
    val spatialAudio: Boolean = false,
    val crossfeedEnabled: Boolean = false,
    val crossfeedPreset: CrossfeedPreset = CrossfeedPreset.OFF,
    val crossfeedCutoffHz: Float = CrossfeedSettings.DEFAULT_CUTOFF_HZ,
    val crossfeedLevelDb: Float = CrossfeedSettings.DEFAULT_LEVEL_DB,
    val convolverEnabled: Boolean = false,
    val convolverIrPath: String = "",
    val convolverMix: Float = ConvolverSettings.DEFAULT_MIX_PERCENT,
    // Character
    val warmthEnabled: Boolean = false,
    val warmthModel: WarmthModel = WarmthModel.TUBE,
    val warmthDrive: Float = AnalogWarmthSettings.DEFAULT_DRIVE_PERCENT,
    val warmthTone: Float = AnalogWarmthSettings.DEFAULT_TONE_PERCENT,
    val warmthMix: Float = AnalogWarmthSettings.DEFAULT_MIX_PERCENT,
    val subHarmonicEnabled: Boolean = false,
    val subHarmonicLevel: Float = SubHarmonicSettings.DEFAULT_LEVEL_PERCENT,
    val transientEnabled: Boolean = false,
    val transientAttack: Float = TransientDesignerSettings.DEFAULT_ATTACK_PERCENT,
    val transientSustain: Float = TransientDesignerSettings.DEFAULT_SUSTAIN_PERCENT,
    // Loudness
    val loudnessCompEnabled: Boolean = false,
    val loudnessCompStrength: Float = LoudnessCompensationSettings.DEFAULT_STRENGTH_PERCENT,
    val loudnessCompReference: Float = LoudnessCompensationSettings.DEFAULT_REFERENCE_PERCENT,
    // Equalizer (reused from EqualizerScreen)
    val equalizerEnabled: Boolean = false,
    val equalizerMode: EqualizerMode = EqualizerMode.DYNAMIC,
    val equalizerToneX: Int = 0,
    val equalizerToneY: Int = 0,
    val equalizerFocused: Boolean = false,
    val equalizerBalance: Float = 0f,
    val equalizerBands: List<Float> = List(EqGrid15.BANDS) { 0f },
    val equalizerPreset: EqualizerPreset = EqualizerPreset.FLAT,
)

val SoundControls.warmthChoice: SoundWarmthChoice
    get() = when {
        !warmthEnabled -> SoundWarmthChoice.OFF
        warmthModel == WarmthModel.TAPE -> SoundWarmthChoice.TAPE
        else -> SoundWarmthChoice.TUBE
    }

/**
 * Space mode derived from the persisted controls. The four modes are kept
 * mutually exclusive by the ViewModel, so this is a direct read.
 */
val SoundControls.spaceMode: SoundSpaceMode
    get() = when {
        crossfeedEnabled && crossfeedPreset != CrossfeedPreset.OFF -> SoundSpaceMode.CROSSFEED
        convolverEnabled -> SoundSpaceMode.ROOM
        spatialAudio -> SoundSpaceMode.WIDEN
        else -> SoundSpaceMode.OFF
    }

/** The covered controls of a sound profile. All values stay at or below half of each range. */
data class SoundProfileValues(
    val warmthEnabled: Boolean,
    val warmthModel: WarmthModel,
    val warmthDrive: Float,
    val warmthMix: Float,
    val subHarmonicEnabled: Boolean,
    val subHarmonicLevel: Float,
    val transientEnabled: Boolean,
    val transientAttack: Float,
    val transientSustain: Float,
    val loudnessCompEnabled: Boolean,
    val loudnessCompStrength: Float,
)

/**
 * The single data table behind the Flat / Warm / Bass / Vocal chips.
 *
 * Every number is deliberately conservative: no value exceeds half of its
 * control's maximum. Tone is not covered by profiles; it stays wherever the
 * listener left it.
 */
object SoundProfiles {
    val table: Map<SoundProfile, SoundProfileValues> = mapOf(
        SoundProfile.FLAT to SoundProfileValues(
            warmthEnabled = false,
            warmthModel = WarmthModel.TUBE,
            warmthDrive = 0f,
            warmthMix = 50f,
            subHarmonicEnabled = false,
            subHarmonicLevel = 0f,
            transientEnabled = false,
            transientAttack = 0f,
            transientSustain = 0f,
            loudnessCompEnabled = false,
            loudnessCompStrength = 0f,
        ),
        SoundProfile.WARM to SoundProfileValues(
            warmthEnabled = true,
            warmthModel = WarmthModel.TUBE,
            warmthDrive = 30f,
            warmthMix = 40f,
            subHarmonicEnabled = false,
            subHarmonicLevel = 0f,
            transientEnabled = false,
            transientAttack = 0f,
            transientSustain = 0f,
            loudnessCompEnabled = false,
            loudnessCompStrength = 0f,
        ),
        SoundProfile.BASS to SoundProfileValues(
            warmthEnabled = false,
            warmthModel = WarmthModel.TUBE,
            warmthDrive = 0f,
            warmthMix = 50f,
            subHarmonicEnabled = true,
            subHarmonicLevel = 40f,
            transientEnabled = true,
            transientAttack = 20f,
            transientSustain = 0f,
            loudnessCompEnabled = true,
            loudnessCompStrength = 30f,
        ),
        SoundProfile.VOCAL to SoundProfileValues(
            warmthEnabled = true,
            warmthModel = WarmthModel.TAPE,
            warmthDrive = 15f,
            warmthMix = 20f,
            subHarmonicEnabled = false,
            subHarmonicLevel = 0f,
            transientEnabled = true,
            transientAttack = 30f,
            transientSustain = 15f,
            loudnessCompEnabled = false,
            loudnessCompStrength = 0f,
        ),
    )

    fun valuesFor(profile: SoundProfile): SoundProfileValues? = table[profile]

    fun fromControls(controls: SoundControls): SoundProfileValues = SoundProfileValues(
        warmthEnabled = controls.warmthEnabled,
        warmthModel = controls.warmthModel,
        warmthDrive = controls.warmthDrive,
        warmthMix = controls.warmthMix,
        subHarmonicEnabled = controls.subHarmonicEnabled,
        subHarmonicLevel = controls.subHarmonicLevel,
        transientEnabled = controls.transientEnabled,
        transientAttack = controls.transientAttack,
        transientSustain = controls.transientSustain,
        loudnessCompEnabled = controls.loudnessCompEnabled,
        loudnessCompStrength = controls.loudnessCompStrength,
    )

    /** The matching built-in profile, or [SoundProfile.CUSTOM] once any covered control differs. */
    fun match(controls: SoundControls): SoundProfile {
        val actual = fromControls(controls)
        return table.entries.firstOrNull { (_, wanted) -> matches(actual, wanted) }?.key ?: SoundProfile.CUSTOM
    }

    private fun matches(actual: SoundProfileValues, wanted: SoundProfileValues): Boolean {
        if (actual.warmthEnabled != wanted.warmthEnabled) return false
        if (actual.warmthEnabled && (
                actual.warmthModel != wanted.warmthModel ||
                    !near(actual.warmthDrive, wanted.warmthDrive) ||
                    !near(actual.warmthMix, wanted.warmthMix)
                )
        ) {
            return false
        }
        if (actual.subHarmonicEnabled != wanted.subHarmonicEnabled) return false
        if (actual.subHarmonicEnabled && !near(actual.subHarmonicLevel, wanted.subHarmonicLevel)) return false
        if (actual.transientEnabled != wanted.transientEnabled) return false
        if (actual.transientEnabled && (
                !near(actual.transientAttack, wanted.transientAttack) ||
                    !near(actual.transientSustain, wanted.transientSustain)
                )
        ) {
            return false
        }
        if (actual.loudnessCompEnabled != wanted.loudnessCompEnabled) return false
        if (actual.loudnessCompEnabled && !near(actual.loudnessCompStrength, wanted.loudnessCompStrength)) return false
        return true
    }

    private fun near(a: Float, b: Float): Boolean = abs(a - b) < 0.05f
}

/** Reported details of the stored impulse response. */
data class SoundIrInfo(
    val fileName: String,
    val durationSeconds: Float,
)

enum class IrImportError { TOO_LONG, UNSUPPORTED_FORMAT, IO }

sealed interface IrImportOutcome {
    data class Success(val path: String, val info: SoundIrInfo) : IrImportOutcome
    data class Error(val reason: IrImportError) : IrImportOutcome
}

/** Snackbar undo payload for a profile application. */
data class SoundUndo(
    val id: Long,
    val profile: SoundProfile,
    val previous: SoundControls,
)

/** Everything the stateless Sound screen renders. */
data class SoundUiState(
    val engine: AudioEngineState = AudioEngineState(),
    val dsp: DspStatus = DspStatus(),
    val controls: SoundControls = SoundControls(),
    val profiles: List<AutoEqProfileSummary> = emptyList(),
    val selectedProfile: SoundProfile = SoundProfile.FLAT,
    val spaceMode: SoundSpaceMode = SoundSpaceMode.OFF,
    val bypassMode: SoundBypassMode? = null,
    val spaceUnavailable: Boolean = false,
    val spaceUnavailableAtmos: Boolean = false,
    val subBassRouteLimited: Boolean = false,
    val bluetoothPermissionGranted: Boolean = true,
    val bluetoothPermissionCard: Boolean = false,
    val irInfo: SoundIrInfo? = null,
    val irError: IrImportError? = null,
    val irImporting: Boolean = false,
    val undo: SoundUndo? = null,
) {
    val isBypassed: Boolean get() = bypassMode != null
}

/** Chain-wide bypass mode from DspStatus first, with engine status as a fallback. */
fun bypassModeFor(engine: AudioEngineState, dsp: DspStatus): SoundBypassMode? = when {
    dsp.bypassReason == "bit-perfect" -> SoundBypassMode.BIT_PERFECT
    dsp.bypassReason == "passthrough" -> SoundBypassMode.PASSTHROUGH
    engine.engineBypassReason?.contains("bit-perfect", ignoreCase = true) == true -> SoundBypassMode.BIT_PERFECT
    engine.engineBypassReason?.contains("passthrough", ignoreCase = true) == true -> SoundBypassMode.PASSTHROUGH
    engine.pcm.bitPerfect -> SoundBypassMode.BIT_PERFECT
    engine.pcm.dspBypassed -> if (engine.pcm.bypassReason?.contains("passthrough", ignoreCase = true) == true) {
        SoundBypassMode.PASSTHROUGH
    } else {
        SoundBypassMode.BIT_PERFECT
    }
    else -> null
}

/** True when the output device is Bluetooth and the runtime permission is missing. */
fun needsBluetoothPermissionCard(engine: AudioEngineState, permissionGranted: Boolean): Boolean =
    !permissionGranted && when (engine.activeDevice?.category) {
        DeviceCategory.BLUETOOTH, DeviceCategory.CAR_BLUETOOTH -> true
        else -> false
    }

/** User intents; the UI only sends these and renders state. */
sealed interface SoundIntent {
    data class ApplyProfile(val profile: SoundProfile) : SoundIntent
    data object UndoProfile : SoundIntent
    data object DismissUndo : SoundIntent

    data class SetAutoEqEnabled(val enabled: Boolean) : SoundIntent
    data class SetAutoStrength(val percent: Float) : SoundIntent
    data class SetAutoRangeDb(val db: Float) : SoundIntent
    data class SetAutoTarget(val target: AutoEqTarget) : SoundIntent
    data class SetAutoEqCompare(val active: Boolean) : SoundIntent
    data class SetLearnedTasteEnabled(val enabled: Boolean) : SoundIntent
    data object ResetLearnedTaste : SoundIntent
    data object RefreshProfiles : SoundIntent
    data class PickAutoEqProfile(val profileId: String?) : SoundIntent
    data class BluetoothPermissionResult(val granted: Boolean) : SoundIntent
    data object RefreshBluetoothPermission : SoundIntent

    data class SetEqualizerEnabled(val enabled: Boolean) : SoundIntent
    data class SetEqualizerMode(val mode: EqualizerMode) : SoundIntent
    data class SetEqualizerFocused(val focused: Boolean) : SoundIntent
    data class SetEqualizerTone(val x: Int, val y: Int) : SoundIntent
    data class SetEqualizerBands(val bands: List<Float>) : SoundIntent
    data object ResetEqualizerBands : SoundIntent

    data class SetSpaceMode(val mode: SoundSpaceMode) : SoundIntent
    data class SetCrossfeedPreset(val preset: CrossfeedPreset) : SoundIntent
    data class SetCrossfeedCutoff(val hz: Float) : SoundIntent
    data class SetCrossfeedLevel(val db: Float) : SoundIntent
    data class ImportImpulseResponse(val uri: String) : SoundIntent
    data object RemoveImpulseResponse : SoundIntent
    data object DismissIrError : SoundIntent
    data class SetConvolverMix(val percent: Float) : SoundIntent

    data class SetWarmth(val choice: SoundWarmthChoice) : SoundIntent
    data class SetWarmthDrive(val percent: Float) : SoundIntent
    data class SetWarmthTone(val percent: Float) : SoundIntent
    data class SetWarmthMix(val percent: Float) : SoundIntent
    data class SetSubHarmonicEnabled(val enabled: Boolean) : SoundIntent
    data class SetSubHarmonicLevel(val percent: Float) : SoundIntent
    data class SetTransientEnabled(val enabled: Boolean) : SoundIntent
    data class SetTransientAttack(val percent: Float) : SoundIntent
    data class SetTransientSustain(val percent: Float) : SoundIntent

    data class SetLoudnessCompEnabled(val enabled: Boolean) : SoundIntent
    data class SetLoudnessCompStrength(val percent: Float) : SoundIntent
    data class SetLoudnessCompReference(val percent: Float) : SoundIntent
}
