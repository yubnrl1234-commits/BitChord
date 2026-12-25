package com.music.bitchord.playback.dsp

/**
 * Immutable DSP snapshot swapped into both players' chains by
 * PlaybackService.applyDspSettings(). Every new stage is OFF by default.
 *
 * Ranges and defaults live next to each setting so the future UI and the
 * persisted AppSettings keys cannot drift apart.
 */
enum class CrossfeedPreset(
    val label: String,
    val cutoffHz: Float,
    val levelDb: Float,
) {
    OFF("Off", 700f, 4.5f),
    DEFAULT("Default", 700f, 4.5f),
    CHU_MOY("Chu Moy", 700f, 6f),
    JAN_MEIER("Jan Meier", 650f, 9.5f),
    CUSTOM("Custom", 700f, 4.5f),
}

/** BS2B-style crossfeed. Presets verified against the published libbs2b values. */
data class CrossfeedSettings(
    val enabled: Boolean = false,
    val preset: CrossfeedPreset = CrossfeedPreset.OFF,
    val cutoffHz: Float = DEFAULT_CUTOFF_HZ,
    val levelDb: Float = DEFAULT_LEVEL_DB,
) {
    val effectiveCutoffHz: Float
        get() = if (preset == CrossfeedPreset.CUSTOM) cutoffHz.coerceIn(MIN_CUTOFF_HZ, MAX_CUTOFF_HZ) else preset.cutoffHz

    val effectiveLevelDb: Float
        get() = if (preset == CrossfeedPreset.CUSTOM) levelDb.coerceIn(MIN_LEVEL_DB, MAX_LEVEL_DB) else preset.levelDb

    val isActive: Boolean
        get() = enabled && preset != CrossfeedPreset.OFF

    companion object {
        const val MIN_CUTOFF_HZ = 300f
        const val MAX_CUTOFF_HZ = 2000f
        const val DEFAULT_CUTOFF_HZ = 700f
        const val MIN_LEVEL_DB = 1f
        const val MAX_LEVEL_DB = 15f
        const val DEFAULT_LEVEL_DB = 4.5f
    }
}

/**
 * Relative equal-loudness compensation. Absolute SPL is unknowable without a
 * calibrated microphone/SPL meter, so this compares the current playback level
 * (music stream volume x player volume) against a user-set reference level.
 */
data class LoudnessCompensationSettings(
    val enabled: Boolean = false,
    val strengthPercent: Float = 0f,
    val referenceLevelPercent: Float = DEFAULT_REFERENCE_PERCENT,
    val maxBassDb: Float = MAX_BASS_DB,
    val maxTrebleDb: Float = MAX_TREBLE_DB,
) {
    val normalizedStrength: Float
        get() = if (enabled) (strengthPercent.coerceIn(0f, 100f) / 100f) else 0f

    val normalizedReference: Float
        get() = (referenceLevelPercent.coerceIn(0f, 100f) / 100f)

    val isActive: Boolean
        get() = enabled && normalizedStrength > 0f

    companion object {
        const val MIN_STRENGTH_PERCENT = 0f
        const val MAX_STRENGTH_PERCENT = 100f
        const val DEFAULT_STRENGTH_PERCENT = 0f
        const val MIN_REFERENCE_PERCENT = 0f
        const val MAX_REFERENCE_PERCENT = 100f
        const val DEFAULT_REFERENCE_PERCENT = 70f
        const val MAX_BASS_DB = 10f
        const val MAX_TREBLE_DB = 6f
    }
}

/** Transient designer: positive attack/sustain boost, negative softens. */
data class TransientDesignerSettings(
    val enabled: Boolean = false,
    val attackPercent: Float = 0f,
    val sustainPercent: Float = 0f,
) {
    val normalizedAttack: Float get() = (attackPercent.coerceIn(-100f, 100f) / 100f)
    val normalizedSustain: Float get() = (sustainPercent.coerceIn(-100f, 100f) / 100f)
    val isActive: Boolean
        get() = enabled && (normalizedAttack != 0f || normalizedSustain != 0f)

    companion object {
        const val MIN_PERCENT = -100f
        const val MAX_PERCENT = 100f
        const val DEFAULT_ATTACK_PERCENT = 0f
        const val DEFAULT_SUSTAIN_PERCENT = 0f
        const val MAX_BOOST_LINEAR = 4.0f
        const val MAX_CUT_LINEAR = 0.25f
    }
}

/** Octave-down synthesis from the low band (mono sum, ~40-120 Hz). */
data class SubHarmonicSettings(
    val enabled: Boolean = false,
    val levelPercent: Float = DEFAULT_LEVEL_PERCENT,
) {
    val normalizedLevel: Float get() = (levelPercent.coerceIn(0f, 100f) / 100f)
    val isActive: Boolean get() = enabled && normalizedLevel > 0f

    companion object {
        const val MIN_LEVEL_PERCENT = 0f
        const val MAX_LEVEL_PERCENT = 100f
        const val DEFAULT_LEVEL_PERCENT = 35f
        /** Hard cap on the wet mix so sub-harmonics cannot dominate the mix. */
        const val MAX_MIX = 0.5f
    }
}

enum class WarmthModel(val label: String) {
    TUBE("Tube"),
    TAPE("Tape"),
}

/** Analog warmth: Tube or Tape saturation with oversampling and dry/wet mix. */
data class AnalogWarmthSettings(
    val enabled: Boolean = false,
    val model: WarmthModel = WarmthModel.TUBE,
    val drivePercent: Float = 0f,
    val tonePercent: Float = DEFAULT_TONE_PERCENT,
    val mixPercent: Float = DEFAULT_MIX_PERCENT,
) {
    val normalizedDrive: Float get() = (drivePercent.coerceIn(0f, 100f) / 100f)
    val normalizedTone: Float get() = (tonePercent.coerceIn(0f, 100f) / 100f)
    val normalizedMix: Float get() = (mixPercent.coerceIn(0f, 100f) / 100f)
    val isActive: Boolean
        get() = enabled && normalizedDrive > 0f && normalizedMix > 0f

    companion object {
        const val MIN_DRIVE_PERCENT = 0f
        const val MAX_DRIVE_PERCENT = 100f
        const val DEFAULT_DRIVE_PERCENT = 0f
        const val MIN_TONE_PERCENT = 0f
        const val MAX_TONE_PERCENT = 100f
        const val DEFAULT_TONE_PERCENT = 50f
        const val MIN_MIX_PERCENT = 0f
        const val MAX_MIX_PERCENT = 100f
        const val DEFAULT_MIX_PERCENT = 100f
    }
}

/**
 * User-supplied impulse-response convolution: a WAV IR loader and a native
 * partitioned-FFT convolver. OFF by default. Only user-supplied WAV IRs are
 * supported; no HRIR dataset is bundled, so there is no binaural HRIR mode.
 */
data class ConvolverSettings(
    val enabled: Boolean = false,
    /** Absolute path to a user-supplied WAV impulse response, or blank. */
    val irPath: String = "",
    val mixPercent: Float = DEFAULT_MIX_PERCENT,
    /** False caps the IR at 1 s; true opts in to the 2 s maximum. */
    val allowLongIr: Boolean = false,
) {
    val normalizedMix: Float get() = mixPercent.coerceIn(0f, 100f) / 100f
    val isActive: Boolean get() = enabled && irPath.isNotBlank() && normalizedMix > 0f

    companion object {
        const val MIN_MIX_PERCENT = 0f
        const val MAX_MIX_PERCENT = 100f
        const val DEFAULT_MIX_PERCENT = 100f
    }
}

/** One immutable snapshot for the whole chain. */
data class DspSettings(
    val crossfeed: CrossfeedSettings = CrossfeedSettings(),
    val loudnessCompensation: LoudnessCompensationSettings = LoudnessCompensationSettings(),
    val transientDesigner: TransientDesignerSettings = TransientDesignerSettings(),
    val subHarmonic: SubHarmonicSettings = SubHarmonicSettings(),
    val analogWarmth: AnalogWarmthSettings = AnalogWarmthSettings(),
    val convolver: ConvolverSettings = ConvolverSettings(),
    /** Existing stereo widener; mutually exclusive with crossfeed. */
    val widenerEnabled: Boolean = false,
    /** True in bit-perfect / compressed passthrough modes; all stages bypass. */
    val bypassAll: Boolean = false,
    /** True for Dolby Atmos: stereo-only stages bypass, non-stereo stages may run. */
    val bypassStereoOnly: Boolean = false,
) {
    val hasActiveEffect: Boolean
        get() = !bypassAll && (
            (!bypassStereoOnly && crossfeed.isActive) ||
                loudnessCompensation.isActive ||
                (!bypassStereoOnly && transientDesigner.isActive) ||
                (!bypassStereoOnly && subHarmonic.isActive) ||
                (!bypassStereoOnly && analogWarmth.isActive) ||
                (!bypassStereoOnly && convolver.isActive) ||
                (!bypassStereoOnly && widenerEnabled)
            )

    companion object {
        val DEFAULT = DspSettings()
    }
}

/** Computes the relative loudness shelf gains from the current level inputs. */
object LoudnessCompensationMath {
    /**
     * Approximates the ISO 226 equal-loudness difference between the current
     * playback level and [referenceLevel] as shelving gains. This is a relative
     * approximation: absolute SPL depends on the transducer and is unknowable.
     */
    fun shelfGains(
        musicStreamVolume: Float,
        playerVolume: Float,
        settings: LoudnessCompensationSettings,
    ): ShelfGains {
        if (!settings.isActive) return ShelfGains(0f, 0f)
        val level = (musicStreamVolume.coerceIn(0f, 1f) * playerVolume.coerceIn(0f, 1f))
        val reference = settings.normalizedReference
        if (reference <= 0f) return ShelfGains(0f, 0f)
        val shortfall = ((reference - level) / reference).coerceIn(0f, 1f)
        val strength = settings.normalizedStrength
        // Bass rises faster than treble as level falls, matching ISO 226's
        // low-frequency divergence; the caps keep the curve musical.
        val bass = (settings.maxBassDb.coerceAtMost(LoudnessCompensationSettings.MAX_BASS_DB) *
            strength * shortfall).coerceIn(0f, LoudnessCompensationSettings.MAX_BASS_DB)
        val treble = (settings.maxTrebleDb.coerceAtMost(LoudnessCompensationSettings.MAX_TREBLE_DB) *
            strength * shortfall * shortfall).coerceIn(0f, LoudnessCompensationSettings.MAX_TREBLE_DB)
        return ShelfGains(bass, treble)
    }

    data class ShelfGains(val bassDb: Float, val trebleDb: Float)
}
