package com.music.bitchord.playback

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The shape of one filter in [EqLayout].
 *
 * Shelves rather than bells at the two ends of the manual tab: a bell centred
 * at 60 Hz leaves 40 Hz almost untouched, so "turn the bass up" doesn't turn up
 * the part of the bass people mean. A shelf lifts everything below its corner,
 * which is what the bottom slider is asked for, and the same argument upside
 * down applies to 14 kHz.
 */
enum class FilterKind { BELL, LOW_SHELF, HIGH_SHELF }

/** A slot's fixed identity: its shape and where on the spectrum it sits. */
class FilterSlot(val kind: FilterKind, val frequencyHz: Float)

/**
 * Every filter either tab can ask for, in one fixed list.
 *
 * Both tabs drive the *same* ten slots, and a slot the current tab doesn't use
 * is held at 0 dB rather than removed. That costs nothing — a section at 0 dB
 * is skipped outright by [EqualizerProcessor] — and it buys the thing that
 * matters: the set of running filters never changes shape, so switching tab or
 * preset is a gain change like any other and glides silently. Rebuilding the
 * cascade instead would drop filter state on the floor mid-signal, which is a
 * click every time.
 */
object EqLayout {

    /** The seven centres the manual tab puts a slider under. */
    val MANUAL_BANDS_HZ = floatArrayOf(60f, 150f, 400f, 1_000f, 2_500f, 6_000f, 14_000f)

    /**
     * Wide enough to overlap its neighbours — the centres are about 1.3 octaves
     * apart, so a Q near 1 means pushing every slider up lifts the whole band
     * evenly instead of leaving scallops between them.
     */
    const val MANUAL_Q = 1.0f

    /** Slots 0..6: the manual tab. */
    const val MANUAL_FIRST = 0
    const val MANUAL_COUNT = 7

    /** Slots 7..9: the tone pad's tilt pair and its mid contour. */
    const val TONE_LOW = 7
    const val TONE_MID = 8
    const val TONE_HIGH = 9

    const val SLOTS = 10

    val slots: List<FilterSlot> = buildList {
        MANUAL_BANDS_HZ.forEachIndexed { index, hz ->
            val kind = when (index) {
                0 -> FilterKind.LOW_SHELF
                MANUAL_BANDS_HZ.lastIndex -> FilterKind.HIGH_SHELF
                else -> FilterKind.BELL
            }
            add(FilterSlot(kind, hz))
        }
        add(FilterSlot(FilterKind.LOW_SHELF, 250f))
        add(FilterSlot(FilterKind.BELL, 1_000f))
        add(FilterSlot(FilterKind.HIGH_SHELF, 4_000f))
    }

    /** How far a manual slider travels either way. */
    const val MANUAL_RANGE_DB = 12f

    /** How far the tone pad travels on each axis, in whole steps. */
    const val TONE_STEPS = 5

    /** Decibels per step of the pad, so a corner is ±6 dB. */
    const val TONE_DB_PER_STEP = 1.2f

    /** Frequency of the tone pad's tilt pair, for the UI to describe. */
    val TONE_TILT_HZ = floatArrayOf(250f, 4_000f)
}

/**
 * A tuning, rendered: the bands the processor aims at, plus the make-up
 * attenuation and balance trim applied around them.
 *
 * The processor core now works on up to [ParametricEq.MAX_BANDS] free-form
 * bands. Legacy curves (the seven manual bands plus the tone pad, built from
 * [EqLayout]) are converted into bands at construction, keeping their exact
 * frequencies, Qs, shapes and make-up so existing users sound identical after
 * upgrading. New parametric curves set [preampDb] to the full auto pre-amp:
 * minus the largest positive gain across the summed response.
 *
 * [gainsDb] and [qs] remain as the legacy fixed-slot view for callers that
 * still render [EqLayout] (desktop, old tests).
 */
class EqCurve private constructor(
    val gainsDb: FloatArray,
    val qs: FloatArray,
    /** Make-up attenuation, always at or below zero. */
    val preampDb: Float,
    /** [EqBandType] ordinals, one per band. Primitive for the audio thread. */
    val bandTypes: IntArray,
    val bandFreqsHz: FloatArray,
    val bandGainsDb: FloatArray,
    val bandQs: FloatArray,
    val bandCount: Int,
) {
    /** The same curve as a list, for control-side code (matcher, composer, learner). */
    fun bands(): List<EqBand> {
        if (bandCount == 0) return emptyList()
        val types = EqBandType.entries
        val out = ArrayList<EqBand>(bandCount)
        for (i in 0 until bandCount) {
            out.add(EqBand(types[bandTypes[i]], bandFreqsHz[i], bandGainsDb[i], bandQs[i]))
        }
        return out
    }

    /**
     * Legacy constructor: gains and Qs over the fixed [EqLayout] slots. The
     * pre-amp is taken as given, which is what keeps old saved curves sounding
     * exactly as they did.
     */
    constructor(gainsDb: FloatArray, qs: FloatArray, preampDb: Float) : this(
        gainsDb = gainsDb,
        qs = qs,
        preampDb = preampDb,
        bandTypes = IntArray(EqLayout.SLOTS) { EqLayout.slots[it].kind.toBandType().ordinal },
        bandFreqsHz = FloatArray(EqLayout.SLOTS) { EqLayout.slots[it].frequencyHz },
        bandGainsDb = FloatArray(EqLayout.SLOTS) { gainsDb.getOrElse(it) { 0f } },
        bandQs = FloatArray(EqLayout.SLOTS) { qs.getOrElse(it) { 0.707f } },
        bandCount = EqLayout.SLOTS,
    )

    companion object {
        val FLAT = of(FloatArray(EqLayout.SLOTS), FloatArray(EqLayout.SLOTS) { 0.707f })

        /**
         * Builds a legacy curve and works out the attenuation it needs: half
         * of the summed response peak, with the limiter covering the rest.
         */
        fun of(gainsDb: FloatArray, qs: FloatArray): EqCurve =
            EqCurve(gainsDb, qs, preampFor(gainsDb, qs))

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
            val legacyGains = FloatArray(EqLayout.SLOTS)
            val legacyQs = FloatArray(EqLayout.SLOTS) { 0.707f }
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
                if (i < EqLayout.SLOTS) {
                    legacyGains[i] = band.gainDb
                    legacyQs[i] = band.q
                }
            }
            return EqCurve(
                gainsDb = legacyGains,
                qs = legacyQs,
                preampDb = if (preampDb.isFinite()) preampDb.coerceAtMost(0f) else 0f,
                bandTypes = types,
                bandFreqsHz = freqs,
                bandGainsDb = gains,
                bandQs = qs,
                bandCount = count,
            )
        }
    }
}

/** Free-form parametric curve of up to fifteen bands. */
fun parametricCurve(bands: List<EqBand>): EqCurve = EqCurve.ofBands(bands)

private fun FilterKind.toBandType(): EqBandType = when (this) {
    FilterKind.BELL -> EqBandType.PEAK
    FilterKind.LOW_SHELF -> EqBandType.LOW_SHELF
    FilterKind.HIGH_SHELF -> EqBandType.HIGH_SHELF
}

/** The seven sliders, as a curve. Slots the tone pad owns stay flat. */
fun manualCurve(bandsDb: List<Float>): EqCurve {
    val gains = FloatArray(EqLayout.SLOTS)
    val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
    for (band in 0 until EqLayout.MANUAL_COUNT) {
        gains[EqLayout.MANUAL_FIRST + band] =
            bandsDb.getOrElse(band) { 0f }.coerceIn(-EqLayout.MANUAL_RANGE_DB, EqLayout.MANUAL_RANGE_DB)
        qs[EqLayout.MANUAL_FIRST + band] = EqLayout.MANUAL_Q
    }
    return EqCurve.of(gains, qs)
}

/**
 * The tone pad, as a curve. Slots the manual tab owns stay flat.
 *
 * [x] tilts: left is warm (low shelf up, high shelf down), right is bright, and
 * the two move by the same amount in opposite directions so the middle of the
 * spectrum — where most of a mix lives — keeps its level whichever way the puck
 * goes. [y] is the contour: down scoops the mids into a V, up pushes them
 * forward.
 *
 * [focused] narrows all three. Apple describes the two settings as wider ranges
 * with a richer sound against specific ranges with less distraction, which is a
 * description of bandwidth and nothing else, so that is the only thing it
 * changes.
 */
fun toneCurve(x: Int, y: Int, focused: Boolean): EqCurve {
    val gains = FloatArray(EqLayout.SLOTS)
    val qs = FloatArray(EqLayout.SLOTS) { 0.707f }
    val steps = EqLayout.TONE_STEPS
    val tilt = x.coerceIn(-steps, steps) * EqLayout.TONE_DB_PER_STEP
    val contour = y.coerceIn(-steps, steps) * EqLayout.TONE_DB_PER_STEP

    gains[EqLayout.TONE_LOW] = -tilt
    gains[EqLayout.TONE_HIGH] = tilt
    gains[EqLayout.TONE_MID] = contour

    val shelfQ = if (focused) 0.9f else 0.5f
    val bellQ = if (focused) 2.2f else 0.7f
    qs[EqLayout.TONE_LOW] = shelfQ
    qs[EqLayout.TONE_HIGH] = shelfQ
    qs[EqLayout.TONE_MID] = bellQ
    return EqCurve.of(gains, qs)
}

/**
 * How far down the curve is pulled: [MAKEUP_FRACTION] of its peak boost.
 *
 * Taking the largest single band gain would under-read it: the bands overlap,
 * so two neighbours at +6 dB are worth more than +6 dB between them. This walks
 * the summed response instead — magnitudes multiply through a cascade, so
 * decibels add — and takes its actual peak. Runs on whoever changed the
 * setting, never on the audio thread.
 */
private fun preampFor(gainsDb: FloatArray, qs: FloatArray): Float {
    var peak = 0f
    for (point in 0 until RESPONSE_POINTS) {
        val hz = responseFrequency(point)
        var sum = 0f
        for (slot in 0 until EqLayout.SLOTS) {
            sum += sectionGainDb(EqLayout.slots[slot], gainsDb[slot], qs[slot], hz)
        }
        if (sum > peak) peak = sum
    }
    return -peak * MAKEUP_FRACTION
}

/** Log-spaced across the audible band: 20 Hz to 20 kHz. */
private fun responseFrequency(point: Int): Float {
    val fraction = point.toDouble() / (RESPONSE_POINTS - 1)
    return (20.0 * (1_000.0).pow(fraction)).toFloat()
}

/**
 * One section's contribution at [hz], in decibels.
 *
 * The analog prototypes these are the magnitudes of are exactly what
 * [EqualizerProcessor]'s state-variable mixes realise — the bilinear transform
 * only bends the frequency axis near Nyquist, which is nowhere near where a
 * peak worth attenuating for lands.
 */
internal fun sectionGainDb(slot: FilterSlot, gainDb: Float, q: Float, hz: Float): Float {
    if (abs(gainDb) < 0.01f) return 0f
    val a = 10.0.pow(gainDb / 40.0)
    val a2 = a * a
    val x = (hz / slot.frequencyHz).toDouble()
    val x2 = x * x
    val qq = (q * q).toDouble()
    val magnitude = when (slot.kind) {
        FilterKind.BELL -> {
            val flat = (1 - x2) * (1 - x2)
            sqrt((flat + x2 * a2 / qq) / (flat + x2 / (a2 * qq)))
        }
        FilterKind.LOW_SHELF -> {
            val common = x2 * a / qq
            a * sqrt(((a - x2) * (a - x2) + common) / ((1 - a * x2) * (1 - a * x2) + common))
        }
        FilterKind.HIGH_SHELF -> {
            val common = x2 * a / qq
            a * sqrt(((1 - a * x2) * (1 - a * x2) + common) / ((a - x2) * (a - x2) + common))
        }
    }
    return (20.0 * log10(magnitude)).toFloat()
}

/** How much of a curve's peak boost [preampFor] takes back; [PeakLimiter] covers the rest. */
private const val MAKEUP_FRACTION = 0.5f

/** Enough to find the peak of a curve this smooth without wasting time on it. */
private const val RESPONSE_POINTS = 96
