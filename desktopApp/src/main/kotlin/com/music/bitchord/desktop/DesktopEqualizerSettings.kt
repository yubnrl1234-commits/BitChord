package com.music.bitchord.desktop

import com.music.bitchord.playback.EqGrid15
import com.music.bitchord.playback.EqualizerPreset
import com.music.bitchord.playback.TonePad
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Which of the equaliser's two macros is driving the sound.
 *
 * Both act on the same 15-band grid: Dynamic uses the tone pad's smooth tilt/contour curve, and
 * Manual uses the fifteen graphic gains. Moving the tone puck never writes into the saved gains.
 */
internal enum class DesktopEqualizerMode { DYNAMIC, MANUAL }

/** The listener's equaliser, kept where the rest of the desktop settings are. */
internal object DesktopEqualizerSettings {

    private val persistence = DesktopPersistence()

    private val _enabled = MutableStateFlow(persistence.boolean(KEY_ENABLED, false))
    private val _mode = MutableStateFlow(
        runCatching { DesktopEqualizerMode.valueOf(persistence.string(KEY_MODE, "")) }
            .getOrDefault(DesktopEqualizerMode.DYNAMIC),
    )
    private val _toneX = MutableStateFlow(clampStep(persistence.string(KEY_TONE_X, "0").toIntOrNull() ?: 0))
    private val _toneY = MutableStateFlow(clampStep(persistence.string(KEY_TONE_Y, "0").toIntOrNull() ?: 0))
    private val _focused = MutableStateFlow(persistence.boolean(KEY_FOCUSED, false))
    private val _balance = MutableStateFlow(
        (persistence.string(KEY_BALANCE, "0").toFloatOrNull() ?: 0f).coerceIn(-1f, 1f),
    )
    private val _bands = MutableStateFlow(loadBands())
    private val _preset = MutableStateFlow(EqualizerPreset.matching(_bands.value))

    val enabled: StateFlow<Boolean> = _enabled
    val mode: StateFlow<DesktopEqualizerMode> = _mode

    /** Tone pad, horizontal: warm at -5, bright at +5. */
    val toneX: StateFlow<Int> = _toneX

    /** Tone pad, vertical: scooped at -5, mid-forward at +5. */
    val toneY: StateFlow<Int> = _toneY

    /** Tone pad bandwidth: Broad when false, Focused when true. */
    val focused: StateFlow<Boolean> = _focused

    /** Left/right trim, -1 hard left to +1 hard right. Applies to both macro modes. */
    val balance: StateFlow<Float> = _balance

    /** The fifteen graphic gains on [EqGrid15], in decibels, low to high. */
    val bands: StateFlow<List<Float>> = _bands

    /** Which preset the bands currently are, or [EqualizerPreset.CUSTOM]. */
    val preset: StateFlow<EqualizerPreset> = _preset

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        persistence.saveBoolean(KEY_ENABLED, value)
    }

    fun setMode(value: DesktopEqualizerMode) {
        _mode.value = value
        persistence.saveString(KEY_MODE, value.name)
    }

    fun setTone(x: Int, y: Int) {
        _toneX.value = clampStep(x)
        _toneY.value = clampStep(y)
        persistence.saveString(KEY_TONE_X, _toneX.value.toString())
        persistence.saveString(KEY_TONE_Y, _toneY.value.toString())
    }

    fun setFocused(value: Boolean) {
        _focused.value = value
        persistence.saveBoolean(KEY_FOCUSED, value)
    }

    fun setBalance(value: Float) {
        _balance.value = value.coerceIn(-1f, 1f)
        persistence.saveString(KEY_BALANCE, _balance.value.toString())
    }

    /**
     * Writes the fifteen graphic gains, and renames the preset row to suit. Only the new key is
     * written; the old seven-slot key is read for migration and never written again.
     */
    fun setBands(values: List<Float>) {
        val clamped = EqGrid15.sanitizeGains(values)
        _bands.value = clamped
        _preset.value = EqualizerPreset.matching(clamped)
        persistence.saveString(KEY_BANDS_15, clamped.joinToString(","))
    }

    /** Applies a preset's curve. [EqualizerPreset.CUSTOM] carries none, so it does nothing. */
    fun setPreset(preset: EqualizerPreset) {
        if (preset == EqualizerPreset.CUSTOM) return
        setBands(preset.bands)
    }

    /** The curve the current macro describes, ready for [DesktopEqualizer.setTuning]. */
    fun curve() = when (_mode.value) {
        DesktopEqualizerMode.DYNAMIC -> TonePad.curve(_toneX.value, _toneY.value, _focused.value)
        DesktopEqualizerMode.MANUAL -> EqGrid15.curve(_bands.value)
    }

    private fun loadBands(): List<Float> {
        parseGrid15(persistence.string(KEY_BANDS_15, ""))?.let { return it }
        if (persistence.boolean(KEY_MIGRATION_DONE, false)) return List(EqGrid15.BANDS) { 0f }
        val migrated = migrateLegacy(
            legacyCsv = persistence.string(KEY_BANDS, ""),
            mode = _mode.value,
            toneX = _toneX.value,
            toneY = _toneY.value,
            focused = _focused.value,
        )
        // One-way, fail-safe migration: write the new key and the flag once; the old key stays
        // untouched so a downgrade can still read it.
        persistence.saveString(KEY_BANDS_15, migrated.joinToString(","))
        persistence.saveBoolean(KEY_MIGRATION_DONE, true)
        return migrated
    }

    private fun clampStep(value: Int) = value.coerceIn(-TonePad.STEPS, TonePad.STEPS)

    private const val KEY_ENABLED = "equalizer_enabled"
    private const val KEY_MODE = "equalizer_mode"
    private const val KEY_TONE_X = "equalizer_tone_x"
    private const val KEY_TONE_Y = "equalizer_tone_y"
    private const val KEY_FOCUSED = "equalizer_focused"
    private const val KEY_BALANCE = "equalizer_balance"
    private const val KEY_BANDS = "equalizer_bands"
    private const val KEY_BANDS_15 = "equalizer_bands_15"
    private const val KEY_MIGRATION_DONE = "equalizer_migration_v2_done"

    /** Parses a 15-band CSV; null when absent, wrong length or malformed. */
    internal fun parseGrid15(stored: String?): List<Float>? {
        if (stored.isNullOrBlank()) return null
        val tokens = stored.split(",")
        if (tokens.size != EqGrid15.BANDS) return null
        val out = ArrayList<Float>(EqGrid15.BANDS)
        for (token in tokens) {
            val value = token.trim().toFloatOrNull()
            if (value == null || !value.isFinite()) return null
            out.add(value.coerceIn(-EqGrid15.RANGE_DB, EqGrid15.RANGE_DB))
        }
        return out
    }

    /**
     * Migrates saved legacy settings onto the 15-band grid: a manual CSV is fitted to the old
     * seven-band response, and Dynamic mode fits the old tone pad. Bad or missing values fall back
     * to flat without throwing.
     */
    internal fun migrateLegacy(
        legacyCsv: String?,
        mode: DesktopEqualizerMode,
        toneX: Int,
        toneY: Int,
        focused: Boolean,
    ): List<Float> = try {
        if (mode == DesktopEqualizerMode.DYNAMIC) {
            EqGrid15.migrateLegacyTone(clampStep(toneX), clampStep(toneY), focused)
        } else {
            val tokens = legacyCsv?.split(",").orEmpty()
            val legacy = List(EqGrid15.LEGACY_CENTRES_HZ.size) { i ->
                val v = tokens.getOrNull(i)?.trim()?.toFloatOrNull()
                if (v != null && v.isFinite()) v.coerceIn(-EqGrid15.RANGE_DB, EqGrid15.RANGE_DB) else 0f
            }
            EqGrid15.migrateLegacyBands(legacy)
        }
    } catch (_: Throwable) {
        List(EqGrid15.BANDS) { 0f }
    }
}
