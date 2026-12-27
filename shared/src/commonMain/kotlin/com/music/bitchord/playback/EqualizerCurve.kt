package com.music.bitchord.playback

/**
 * A tuning, rendered: up to [ParametricEq.MAX_EQ_BANDS] free-form bands plus
 * the make-up attenuation applied around them.
 *
 * The processor works on [EqBand]s only: peaking bells, low shelves and high
 * shelves, each with its own frequency, gain and Q. The 15-band graphic view
 * is simply the standard [EqGrid15] layout of fifteen peaking bands; the tone
 * pad and the presets are converted to the same band list. Legacy fixed-slot
 * curves are not part of this type any more; saved settings are migrated onto
 * the 15-band grid by [EqGrid15.migrateLegacyBands] and
 * [EqGrid15.migrateLegacyTone].
 */
class EqCurve private constructor(
    val bandTypes: IntArray,
    val bandFreqsHz: FloatArray,
    val bandGainsDb: FloatArray,
    val bandQs: FloatArray,
    val bandCount: Int,
    /** Make-up attenuation, always at or below zero. */
    val preampDb: Float,
) {
    /** The same curve as a list, for control-side code (composer, learner, tests). */
    fun bands(): List<EqBand> {
        if (bandCount == 0) return emptyList()
        val types = EqBandType.entries
        val out = ArrayList<EqBand>(bandCount)
        for (i in 0 until bandCount) {
            out.add(EqBand(types[bandTypes[i]], bandFreqsHz[i], bandGainsDb[i], bandQs[i]))
        }
        return out
    }

    companion object {
        val FLAT: EqCurve = ofBandsWithPreamp(emptyList(), 0f)

        /**
         * Builds a parametric curve of up to [ParametricEq.MAX_EQ_BANDS]
         * free-form bands. The pre-amp is the full negative of the summed
         * response's largest positive gain after capping to the engine budget.
         */
        fun ofBands(bands: List<EqBand>): EqCurve {
            val capped = ParametricEq.sanitizeAll(bands)
            return ofBandsWithPreamp(capped, ParametricEq.autoPreampDb(capped))
        }

        /**
         * Builds a parametric curve of up to fifteen bands with an explicit
         * pre-amp. Used by the layer composer, which already computed the
         * pre-amp from the total summed response.
         */
        fun ofBandsWithPreamp(bands: List<EqBand>, preampDb: Float): EqCurve {
            val clean = ParametricEq.sanitizeAll(bands)
            val count = clean.size
            val types = IntArray(count)
            val freqs = FloatArray(count)
            val gains = FloatArray(count)
            val qs = FloatArray(count)
            for (i in 0 until count) {
                val band = clean[i]
                types[i] = band.type.ordinal
                freqs[i] = band.freqHz
                gains[i] = band.gainDb
                qs[i] = band.q
            }
            return EqCurve(
                bandTypes = types,
                bandFreqsHz = freqs,
                bandGainsDb = gains,
                bandQs = qs,
                bandCount = count,
                preampDb = if (preampDb.isFinite()) preampDb.coerceAtMost(0f) else 0f,
            )
        }
    }
}

/** Free-form parametric curve of up to fifteen bands. */
fun parametricCurve(bands: List<EqBand>): EqCurve = EqCurve.ofBands(bands)
