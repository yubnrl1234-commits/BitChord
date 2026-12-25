package com.music.bitchord.playback

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The shape of one user-editable parametric EQ band.
 *
 * The serialised codes match the Equalizer APO filter types AutoEq profiles
 * use: `PK` (peaking bell), `LSC` (low shelf) and `HSC` (high shelf).
 */
enum class EqBandType(val apoCode: String) {
    PEAK("PK"),
    LOW_SHELF("LSC"),
    HIGH_SHELF("HSC"),
}

/**
 * One band of the parametric equaliser: type, centre/corner frequency, gain
 * and bandwidth factor Q.
 */
data class EqBand(
    val type: EqBandType,
    val freqHz: Float,
    val gainDb: Float,
    val q: Float = 0.707f,
)

/**
 * Pure parametric-EQ maths shared by the audio processor, the AutoEQ matcher
 * and the per-device learner.
 *
 * Nothing here allocates during audio processing; it runs on the control side
 * (curve building, pre-amp calculation, tonal policy and tests).
 */
object ParametricEq {

    /** Hard ceiling on user bands: one constant shared by every EQ path. */
    const val MAX_EQ_BANDS = 15

    /** Legacy name kept for existing callers; same value as [MAX_EQ_BANDS]. */
    const val MAX_BANDS = MAX_EQ_BANDS

    /** Fixed octave-band centres used by the analysis tap, AutoEQ policy and learner. */
    val OCTAVE_CENTERS_HZ: FloatArray = floatArrayOf(
        31.5f, 63f, 125f, 250f, 500f, 1_000f, 2_000f, 4_000f, 8_000f, 16_000f,
    )

    const val MIN_FREQ_HZ = 20f
    const val MAX_FREQ_HZ = 20_000f
    const val MIN_Q = 0.05f
    const val MAX_Q = 30f
    const val MAX_GAIN_DB = 24f

    /** Coerces a band into the ranges the filter cascade can realise safely. */
    fun sanitize(band: EqBand): EqBand = band.copy(
        freqHz = if (band.freqHz.isFinite()) band.freqHz.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ) else 1_000f,
        gainDb = if (band.gainDb.isFinite()) band.gainDb.coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB) else 0f,
        q = if (band.q.isFinite()) band.q.coerceIn(MIN_Q, MAX_Q) else 0.707f,
    )

    /** Sanitises and caps a list at [MAX_EQ_BANDS], preserving the first 15 bands. */
    fun sanitizeAll(bands: List<EqBand>): List<EqBand> {
        if (bands.isEmpty()) return emptyList()
        val count = minOf(bands.size, MAX_BANDS)
        val out = ArrayList<EqBand>(count)
        for (i in 0 until count) out.add(sanitize(bands[i]))
        return out
    }

    /**
     * Analog prototype magnitude of one band at [hz], in decibels.
     *
     * These are the same prototypes the state-variable cascade in
     * [com.music.bitchord.playback.EqualizerProcessor] realises; the bilinear
     * transform only bends the axis near Nyquist.
     */
    fun bandGainDb(type: EqBandType, freqHz: Float, gainDb: Float, q: Float, hz: Float): Float {
        if (abs(gainDb) < 0.01f) return 0f
        if (freqHz <= 0f || q <= 0f || hz <= 0f) return 0f
        val a = 10.0.pow(gainDb / 40.0)
        val a2 = a * a
        val x = (hz / freqHz).toDouble()
        val x2 = x * x
        val qq = (q * q).toDouble()
        val magnitude = when (type) {
            EqBandType.PEAK -> {
                val flat = (1 - x2) * (1 - x2)
                sqrt((flat + x2 * a2 / qq) / (flat + x2 / (a2 * qq)))
            }
            EqBandType.LOW_SHELF -> {
                val common = x2 * a / qq
                a * sqrt(((a - x2) * (a - x2) + common) / ((1 - a * x2) * (1 - a * x2) + common))
            }
            EqBandType.HIGH_SHELF -> {
                val common = x2 * a / qq
                a * sqrt(((1 - a * x2) * (1 - a * x2) + common) / ((a - x2) * (a - x2) + common))
            }
        }
        return (20.0 * log10(magnitude)).toFloat()
    }

    /** Summed response of a cascade of bands at [hz], in decibels. */
    fun responseDb(bands: List<EqBand>, hz: Float): Float {
        var sum = 0f
        for (i in bands.indices) {
            val band = bands[i]
            sum += bandGainDb(band.type, band.freqHz, band.gainDb, band.q, hz)
        }
        return sum
    }

    /**
     * Largest positive gain anywhere in the summed response, in decibels.
     *
     * Walks the actual cascade response on a dense log grid from 20 Hz to
     * 20 kHz, and also probes each band's centre/corner and its shoulders so a
     * narrow high-Q bell between grid points cannot be missed.
     */
    fun peakResponseDb(bands: List<EqBand>): Float {
        if (bands.isEmpty()) return 0f
        var peak = 0f
        for (point in 0 until RESPONSE_POINTS) {
            val fraction = point.toDouble() / (RESPONSE_POINTS - 1).toDouble()
            val hz = (MIN_FREQ_HZ * (MAX_FREQ_HZ.toDouble() / MIN_FREQ_HZ.toDouble()).pow(fraction)).toFloat()
            val gain = responseDb(bands, hz)
            if (gain > peak) peak = gain
        }
        for (i in bands.indices) {
            val centre = bands[i].freqHz
            for (mult in PROBE_MULTIPLIERS) {
                val hz = (centre * mult).coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ)
                val gain = responseDb(bands, hz)
                if (gain > peak) peak = gain
            }
        }
        return peak
    }

    /**
     * Auto pre-amp: minus the largest positive gain across the summed
     * response, never positive. Computed from the actual cascade, not from
     * individual band gains, so overlapping boosts are accounted for.
     */
    fun autoPreampDb(bands: List<EqBand>): Float = -peakResponseDb(bands).coerceAtLeast(0f)

    private const val RESPONSE_POINTS = 256

    private val PROBE_MULTIPLIERS = floatArrayOf(0.5f, 0.707f, 1f, 1.414f, 2f)
}
