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
        2_500f, 4_000f, 6_300f, 10_000f,16_000f,
    )

    /**
     * Documented peak-to-valley ripple bound for fifteen adjacent 2/3-octave
     * bands (Q = 2.145) at equal gain: measured over 40 Hz..10 kHz, the summed
     * response stays within this many dB from minimum to maximum. At Q = 2.145
     * the equal-gain ripple is about 1.94 dB; the bound is 2.0 dB.
     */
    const val EQUAL_GAIN_RIPPLE_BOUND_DB = 2.0f

    /**
     * Centres used only to read old saved settings during migration. The old
     * fixed-slot EQ is gone; these numbers exist so the new grid can be fitted
     * to the response a user actually heard.
     */
    val LEGACY_CENTRES_HZ = floatArrayOf(60f, 150f, 400f, 1_000f, 2_500f, 6_000f, 14_000f)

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

    /** Clamps any gain list to fifteen finite values in the grid range. */
    fun sanitizeGains(values: List<Float>): List<Float> = List(BANDS) { i ->
        val v = values.getOrElse(i) { 0f }
        if (v.isFinite()) v.coerceIn(-RANGE_DB, RANGE_DB) else 0f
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
     * The old seven-slider curve shape, used only to convert a saved manual
     * CSV onto the 15-band grid. The end bands were shelves at 60 Hz and
     * 14 kHz; the five interior bands were Q = 1 bells.
     */
    fun legacyManualBands(gainsDb: List<Float>): List<EqBand> {
        val out = ArrayList<EqBand>(LEGACY_CENTRES_HZ.size)
        for (i in LEGACY_CENTRES_HZ.indices) {
            val type = when (i) {
                0 -> EqBandType.LOW_SHELF
                LEGACY_CENTRES_HZ.lastIndex -> EqBandType.HIGH_SHELF
                else -> EqBandType.PEAK
            }
            val gain = gainsDb.getOrElse(i) { 0f }
            out.add(
                EqBand(
                    type,
                    LEGACY_CENTRES_HZ[i],
                    if (gain.isFinite()) gain.coerceIn(-RANGE_DB, RANGE_DB) else 0f,
                    1.0f,
                ),
            )
        }
        return out
    }

    /**
     * The old tone pad shape, used only to convert saved tone settings onto
     * the grid and to build the tone macro's 15-band contour. Left/right is a
     * tilt between a 250 Hz low shelf and a 4 kHz high shelf; up/down is a
     * 1 kHz mid bell. Focused narrows all three.
     */
    fun legacyToneBands(x: Int, y: Int, focused: Boolean): List<EqBand> {
        val steps = TonePad.STEPS
        val tilt = x.coerceIn(-steps, steps) * TonePad.DB_PER_STEP
        val contour = y.coerceIn(-steps, steps) * TonePad.DB_PER_STEP
        val shelfQ = if (focused) 0.9f else 0.5f
        val bellQ = if (focused) 2.2f else 0.7f
        return listOf(
            EqBand(EqBandType.LOW_SHELF, 250f, -tilt, shelfQ),
            EqBand(EqBandType.PEAK, 1_000f, contour, bellQ),
            EqBand(EqBandType.HIGH_SHELF, 4_000f, tilt, shelfQ),
        )
    }

    /**
     * Fits a 15-band peaking grid to the response of a source curve. Used for
     * migration and for the tone macro (which is a smooth tilt/contour offset
     * curve over the 15 bands). Iterative residual correction keeps the result
     * close to the source at the grid and at the old band centres.
     */
    fun fitResponse(sourceBands: List<EqBand>): List<Float> {
        val target = FloatArray(BANDS) { i -> ParametricEq.responseDb(sourceBands, CENTERS_HZ[i]) }
        val gains = FloatArray(BANDS) { i -> target[i].coerceIn(-RANGE_DB, RANGE_DB) }
        val offsets = logInterpolationWeights(LEGACY_CENTRES_HZ, CENTERS_HZ)
        val oldTarget = FloatArray(LEGACY_CENTRES_HZ.size) { i ->
            ParametricEq.responseDb(sourceBands, LEGACY_CENTRES_HZ[i])
        }
        for (iteration in 0 until 24) {
            val currentBands = bands(gains.toList())
            val current = FloatArray(BANDS) { i -> ParametricEq.responseDb(currentBands, CENTERS_HZ[i]) }
            var maxError = 0f
            for (i in 0 until BANDS) {
                val err = target[i] - current[i]
                if (abs(err) > maxError) maxError = abs(err)
                gains[i] = (gains[i] + err * 0.9f).coerceIn(-RANGE_DB, RANGE_DB)
            }
            // Keep the old 7 centres accurate too.
            for (old in LEGACY_CENTRES_HZ.indices) {
                val hz = LEGACY_CENTRES_HZ[old]
                val approx = sampleGrid(current, hz)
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
            if (maxError < 0.02f) break
        }
        return refineAtLegacyCentres(gains, oldTarget)
    }

    /**
     * Gauss-Newton polish at the seven old band centres, after the grid pass.
     * The grid pass fixes the fifteen centres and lets the in-between old
     * centres drift by up to ~1 dB; migration promises 0.5 dB there, so the
     * minimum-norm correction spreads the residual across all fifteen bands
     * and keeps the fitted curve smooth.
     */
    private fun refineAtLegacyCentres(initial: FloatArray, oldTarget: FloatArray): List<Float> {
        val gains = initial.copyOf()
        val centres = LEGACY_CENTRES_HZ.size
        val step = 0.25f
        val lambda = 0.05
        repeat(6) {
            val current = bands(gains.toList())
            val residuals = DoubleArray(centres) { o ->
                (oldTarget[o] - ParametricEq.responseDb(current, LEGACY_CENTRES_HZ[o])).toDouble()
            }
            var worst = 0.0
            for (r in residuals) if (abs(r) > worst) worst = abs(r)
            if (worst < 0.03) return gains.toList()

            // Numeric Jacobian: response change at each old centre per +step dB of band j.
            val jacobian = Array(centres) { DoubleArray(BANDS) }
            val base = DoubleArray(centres) { o ->
                ParametricEq.responseDb(current, LEGACY_CENTRES_HZ[o]).toDouble()
            }
            for (j in 0 until BANDS) {
                val bumped = gains.copyOf()
                bumped[j] = (bumped[j] + step).coerceIn(-RANGE_DB, RANGE_DB)
                val bump = bumped[j] - gains[j]
                if (bump <= 0f) continue
                val bumpedBands = bands(bumped.toList())
                for (o in 0 until centres) {
                    val response = ParametricEq.responseDb(bumpedBands, LEGACY_CENTRES_HZ[o]).toDouble()
                    jacobian[o][j] = (response - base[o]) / bump
                }
            }
            // (J J^T + lambda I) y = residual, then delta = J^T y.
            val matrix = Array(centres) { DoubleArray(centres + 1) }
            for (o in 0 until centres) {
                for (p in 0 until centres) {
                    var sum = 0.0
                    for (j in 0 until BANDS) sum += jacobian[o][j] * jacobian[p][j]
                    matrix[o][p] = sum + if (o == p) lambda else 0.0
                }
                matrix[o][centres] = residuals[o]
            }
            for (column in 0 until centres) {
                var pivot = column
                for (r in column + 1 until centres) {
                    if (abs(matrix[r][column]) > abs(matrix[pivot][column])) pivot = r
                }
                val temp = matrix[column]
                matrix[column] = matrix[pivot]
                matrix[pivot] = temp
                val diagonal = matrix[column][column]
                if (abs(diagonal) < 1e-9) return gains.toList()
                for (r in column + 1 until centres) {
                    val factor = matrix[r][column] / diagonal
                    for (c in column..centres) matrix[r][c] -= factor * matrix[column][c]
                }
            }
            val y = DoubleArray(centres)
            for (r in centres - 1 downTo 0) {
                var sum = matrix[r][centres]
                for (c in r + 1 until centres) sum -= matrix[r][c] * y[c]
                y[r] = sum / matrix[r][r]
            }
            for (j in 0 until BANDS) {
                var delta = 0.0
                for (o in 0 until centres) delta += jacobian[o][j] * y[o]
                gains[j] = (gains[j] + delta.toFloat()).coerceIn(-RANGE_DB, RANGE_DB)
            }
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
        fitResponse(legacyManualBands(legacyBandsDb))

    /** Migrates legacy tone-pad settings onto the 15-band grid. */
    fun migrateLegacyTone(x: Int, y: Int, focused: Boolean): List<Float> =
        fitResponse(legacyToneBands(x, y, focused))
}

/**
 * The tone pad as a macro over the 15-band grid.
 *
 * It computes a smooth tilt/contour offset curve across the fifteen bands and
 * returns it as its own gains list. It never writes into the user's saved
 * sliders or preset: moving the puck and then switching to Manual leaves the
 * slider values exactly where the user left them. The curve is the 15-band fit
 * of the old tilt pair and mid contour, so a user with saved tone settings
 * keeps the sound they had.
 */
object TonePad {
    const val STEPS = 5
    const val DB_PER_STEP = 1.2f

    /** Fifteen smooth offset gains (dB) for the current puck position. */
    fun gains(x: Int, y: Int, focused: Boolean): List<Float> =
        EqGrid15.fitResponse(EqGrid15.legacyToneBands(x, y, focused))

    /** The tone macro as an engine curve on the 15-band grid. */
    fun curve(x: Int, y: Int, focused: Boolean): EqCurve = EqGrid15.curve(gains(x, y, focused))
}
