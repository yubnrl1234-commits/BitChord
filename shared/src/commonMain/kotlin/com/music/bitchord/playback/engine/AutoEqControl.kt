package com.music.bitchord.playback.engine

import com.music.bitchord.playback.ParametricEq
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * One place for every Auto-EQ constant that decides how the live song layer
 * reacts. Change a value here and the policy, the controller and the tests all
 * follow.
 */
object AutoEqTuning {
    const val BANDS = 10

    /** Default live intensity: offsets are scaled by this before the range cap. */
    const val DEFAULT_INTENSITY_PERCENT = 60f

    /** Default range cap in dB. Advanced unlocks up to [MAX_RANGE_DB]. */
    const val DEFAULT_RANGE_DB = 3f
    const val MIN_RANGE_DB = 1f
    const val MAX_RANGE_DB = 6f

    /** Car default range cap in dB: more conservative than headphones. */
    const val CAR_DEFAULT_RANGE_DB = 2f

    /** Car default live intensity: conservative, below the headphone default. */
    const val CAR_DEFAULT_INTENSITY_PERCENT = 50f

    /** A band must move by more than this before it counts as over the deadband. */
    const val DEADBAND_DB = 0.5f

    /** Consecutive 2 s windows over the deadband before a change is accepted. */
    const val CONSECUTIVE_WINDOWS = 2

    /** Tonal EMA time constant; a changed track re-warms in about 10 s. */
    const val EMA_SECONDS = 10f

    /** Policy tick and window length. */
    const val WINDOW_SECONDS = 2f

    /** Normal changes glide over about 300 ms; Compare fades over 150 ms. */
    const val SMOOTHING_MS = 300
    const val COMPARE_SMOOTHING_MS = 150

    /** Style matching below this confidence falls back to Neutral. */
    const val MIN_STYLE_CONFIDENCE = 0.35f
}

enum class AutoEqReason {
    OFF,
    NO_AUDIO,
    WARMING_UP,
    BYPASSED_BIT_PERFECT,
    BYPASSED_PASSTHROUGH,
    WITHIN_DEADBAND,
    ACTIVE,
    ERROR,
}

/** Target choice for the live song layer. */
enum class AutoEqTarget(val label: String) {
    NEUTRAL("Neutral"),
    WARM("Warm"),
    BRIGHT("Bright"),
    BASSY("Bassy"),
    BY_STYLE("By style"),
}

/** Styles the resolver can choose without a new model. */
enum class AutoEqStyle(val label: String) {
    NEUTRAL("Neutral"),
    HIP_HOP_ELECTRONIC("Hip-hop / Electronic"),
    ROCK_METAL("Rock / Metal"),
    POP("Pop"),
    ACOUSTIC_JAZZ_CLASSICAL("Acoustic / Jazz / Classical"),
    VOCAL_SPEECH("Vocal / Speech"),
}

/** Per-track features from the existing analysis store, when one exists. */
data class TrackFeatureSnapshot(
    val bpm: Float? = null,
    val energy: Float? = null,
    val lowBandEnergy: Float? = null,
    val key: String = "",
    val vocalProbability: Float? = null,
)

/** Style choice plus its confidence (0..1). Low confidence means fallback to Neutral. */
data class StyleMatch(
    val style: AutoEqStyle = AutoEqStyle.NEUTRAL,
    val confidence: Float = 0f,
)

/**
 * Everything needed to explain "why is nothing changing?" for the live song
 * layer. All arrays are per octave band on [ParametricEq.OCTAVE_CENTERS_HZ].
 */
data class AutoEqActivity(
    val reason: AutoEqReason = AutoEqReason.OFF,
    val smoothedTonalDb: List<Float> = List(AutoEqTuning.BANDS) { 0f },
    val targetDb: List<Float> = List(AutoEqTuning.BANDS) { 0f },
    /** Requested `target - measured` before intensity and range clamping. */
    val rawOffsetsDb: List<Float> = List(AutoEqTuning.BANDS) { 0f },
    /** Offsets actually applied after intensity, range clamp and hysteresis. */
    val finalOffsetsDb: List<Float> = List(AutoEqTuning.BANDS) { 0f },
    val consecutiveWindowsOverThreshold: Int = 0,
    val pendingWindows: List<Int> = List(AutoEqTuning.BANDS) { 0 },
    val timeSinceLastChangeMs: Long = -1L,
    val style: AutoEqStyle = AutoEqStyle.NEUTRAL,
    val styleConfidence: Float = 0f,
    val targetChoice: AutoEqTarget = AutoEqTarget.NEUTRAL,
    /** Target family for the active output category (headphones, speaker, car). */
    val category: AutoEqCategory = AutoEqCategory.HEADPHONES,
    val intensityPercent: Float = AutoEqTuning.DEFAULT_INTENSITY_PERCENT,
    val rangeDb: Float = AutoEqTuning.DEFAULT_RANGE_DB,
    val compareActive: Boolean = false,
    /** Extra line for bypass or error details. */
    val detail: String? = null,
) {
    val bypassed: Boolean
        get() = reason == AutoEqReason.BYPASSED_BIT_PERFECT ||
            reason == AutoEqReason.BYPASSED_PASSTHROUGH

    /** Short line the Sound screen shows under "Adapt to each song". */
    val statusText: String get() = AutoEqText.describe(this)
}

object AutoEqText {
    fun describe(a: AutoEqActivity): String {
        val base = when (a.reason) {
            AutoEqReason.OFF -> "Auto-EQ is off"
            AutoEqReason.NO_AUDIO -> "No audio (paused or silent)"
            AutoEqReason.WARMING_UP -> "Warming up"
            AutoEqReason.BYPASSED_BIT_PERFECT -> "Bypassed: bit-perfect mode"
            AutoEqReason.BYPASSED_PASSTHROUGH -> "Bypassed: passthrough mode"
            AutoEqReason.WITHIN_DEADBAND -> "Balanced - no change needed"
            AutoEqReason.ERROR -> "Auto-EQ error" + (a.detail?.let { ": $it" } ?: "")
            AutoEqReason.ACTIVE -> activeLine(a)
        }
        if (a.compareActive && a.reason != AutoEqReason.OFF) return "Comparing - $base"
        if (a.bypassed && a.detail != null && !a.detail.contains("bit-perfect") && !a.detail.contains("passthrough")) {
            return "$base (${a.detail})"
        }
        return base
    }

    private fun activeLine(a: AutoEqActivity): String {
        val centers = ParametricEq.OCTAVE_CENTERS_HZ
        var best = 0
        for (i in 1 until minOf(a.finalOffsetsDb.size, centers.size)) {
            if (abs(a.finalOffsetsDb[i]) > abs(a.finalOffsetsDb[best])) best = i
        }
        val db = a.finalOffsetsDb.getOrElse(best) { 0f }
        val hz = centers[best]
        val region = when {
            hz <= 125f -> "bass"
            hz <= 500f -> "low mids"
            hz <= 2_000f -> "mids"
            hz <= 4_000f -> "upper mids"
            else -> "treble"
        }
        val verb = if (db >= 0f) "Boosting" else "Reducing"
        val sign = if (db >= 0f) "+" else "-"
        val rounded = (kotlin.math.round(abs(db) * 10f) / 10f)
        return "$verb $region $sign$rounded dB"
    }
}

/** Device-class target family used by the live Auto-EQ layer. */
enum class AutoEqCategory {
    HEADPHONES,
    SPEAKER,
    CAR,
}

/** Conservative hand-set target curves. All values stay gentle (at most 2 dB). */
object AutoEqTargets {

    /**
     * Per-category house curves on the ten analysis octave centres
     * (31.5, 63, 125, 250, 500, 1k, 2k, 4k, 8k, 16k Hz), in dB.
     *
     * HEADPHONES is neutral so the user's target choice is the whole curve.
     * SPEAKER sits on a built-in phone speaker: less low bass and a small
     * presence lift where the tiny driver actually works.
     * CAR compensates for cabin gain with gentler low-bass offsets and a
     * slight presence lift, deliberately conservative because every cabin is
     * different. Keep every value small; the policy range cap limits the total.
     */
    val CATEGORY_CURVES: Map<AutoEqCategory, FloatArray> = mapOf(
        AutoEqCategory.HEADPHONES to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        AutoEqCategory.SPEAKER to floatArrayOf(-0.3f, -0.6f, -0.5f, -0.2f, 0f, 0.1f, 0.3f, 0.4f, 0.3f, 0.1f),
        AutoEqCategory.CAR to floatArrayOf(-0.4f, -0.8f, -0.7f, -0.3f, 0f, 0f, 0.3f, 0.6f, 0.5f, 0.2f),
    )

    /** Maps an output device category to its Auto-EQ target family. */
    fun categoryFor(deviceCategory: DeviceCategory): AutoEqCategory = when (deviceCategory) {
        DeviceCategory.CAR_BLUETOOTH, DeviceCategory.CAR_PROJECTION -> AutoEqCategory.CAR
        DeviceCategory.BUILTIN_SPEAKER -> AutoEqCategory.SPEAKER
        else -> AutoEqCategory.HEADPHONES
    }

    /** Category house curve (a copy; callers may modify it). */
    fun categoryCurve(category: AutoEqCategory): FloatArray =
        (CATEGORY_CURVES[category] ?: FloatArray(AutoEqTuning.BANDS)).copyOf()

    private val WARM = floatArrayOf(0.5f, 0.8f, 0.8f, 0.5f, 0.2f, 0f, -0.2f, -0.3f, -0.4f, -0.5f)
    private val BRIGHT = floatArrayOf(-0.4f, -0.4f, -0.2f, 0f, 0.2f, 0.4f, 0.8f, 1.0f, 0.8f, 0.6f)
    private val BASSY = floatArrayOf(1.5f, 2.0f, 1.8f, 1.0f, 0.3f, 0f, 0f, 0f, 0f, 0f)

    private val STYLE_CURVES: Map<AutoEqStyle, FloatArray> = mapOf(
        AutoEqStyle.NEUTRAL to FloatArray(AutoEqTuning.BANDS),
        AutoEqStyle.HIP_HOP_ELECTRONIC to floatArrayOf(1.5f, 2.0f, 1.5f, 0.5f, 0f, 0f, 0f, 0f, 0.5f, 0.5f),
        AutoEqStyle.ROCK_METAL to floatArrayOf(0.5f, 1.0f, 0.5f, 0f, 0f, 0f, 0.5f, 1.5f, 1.0f, 0.5f),
        AutoEqStyle.POP to floatArrayOf(0.5f, 1.0f, 0.5f, 0f, 0f, 0f, 0.5f, 1.0f, 0.5f, 0.3f),
        AutoEqStyle.ACOUSTIC_JAZZ_CLASSICAL to floatArrayOf(0f, 0f, 0f, 0f, 0.3f, 0.5f, 0.5f, 0.5f, 0.3f, 0f),
        AutoEqStyle.VOCAL_SPEECH to floatArrayOf(-0.5f, -0.5f, 0f, 0.5f, 0.8f, 1.2f, 1.2f, 0.8f, 0.3f, 0f),
    )

    /** Target curve for the selected target on headphones (backward-compatible entry point). */
    fun targetDb(target: AutoEqTarget, style: AutoEqStyle, styleConfidence: Float): FloatArray =
        targetDb(AutoEqCategory.HEADPHONES, target, style, styleConfidence)

    /**
     * Target curve for the selected category and target: the category house
     * curve plus the selected target curve. Low-confidence styles fall back to
     * Neutral (only the category curve remains). The policy applies intensity
     * and the dB range cap on top.
     */
    fun targetDb(
        category: AutoEqCategory,
        target: AutoEqTarget,
        style: AutoEqStyle,
        styleConfidence: Float,
    ): FloatArray {
        val base = when (target) {
            AutoEqTarget.NEUTRAL -> FloatArray(AutoEqTuning.BANDS)
            AutoEqTarget.WARM -> WARM
            AutoEqTarget.BRIGHT -> BRIGHT
            AutoEqTarget.BASSY -> BASSY
            AutoEqTarget.BY_STYLE -> {
                if (styleConfidence < AutoEqTuning.MIN_STYLE_CONFIDENCE) {
                    FloatArray(AutoEqTuning.BANDS)
                } else {
                    STYLE_CURVES[style] ?: FloatArray(AutoEqTuning.BANDS)
                }
            }
        }
        val house = CATEGORY_CURVES[category] ?: FloatArray(AutoEqTuning.BANDS)
        return FloatArray(AutoEqTuning.BANDS) { i -> base[i] + house[i] }
    }

    fun styleCurve(style: AutoEqStyle): FloatArray = (STYLE_CURVES[style] ?: FloatArray(AutoEqTuning.BANDS)).copyOf()
}

/**
 * Resolves a listening style from track metadata first, then from a nearest
 * centroid match of tonal balance plus BPM and energy. No model is loaded; a
 * future classifier can replace the inputs later.
 */
object StyleResolver {

    private data class Centroid(
        val style: AutoEqStyle,
        val tonalDb: FloatArray,
        val bpm: Float,
        val energy: Float,
        val vocal: Float,
    )

    private val centroids = listOf(
        Centroid(
            AutoEqStyle.HIP_HOP_ELECTRONIC,
            floatArrayOf(7f, 6f, 4f, 1f, 0f, -0.5f, -0.5f, 0f, 1f, 1.5f),
            bpm = 120f,
            energy = 0.72f,
            vocal = 0.2f,
        ),
        Centroid(
            AutoEqStyle.ROCK_METAL,
            floatArrayOf(2f, 2f, 1f, 0f, 0.5f, 1f, 2f, 2.5f, 2f, 1f),
            bpm = 140f,
            energy = 0.85f,
            vocal = 0.3f,
        ),
        Centroid(
            AutoEqStyle.POP,
            floatArrayOf(2f, 2f, 1f, 0f, 0f, 0.5f, 1.5f, 1.5f, 1f, 0.5f),
            bpm = 105f,
            energy = 0.65f,
            vocal = 0.5f,
        ),
        Centroid(
            AutoEqStyle.ACOUSTIC_JAZZ_CLASSICAL,
            floatArrayOf(-2f, -2f, -1f, 0f, 0.5f, 0.5f, 0f, 0.5f, 0f, -1f),
            bpm = 80f,
            energy = 0.35f,
            vocal = 0.2f,
        ),
        Centroid(
            AutoEqStyle.VOCAL_SPEECH,
            floatArrayOf(-5f, -4f, -2f, 1f, 3f, 4f, 4f, 2f, 0f, -2f),
            bpm = 90f,
            energy = 0.4f,
            vocal = 0.85f,
        ),
    )

    private val GENRE_MAP: List<Pair<List<String>, AutoEqStyle>> = listOf(
        listOf(
            "hip-hop", "hip hop", "rap", "trap", "electronic", "edm", "dance", "house",
            "techno", "trance", "dubstep", "drum and bass", "dnb", "synthwave", "techno",
        ) to AutoEqStyle.HIP_HOP_ELECTRONIC,
        listOf(
            "rock", "metal", "punk", "grunge", "hardcore", "alternative", "emo", "metalcore",
        ) to AutoEqStyle.ROCK_METAL,
        listOf(
            "pop", "r&b", "rnb", "k-pop", "j-pop", "indie pop", "dance pop", "synth pop",
        ) to AutoEqStyle.POP,
        listOf(
            "jazz", "classical", "acoustic", "folk", "blues", "country", "orchestra",
            "orchestral", "piano", "singer-songwriter", "ambient",
        ) to AutoEqStyle.ACOUSTIC_JAZZ_CLASSICAL,
        listOf(
            "vocal", "speech", "podcast", "audiobook", "talk", "spoken word", "interview",
        ) to AutoEqStyle.VOCAL_SPEECH,
    )

    /** Maps one genre/tag string, or returns null when no keyword matches. */
    fun styleForGenre(genre: String?): AutoEqStyle? {
        val lower = genre?.lowercase()?.trim().orEmpty()
        if (lower.isEmpty()) return null
        for ((keywords, style) in GENRE_MAP) {
            for (keyword in keywords) {
                if (lower == keyword || lower.contains(keyword)) return style
            }
        }
        return null
    }

    fun resolve(
        genre: String?,
        tonalDb: FloatArray?,
        bpm: Float?,
        energy: Float?,
        lowBandEnergy: Float? = null,
        vocalProbability: Float? = null,
    ): StyleMatch {
        val mapped = styleForGenre(genre)
        if (mapped != null) return StyleMatch(mapped, 0.9f)
        if (tonalDb == null || tonalDb.size < AutoEqTuning.BANDS) return StyleMatch()
        val relative = relative(tonalDb)

        var bestStyle = AutoEqStyle.NEUTRAL
        var bestDistance = Float.MAX_VALUE
        for (centroid in centroids) {
            val tonalRmse = sqrt(
                (0 until AutoEqTuning.BANDS).sumOf { i ->
                    val d = (relative[i] - centroid.tonalDb[i]).toDouble()
                    d * d
                } / AutoEqTuning.BANDS,
            ).toFloat()
            var distance = 0.70f * (tonalRmse / 9f).coerceAtMost(1f)
            if (bpm != null && bpm > 0f) {
                distance += 0.15f * (abs(bpm - centroid.bpm) / 70f).coerceAtMost(1f)
            } else {
                distance += 0.10f
            }
            if (energy != null) {
                distance += 0.10f * (abs(energy - centroid.energy) / 0.5f).coerceAtMost(1f)
            } else {
                distance += 0.05f
            }
            if (lowBandEnergy != null) {
                distance += 0.03f * (abs(lowBandEnergy - centroid.energy) / 0.5f).coerceAtMost(1f)
            }
            if (vocalProbability != null) {
                distance += 0.02f * abs(vocalProbability - centroid.vocal).coerceAtMost(1f)
            }
            if (distance < bestDistance) {
                bestDistance = distance
                bestStyle = centroid.style
            }
        }
        val confidence = (1f - bestDistance).coerceIn(0f, 1f)
        return if (confidence < AutoEqTuning.MIN_STYLE_CONFIDENCE) {
            StyleMatch(AutoEqStyle.NEUTRAL, confidence)
        } else {
            StyleMatch(bestStyle, confidence)
        }
    }

    private fun relative(values: FloatArray): FloatArray {
        var mean = 0f
        for (i in 0 until AutoEqTuning.BANDS) mean += values[i]
        mean /= AutoEqTuning.BANDS
        return FloatArray(AutoEqTuning.BANDS) { i -> values[i] - mean }
    }
}
