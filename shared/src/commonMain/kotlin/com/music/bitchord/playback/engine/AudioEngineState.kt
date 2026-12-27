package com.music.bitchord.playback.engine

import com.music.bitchord.playback.EffectiveEq
import com.music.bitchord.playback.EqBand

/** Active output device as exposed to the engine state. */
data class ActiveDeviceState(
    val displayName: String,
    val deviceKey: String,
    val category: DeviceCategory,
)

/** Current AutoEQ match/selection for the active device. */
data class AutoEqMatchState(
    val profileId: String? = null,
    val profileName: String? = null,
    val confidence: Float = 0f,
    /** True when the listener picked the profile by hand (remembered per deviceKey). */
    val manual: Boolean = false,
    /** True when a profile is currently applied as the device baseline. */
    val applied: Boolean = false,
    /** True for car outputs: no measured profile exists, so the baseline is flat. */
    val noMeasuredProfile: Boolean = false,
)

/** Smoothed live tonal vector and whether a usable measurement exists. */
data class TonalSummaryState(
    val smoothedVectorDb: List<Float> = emptyList(),
    val available: Boolean = false,
)

/** Per-device learner status. */
data class LearnedTasteState(
    val active: Boolean = false,
    val adjustmentCount: Int = 0,
    val confidence: Float = 0f,
)

/**
 * PCM output status derived from what the output actually opened, plus whether
 * DSP/EQ/analysis/learning are bypassed.
 */
data class PcmOutputState(
    val opened: Boolean = false,
    /** "Float32", "PCM16", "unknown" or "not opened". */
    val encoding: String = "not opened",
    val sampleRateHz: Int? = null,
    val isFloat: Boolean = false,
    val is16Bit: Boolean = false,
    val bitPerfect: Boolean = false,
    val dspBypassed: Boolean = false,
    val bypassReason: String? = null,
)

/**
 * Read-only spatial status. No head-tracking processing is performed by the
 * engine; these flags only report platform availability and the current
 * widener/crossfeed state.
 */
data class SpatialState(
    val spatializerAvailable: Boolean = false,
    val headTrackerAvailable: Boolean = false,
    val widenerEnabled: Boolean = false,
    val crossfeedEnabled: Boolean = false,
    val crossfeedGain: Float = 0f,
)

/** Everything the audio engine exposes to the rest of the app. */
data class AudioEngineState(
    val activeDevice: ActiveDeviceState? = null,
    val autoEqMatch: AutoEqMatchState? = null,
    val tonalSummary: TonalSummaryState = TonalSummaryState(),
    val learnedTaste: LearnedTasteState = LearnedTasteState(),
    val pcm: PcmOutputState = PcmOutputState(),
    val spatial: SpatialState = SpatialState(),
    /** Null when active; "bypassed: ..." when a bit-perfect mode or passthrough is active. */
    val engineBypassReason: String? = null,
    val autoEqEnabled: Boolean = true,
    /** Live song adaptation intensity (0..100 %). */
    val autoStrengthPercent: Float = AutoEqTuning.DEFAULT_INTENSITY_PERCENT,
    /** Live song adaptation range cap in dB. */
    val autoRangeDb: Float = AutoEqTuning.DEFAULT_RANGE_DB,
    /** Selected target for the live song layer. */
    val autoTarget: AutoEqTarget = AutoEqTarget.NEUTRAL,
    /** Target family for the active output category (headphones, speaker, car). */
    val autoCategory: AutoEqCategory = AutoEqCategory.HEADPHONES,
    /** Observable "why is nothing changing?" state for live Auto-EQ. */
    val autoEqActivity: AutoEqActivity = AutoEqActivity(),
    val learnedTasteEnabled: Boolean = true,
    /** Read-only AutoEQ baseline bands currently applied to the active device. */
    val autoEqBaselineBands: List<EqBand> = emptyList(),
    /** The composed four-layer equaliser state and curve shown by the EQ screen. */
    val effectiveEq: EffectiveEq = EffectiveEq(),
) {
    val isBypassed: Boolean get() = engineBypassReason != null
}
