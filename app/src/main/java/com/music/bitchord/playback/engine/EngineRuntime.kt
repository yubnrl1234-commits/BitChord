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
    fun learnedTasteEnabled(): Boolean
    fun setLearnedTasteEnabled(enabled: Boolean)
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
        val stored = runCatching { prefs.getFloat("auto_strength", 50f) }.getOrDefault(50f)
        return if (stored.isFinite()) stored.coerceIn(0f, 100f) else 50f
    }

    override fun setAutoStrength(percent: Float) {
        prefs.edit().putFloat("auto_strength", percent.coerceIn(0f, 100f)).apply()
    }

    override fun learnedTasteEnabled(): Boolean =
        runCatching { prefs.getBoolean("learned_taste_enabled", true) }.getOrDefault(true)

    override fun setLearnedTasteEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("learned_taste_enabled", enabled).apply()
    }
}
