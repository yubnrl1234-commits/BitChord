package com.music.bitchord.playback.engine

import android.content.Context

/** Result of probing what the output actually opened. */
data class PcmProbeResult(
    val opened: Boolean = false,
    val encoding: String = "not opened",
    val sampleRateHz: Int? = null,
    val isFloat: Boolean = false,
    val bitPerfectActive: Boolean = false,
    val dspBypassed: Boolean = false,
    val bypassReason: String? = null,
)

/** Result of probing spatial availability and current widener/crossfeed state. */
data class SpatialProbeResult(
    val spatializerAvailable: Boolean = false,
    val headTrackerAvailable: Boolean = false,
    val widenerEnabled: Boolean = false,
    val crossfeedEnabled: Boolean = false,
    val crossfeedGain: Float = 0f,
)

data class EngineRuntimeProbes(
    val pcm: PcmProbeResult = PcmProbeResult(),
    val spatial: SpatialProbeResult = SpatialProbeResult(),
)

/** Persisted engine preferences (auto-EQ toggle/strength, manual picks, learner toggle). */
interface EnginePreferenceStore {
    fun manualProfileFor(deviceKey: String): String?
    fun setManualProfile(deviceKey: String, profileId: String?)
    fun autoEqEnabled(): Boolean
    fun setAutoEqEnabled(enabled: Boolean)
    fun autoStrength(): Float
    fun setAutoStrength(percent: Float)
    /** Live Auto-EQ range cap in dB (3 default, up to 6 advanced). */
    fun autoRangeDb(): Float = AutoEqTuning.DEFAULT_RANGE_DB
    fun setAutoRangeDb(db: Float) {}
    /** Live Auto-EQ target choice. */
    fun autoTarget(): AutoEqTarget = AutoEqTarget.NEUTRAL
    fun setAutoTarget(target: AutoEqTarget) {}
    fun learnedTasteEnabled(): Boolean
    fun setLearnedTasteEnabled(enabled: Boolean)
    /** Live song adaptation is its own layer; old stores follow auto-EQ. */
    fun songAdaptationEnabled(): Boolean = autoEqEnabled()
    fun setSongAdaptationEnabled(enabled: Boolean) {
        setAutoEqEnabled(enabled)
    }
    /** True once the listener has switched song adaptation themselves. */
    fun songAdaptationExplicitlySet(): Boolean = false
    /** Stored per-device effect profile text, or null when this device has none. */
    fun deviceEffectProfile(deviceKey: String): String? = null
    fun setDeviceEffectProfile(deviceKey: String, profile: String) {}
    /** Effect settings as they were before a car profile overrode them. */
    fun globalEffectProfile(): String? = null
    fun setGlobalEffectProfile(profile: String) {}
    /** True while the saved global effect values belong to the active car profile. */
    fun carEffectsActive(): Boolean = false
    fun setCarEffectsActive(active: Boolean) {}
}

class SharedPrefsEngineStore(context: Context) : EnginePreferenceStore {
    private val prefs = context.applicationContext
        .getSharedPreferences("audio_engine", Context.MODE_PRIVATE)

    override fun manualProfileFor(deviceKey: String): String? =
        runCatching { prefs.getString("manual_profile_$deviceKey", null) }.getOrNull()

    override fun setManualProfile(deviceKey: String, profileId: String?) {
        val editor = prefs.edit()
        if (profileId == null) editor.remove("manual_profile_$deviceKey")
        else editor.putString("manual_profile_$deviceKey", profileId)
        editor.apply()
    }

    override fun autoEqEnabled(): Boolean =
        runCatching { prefs.getBoolean("auto_eq_enabled", false) }.getOrDefault(false)

    override fun setAutoEqEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("auto_eq_enabled", enabled).apply()
    }

    override fun autoStrength(): Float {
        val def = AutoEqTuning.DEFAULT_INTENSITY_PERCENT
        val stored = runCatching { prefs.getFloat("auto_strength", def) }.getOrDefault(def)
        return if (stored.isFinite()) stored.coerceIn(0f, 100f) else def
    }

    override fun setAutoStrength(percent: Float) {
        prefs.edit().putFloat("auto_strength", percent.coerceIn(0f, 100f)).apply()
    }

    override fun autoRangeDb(): Float {
        val def = AutoEqTuning.DEFAULT_RANGE_DB
        val stored = runCatching { prefs.getFloat("auto_range_db", def) }.getOrDefault(def)
        return if (stored.isFinite()) stored.coerceIn(AutoEqTuning.MIN_RANGE_DB, AutoEqTuning.MAX_RANGE_DB) else def
    }

    override fun setAutoRangeDb(db: Float) {
        prefs.edit().putFloat(
            "auto_range_db",
            db.coerceIn(AutoEqTuning.MIN_RANGE_DB, AutoEqTuning.MAX_RANGE_DB),
        ).apply()
    }

    override fun autoTarget(): AutoEqTarget = runCatching {
        AutoEqTarget.valueOf(prefs.getString("auto_target", AutoEqTarget.NEUTRAL.name) ?: AutoEqTarget.NEUTRAL.name)
    }.getOrDefault(AutoEqTarget.NEUTRAL)

    override fun setAutoTarget(target: AutoEqTarget) {
        prefs.edit().putString("auto_target", target.name).apply()
    }

    override fun learnedTasteEnabled(): Boolean =
        runCatching { prefs.getBoolean("learned_taste_enabled", true) }.getOrDefault(true)

    override fun setLearnedTasteEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("learned_taste_enabled", enabled).apply()
    }

    override fun songAdaptationEnabled(): Boolean = runCatching {
        prefs.getBoolean("song_adaptation_enabled", autoEqEnabled())
    }.getOrDefault(false)

    override fun setSongAdaptationEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("song_adaptation_enabled", enabled).apply()
    }

    override fun songAdaptationExplicitlySet(): Boolean =
        runCatching { prefs.contains("song_adaptation_enabled") }.getOrDefault(false)

    override fun deviceEffectProfile(deviceKey: String): String? =
        runCatching { prefs.getString("device_effects_$deviceKey", null) }.getOrNull()

    override fun setDeviceEffectProfile(deviceKey: String, profile: String) {
        runCatching { prefs.edit().putString("device_effects_$deviceKey", profile).apply() }
    }

    override fun globalEffectProfile(): String? =
        runCatching { prefs.getString("device_effects_global", null) }.getOrNull()

    override fun setGlobalEffectProfile(profile: String) {
        runCatching { prefs.edit().putString("device_effects_global", profile).apply() }
    }

    override fun carEffectsActive(): Boolean =
        runCatching { prefs.getBoolean("device_effects_car_active", false) }.getOrDefault(false)

    override fun setCarEffectsActive(active: Boolean) {
        runCatching { prefs.edit().putBoolean("device_effects_car_active", active).apply() }
    }
}
