package com.music.bitchord.playback.engine

import com.music.bitchord.playback.ParametricEq
import kotlin.math.exp

/**
 * Turns raw octave-band levels from an analysis window into a smoothed tonal
 * vector: ten band levels in dB relative to their mean, smoothed with a
 * roughly 10-second EMA. Silence and paused state are ignored; track changes
 * call [reset].
 *
 * Pure Kotlin, control side only.
 */
class TonalAnalyzer(
    private val emaSeconds: Float = DEFAULT_EMA_SECONDS,
    private val silenceFloorDb: Float = DEFAULT_SILENCE_FLOOR_DB,
) {
    private val smoothedLevelsDb = FloatArray(BANDS)
    private val relativeDb = FloatArray(BANDS)
    private var hasValue = false
    private var validWindows = 0

    /** True once at least one non-silent, playing window has been folded in. */
    val available: Boolean get() = hasValue

    /** Number of valid windows folded into the EMA since the last reset. */
    val windowCount: Int get() = validWindows

    /**
     * Folds one analysis window of [bandLevelsDb] (ten values) into the EMA.
     * Returns true when the window was accepted; returns false for paused or
     * silent windows, which are ignored entirely.
     */
    fun update(
        bandLevelsDb: FloatArray,
        dtSeconds: Float,
        paused: Boolean,
        silent: Boolean = false,
    ): Boolean {
        if (paused || silent || dtSeconds <= 0f || bandLevelsDb.size < BANDS) return false
        var mean = 0f
        for (i in 0 until BANDS) {
            val v = bandLevelsDb[i]
            if (!v.isFinite()) return false
            mean += v
        }
        mean /= BANDS
        if (mean < silenceFloorDb) return false

        val alpha = if (!hasValue) 1f else (1.0 - exp(-dtSeconds / emaSeconds)).toFloat()
        for (i in 0 until BANDS) {
            val relative = (bandLevelsDb[i] - mean).coerceIn(-MAX_RELATIVE_DB, MAX_RELATIVE_DB)
            smoothedLevelsDb[i] = if (!hasValue) relative else smoothedLevelsDb[i] + (relative - smoothedLevelsDb[i]) * alpha
        }
        hasValue = true
        validWindows++
        return true
    }

    /** Copies the smoothed relative tonal vector (dB relative to its mean) into [out]. */
    fun copyTonalVector(out: FloatArray): Boolean {
        if (out.size < BANDS) return false
        for (i in 0 until BANDS) out[i] = if (hasValue) smoothedLevelsDb[i] else 0f
        return hasValue
    }

    fun tonalVector(): FloatArray {
        val out = FloatArray(BANDS)
        copyTonalVector(out)
        return out
    }

    /** Clears the EMA, for a track change or device change. */
    fun reset() {
        smoothedLevelsDb.fill(0f)
        relativeDb.fill(0f)
        hasValue = false
        validWindows = 0
    }

    companion object {
        const val BANDS = 10
        const val DEFAULT_EMA_SECONDS = AutoEqTuning.EMA_SECONDS
        /** Band levels are dBFS-ish energy dB; below this the window is silence. */
        const val DEFAULT_SILENCE_FLOOR_DB = -65f
        private const val MAX_RELATIVE_DB = 40f
    }
}
