package com.music.bitchord.playback

import kotlin.math.abs
import kotlin.math.ln

/**
 * The standard 15-band Android graphic EQ grid.
 *
 * Frequencies are 2/3 octave apart, peaking filters use Q = 2.145 and user
 * gains are limited to +/-12 dB. The analysis tap and tonal policy keep their
 * 10 octave bands; their output is interpolated onto this grid in log
 * frequency.
 */
object EqGrid15 {
    const val BANDS = ParametricEq.MAX_EQ_BANDS
    const val Q = 2.145f
    const val RANGE_DB = 12f

    val CENTERS_HZ: FloatArray = floatArrayOf(
        25f, 40f, 63f, 100f, 160f, 250f, 400f, 630f, 1_000f, 1_600f,
        2_500f, 4_000f, 6_300f, 10_000f, 16_000f,
    )

    /**
     * Documented peak-to-valley ripple bound for fifteen adjacent 2/3-octave
     * bands (Q = 2.145) at equal gain: measured over 40 Hz..10 kHz, the summed
     * response stays within this many dB from minimum to maximum. At Q = 2.145
     * the equal-gain ripple is about 1.94 dB; the bound is 2.0 dB.
     */
    const val EQUAL_GAIN_RIPPLE_BOUND_DB = 2.0f

    /** All fifteen peaking bands, including inactive 0 dB slots. */
    fun bands(gainsDb: List<Float>): List<EqBand> {
        val out = ArrayList<EqBand>(BANDS)
        for (i in 0 until BANDS) {
            val gain = gainsDb.getOrElse(i) { 0f }
            out.add(
                EqBand(
                    EqBandType.PEAK,
                    CENTERS_HZ[i],
                    if (gain.isFinite()) gain.coerceIn(-RANGE_DB, RANGE_DB) else 0f,
                    Q,
                ),
            )
        }
        return out
    }

    /** A 15-band curve with the auto pre-amp taken from the total summed response. */
    fun curve(gainsDb: List<Float>): EqCurve {
        val list = bands(gainsDb)
        return EqCurve.ofBandsWithPreamp(list, ParametricEq.autoPreampDb(list))
    }

    /** Log-frequency linear interpolation from 10 octave analysis bands to 15 grid bands. */
    fun interpolateFrom10(values: FloatArray): FloatArray {
        val weights = interpolationWeightsFrom10()
        val out = FloatArray(BANDS)
        for (i in 0 until BANDS) {
            var sum = 0f
            for (j in 0 until ParametricEq.OCTAVE_CENTERS_HZ.size) {
                sum += weights[i][j] * values.getOrElse(j) { 0f }
            }
            out[i] = sum
        }
        return out
    }

    /** Row i gives the weights of the 10 old octave values that make grid band i. */
    fun interpolationWeightsFrom10(): Array<FloatArray> =
        logInterpolationWeights(ParametricEq.OCTAVE_CENTERS_HZ, CENTERS_HZ)

    /**
     * Interpolates weights from [source] centres to [destination] centres on a
     * log-frequency axis. Every row has at most two non-zero entries.
     */
    fun logInterpolationWeights(source: FloatArray, destination: FloatArray): Array<FloatArray> {
        val out = Array(destination.size) { FloatArray(source.size) }
        for (d in destination.indices) {
            val hz = destination[d]
            if (hz <= source[0]) {
                out[d][0] = 1f
                continue
            }
            if (hz >= source[source.lastIndex]) {
                out[d][source.lastIndex] = 1f
                continue
            }
            for (s in 0 until source.size - 1) {
                if (hz <= source[s + 1]) {
                    val t = ((ln(hz.toDouble()) - ln(source[s].toDouble())) /
                        (ln(source[s + 1].toDouble()) - ln(source[s].toDouble())))
                        .toFloat().coerceIn(0f, 1f)
                    out[d][s] = 1f - t
                    out[d][s + 1] = t
                    break
                }
            }
        }
        return out
    }

    /**
     * Fits a 15-band peaking grid to the response of an existing curve. Used
     * when a legacy 7-band or tone-pad curve is carried into the 15-band view,
     * and when old presets are applied there. Iterative residual correction
     * keeps the result close to the source at the grid and old band centres.
     */
    fun fitResponse(sourceBands: List<EqBand>): List<Float> {
        val target = FloatArray(BANDS) { i -> ParametricEq.responseDb(sourceBands, CENTERS_HZ[i]) }
        val gains = FloatArray(BANDS) { i -> target[i].coerceIn(-RANGE_DB, RANGE_DB) }
        val offsets = logInterpolationWeights(EqLayout.MANUAL_BANDS_HZ, CENTERS_HZ)
        val oldTarget = FloatArray(EqLayout.MANUAL_BANDS_HZ.size) { i ->
            ParametricEq.responseDb(sourceBands, EqLayout.MANUAL_BANDS_HZ[i])
        }
        repeat(24) {
            val currentBands = bands(gains.toList())
            val current = FloatArray(BANDS) { i -> ParametricEq.responseDb(currentBands, CENTERS_HZ[i]) }
            var maxError = 0f
            for (i in 0 until BANDS) {
                val err = target[i] - current[i]
                if (abs(err) > maxError) maxError = abs(err)
                gains[i] = (gains[i] + err * 0.9f).coerceIn(-RANGE_DB, RANGE_DB)
            }
            // Keep the old 7 centres accurate too.
            val oldCurrent = FloatArray(BANDS) { i -> ParametricEq.responseDb(currentBands, CENTERS_HZ[i]) }
            for (old in EqLayout.MANUAL_BANDS_HZ.indices) {
                val predicted = FloatArray(BANDS) { j -> oldCurrent[j] }
                val hz = EqLayout.MANUAL_BANDS_HZ[old]
                val approx = sampleGrid(predicted, hz)
                val err = oldTarget[old] - approx
                if (abs(err) > maxError) maxError = abs(err)
                // Nudge the nearest grid band.
                var nearest = 0
                var best = Double.MAX_VALUE
                for (j in 0 until BANDS) {
                    val d = abs(ln(CENTERS_HZ[j].toDouble() / hz.toDouble()))
                    if (d < best) {
                        best = d
                        nearest = j
                    }
                }
                gains[nearest] = (gains[nearest] + err * 0.35f * offsets[nearest][0].coerceAtLeast(0.2f))
                    .coerceIn(-RANGE_DB, RANGE_DB)
            }
            if (maxError < 0.02f) return gains.toList()
        }
        return gains.toList()
    }

    private fun sampleGrid(response: FloatArray, hz: Float): Float {
        val clamped = hz.coerceIn(CENTERS_HZ[0], CENTERS_HZ[CENTERS_HZ.lastIndex])
        val pos = ln(clamped / CENTERS_HZ[0].toDouble()) /
            ln(CENTERS_HZ[CENTERS_HZ.lastIndex] / CENTERS_HZ[0].toDouble()) * (BANDS - 1)
        val index = pos.toInt().coerceIn(0, BANDS - 2)
        val fraction = (pos - index).toFloat().coerceIn(0f, 1f)
        return response[index] + (response[index + 1] - response[index]) * fraction
    }

    /** Migrates the legacy seven manual gains onto the 15-band grid. */
    fun migrateLegacyBands(legacyBandsDb: List<Float>): List<Float> =
        fitResponse(manualCurve(legacyBandsDb).bands())

    /** Migrates legacy tone-pad settings onto the 15-band grid. */
    fun migrateLegacyTone(x: Int, y: Int, focused: Boolean): List<Float> =
        fitResponse(toneCurve(x, y, focused).bands())

    /** Migrates any legacy preset name onto the grid. */
    fun migratePreset(preset: EqualizerPreset): List<Float> =
        if (preset == EqualizerPreset.CUSTOM) {
            List(BANDS) { 0f }
        } else {
            fitResponse(manualCurve(preset.bands).bands())
        }
}
