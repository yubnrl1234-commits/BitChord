package com.music.bitchord.playback.engine

import com.music.bitchord.playback.dsp.CrossfeedPreset

/**
 * Per-device snapshot of the sound controls a car may want different from
 * the user's global defaults: widener, crossfeed, room/convolver, and the
 * live Auto-EQ settings. Loudness normalisation is deliberately not part of
 * this profile and is left exactly where the user set it.
 *
 * The profile is stored per deviceKey, never as the global default. The
 * global AppSettings values are snapshotted separately and restored when a
 * non-car device has no profile of its own.
 */
data class DeviceEffectProfile(
    val spatialAudio: Boolean = false,
    val crossfeedEnabled: Boolean = false,
    val crossfeedPreset: CrossfeedPreset = CrossfeedPreset.OFF,
    val convolverEnabled: Boolean = false,
    val autoEqEnabled: Boolean = false,
    val autoStrengthPercent: Float = AutoEqTuning.DEFAULT_INTENSITY_PERCENT,
    val autoRangeDb: Float = AutoEqTuning.DEFAULT_RANGE_DB,
)

/** Defaults a car gets the first time it becomes the active output, and the fail-safe codec. */
object DeviceEffectProfiles {
    private const val VERSION = "1"

    /**
     * Conservative car defaults: no widener, no crossfeed, no room/convolver;
     * Auto-EQ on at a lower intensity and a 2 dB range cap.
     */
    fun carDefaults(): DeviceEffectProfile = DeviceEffectProfile(
        spatialAudio = false,
        crossfeedEnabled = false,
        crossfeedPreset = CrossfeedPreset.OFF,
        convolverEnabled = false,
        autoEqEnabled = true,
        autoStrengthPercent = AutoEqTuning.CAR_DEFAULT_INTENSITY_PERCENT,
        autoRangeDb = AutoEqTuning.CAR_DEFAULT_RANGE_DB,
    )

    /** Clamps values into their valid ranges and replaces non-finite numbers with defaults. */
    fun sanitize(profile: DeviceEffectProfile): DeviceEffectProfile = profile.copy(
        autoStrengthPercent = if (profile.autoStrengthPercent.isFinite()) {
            profile.autoStrengthPercent.coerceIn(0f, 100f)
        } else {
            AutoEqTuning.DEFAULT_INTENSITY_PERCENT
        },
        autoRangeDb = if (profile.autoRangeDb.isFinite()) {
            profile.autoRangeDb.coerceIn(AutoEqTuning.MIN_RANGE_DB, AutoEqTuning.MAX_RANGE_DB)
        } else {
            AutoEqTuning.DEFAULT_RANGE_DB
        },
        crossfeedPreset = profile.crossfeedPreset,
    )

    /** Stable text form stored in preferences. */
    fun serialize(profile: DeviceEffectProfile): String {
        val clean = sanitize(profile)
        return listOf(
            VERSION,
            bool(clean.spatialAudio),
            bool(clean.crossfeedEnabled),
            clean.crossfeedPreset.name,
            bool(clean.convolverEnabled),
            bool(clean.autoEqEnabled),
            clean.autoStrengthPercent.toString(),
            clean.autoRangeDb.toString(),
        ).joinToString(SEPARATOR)
    }

    /** Parses a stored profile. Returns null for empty or malformed text; never throws. */
    fun parse(raw: String?): DeviceEffectProfile? {
        if (raw.isNullOrBlank()) return null
        return try {
            val parts = raw.split(SEPARATOR)
            if (parts.size != 8 || parts[0] != VERSION) return null
            val spatial = parseBool(parts[1]) ?: return null
            val crossfeed = parseBool(parts[2]) ?: return null
            val preset = CrossfeedPreset.entries.firstOrNull { it.name == parts[3] } ?: return null
            val convolver = parseBool(parts[4]) ?: return null
            val autoEq = parseBool(parts[5]) ?: return null
            val strength = parts[6].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
            val range = parts[7].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
            sanitize(
                DeviceEffectProfile(
                    spatialAudio = spatial,
                    crossfeedEnabled = crossfeed,
                    crossfeedPreset = preset,
                    convolverEnabled = convolver,
                    autoEqEnabled = autoEq,
                    autoStrengthPercent = strength,
                    autoRangeDb = range,
                ),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private const val SEPARATOR = ";"

    private fun bool(value: Boolean): String = if (value) "1" else "0"

    private fun parseBool(token: String): Boolean? = when (token) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }
}
