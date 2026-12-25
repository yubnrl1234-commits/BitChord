package com.music.bitchord.playback

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/** The four independent layers that make up the one equaliser curve. */
enum class EqLayer(val key: String) {
    HEADPHONE("headphone"),
    USER("user"),
    SONG("song"),
    LEARNED("learned"),
}

/** Which edit surface the user layer is showing. */
enum class UserEqMode { DYNAMIC, MANUAL }

/**
 * Layer 1: matched AutoEQ headphone correction for the active output device.
 * The bands stay here even while the layer is disabled so a toggle restores them.
 */
data class HeadphoneCorrectionLayer(
    val profileId: String? = null,
    val profileName: String? = null,
    val enabled: Boolean = false,
    val bands: List<EqBand> = emptyList(),
)

/**
 * Layer 2: the user's own EQ. Presets, the tone pad and the seven sliders edit
 * only this layer. [curveOverride] exists for callers that already built a
 * legacy [EqCurve] (for example a restored backup); normal edits use [mode],
 * [toneX]/[toneY]/[focused] and [bandGainsDb].
 */
data class UserEqLayer(
    val presetId: String = EqualizerPreset.FLAT.name,
    val mode: UserEqMode = UserEqMode.DYNAMIC,
    val toneX: Int = 0,
    val toneY: Int = 0,
    val focused: Boolean = false,
    val bandGainsDb: List<Float> = List(EqLayout.MANUAL_COUNT) { 0f },
    /** Fifteen-band graphic gains. Non-empty means this layer uses [EqGrid15]. */
    val grid15BandsDb: List<Float> = emptyList(),
    val enabled: Boolean = false,
    val curveOverride: EqCurve? = null,
)

/**
 * Layer 3: live per-song adaptation offsets on the ten octave centres. These
 * are never written back into the user layer or a saved preset.
 */
data class SongAdaptationLayer(
    val enabled: Boolean = false,
    val strengthPercent: Float = 50f,
    val offsetsDb: List<Float> = List(EqGrid15.BANDS) { 0f },
    val active: Boolean = false,
)

/** Layer 4: offsets learned for the active output device. */
data class LearnedTasteLayer(
    val enabled: Boolean = false,
    val offsetsDb: List<Float> = List(EqGrid15.BANDS) { 0f },
    val active: Boolean = false,
    val confidence: Float = 0f,
    val adjustmentCount: Int = 0,
)

/** Single source of truth for the whole equaliser. */
data class EqState(
    val headphone: HeadphoneCorrectionLayer = HeadphoneCorrectionLayer(),
    val user: UserEqLayer = UserEqLayer(),
    val song: SongAdaptationLayer = SongAdaptationLayer(),
    val learned: LearnedTasteLayer = LearnedTasteLayer(),
    val balance: Float = 0f,
)

/** Reported when the four layers together need more sections than the engine runs. */
data class EqApproximationInfo(
    val happened: Boolean = false,
    val originalBandCount: Int = 0,
    val outputBandCount: Int = 0,
    val maxErrorDb: Float = 0f,
    val documentedErrorBoundDb: Float = EqComposer.APPROXIMATION_ERROR_BOUND_DB,
    val withinDocumentedBound: Boolean = true,
    val summary: String = "",
)

/** One layer as the screen needs it: toggle state, short text and drawable curve. */
data class EqLayerInfo(
    val layer: EqLayer,
    val title: String,
    val description: String,
    val enabled: Boolean,
    val responseDb: List<Float>,
)

/**
 * Composed equaliser state for both the audio engine and the UI. [combinedDb]
 * is the sum of the layer responses before pre-amp; [appliedDb] adds [preampDb]
 * and is what the cascade actually realises. [curve] is the exact object handed
 * to the audio engine.
 */
data class EffectiveEq(
    val gridHz: List<Float> = emptyList(),
    val combinedDb: List<Float> = emptyList(),
    val appliedDb: List<Float> = emptyList(),
    val headphoneDb: List<Float> = emptyList(),
    val userDb: List<Float> = emptyList(),
    val songDb: List<Float> = emptyList(),
    val learnedDb: List<Float> = emptyList(),
    val headphoneEnabled: Boolean = false,
    val userEnabled: Boolean = false,
    val songEnabled: Boolean = false,
    val learnedEnabled: Boolean = false,
    val layers: List<EqLayerInfo> = emptyList(),
    val preampDb: Float = 0f,
    val bands: List<EqBand> = emptyList(),
    val bandCount: Int = 0,
    val maxBands: Int = ParametricEq.MAX_EQ_BANDS,
    val approximation: EqApproximationInfo = EqApproximationInfo(),
    val presetNotice: String = EqComposer.PRESET_NOTICE,
    val resetNotice: String = EqComposer.RESET_NOTICE,
    val curve: EqCurve = EqCurve.FLAT,
    /** True when the engine should run this curve (balance alone does not count). */
    val enabled: Boolean = false,
    /** True when only the user layer is active, so the legacy curve is kept exactly. */
    val legacyOnly: Boolean = false,
    val state: EqState = EqState(),
)

/**
 * Pure composition of the four layers.
 *
 * Decibel responses add exactly across cascaded filters, so the combined curve
 * is the sum of the layer curves. The auto pre-amp is the negative of the
 * largest positive gain of the total response, which keeps every combination
 * at or below unity. When all layers except the legacy user layer are off or
 * empty, the legacy [EqCurve] (including its historic half-makeup pre-amp) is
 * returned unchanged so existing saved settings sound identical after upgrade.
 *
 * The cascade supports [ParametricEq.MAX_EQ_BANDS] sections. If enabled layers
 * together need more, nearby bands are merged greedily until the list fits.\n * Live song adaptation and learned taste are 15 dB offsets on [EqGrid15], added\n * to the user layer's gains, so they add no sections of their own.
 * The approximation reports its band counts and maximum response error against
 * [APPROXIMATION_ERROR_BOUND_DB]; bands are never dropped silently. Bands whose
 * gain is below 0.01 dB are omitted because they are neutral by definition.
 *
 * This runs on the control side only; the audio path reads the finished
 * [EffectiveEq.curve].
 */
object EqComposer {

    /** Fixed log-frequency grid, 20 Hz to 20 kHz. */
    const val GRID_POINTS = 96
    val GRID_HZ: List<Float> = List(GRID_POINTS) { point ->
        val fraction = point.toDouble() / (GRID_POINTS - 1).toDouble()
        (20.0 * 1000.0.pow(fraction)).toFloat()
    }

    /** Documented maximum error used to flag a band approximation as out of bound. */
    const val APPROXIMATION_ERROR_BOUND_DB = 3.0f

    const val PRESET_NOTICE =
        "A preset changes only the User EQ layer. Headphone correction, song adaptation and learned taste stay as they are."
    const val RESET_NOTICE =
        "Resetting EQ changes only the User EQ layer. Headphone correction, song adaptation and learned taste are kept."

    private const val FLAT_BAND_DB = 0.01f
    private const val OCTAVE_Q = 1.0f

    /** The user layer's legacy curve, exactly as the old fixed-slot EQ built it. */
    fun userCurve(layer: UserEqLayer): EqCurve {
        layer.curveOverride?.let { return it }
        if (layer.grid15BandsDb.size >= EqGrid15.BANDS) return EqGrid15.curve(layer.grid15BandsDb)
        return when (layer.mode) {
            UserEqMode.MANUAL -> manualCurve(layer.bandGainsDb)
            UserEqMode.DYNAMIC -> toneCurve(layer.toneX, layer.toneY, layer.focused)
        }
    }

    /** Offsets as fifteen values on [EqGrid15]; legacy 10-value inputs interpolate. */
    fun offsets15(offsets: List<Float>): FloatArray {
        if (offsets.size == EqGrid15.BANDS) {
            return FloatArray(EqGrid15.BANDS) { offsets[it].coerceIn(-EqGrid15.RANGE_DB, EqGrid15.RANGE_DB) }
        }
        val source = FloatArray(ParametricEq.OCTAVE_CENTERS_HZ.size) { offsets.getOrElse(it) { 0f } }
        return EqGrid15.interpolateFrom10(source)
    }

    /** Fifteen peaking bands that realise offsets placed on the grid. */
    fun octaveOffsetBands(offsets: List<Float>): List<EqBand> {
        val values = offsets15(offsets)
        return EqGrid15.bands(values.toList())
    }

    private fun userGridGains(user: UserEqLayer, userCurve: EqCurve): FloatArray {
        if (!user.enabled) return FloatArray(EqGrid15.BANDS)
        if (user.grid15BandsDb.size >= EqGrid15.BANDS) {
            return FloatArray(EqGrid15.BANDS) {
                user.grid15BandsDb[it].coerceIn(-EqGrid15.RANGE_DB, EqGrid15.RANGE_DB)
            }
        }
        return EqGrid15.fitResponse(userCurve.bands()).toFloatArray()
    }

    fun compose(state: EqState): EffectiveEq {
        val headphoneBands = sanitizeNonFlat(state.headphone.bands)
        val userCurve = userCurve(state.user)
        val userGridGains = userGridGains(state.user, userCurve)
        val userCurveBands = sanitizeNonFlat(userCurve.bands())
        val songValues = offsets15(state.song.offsetsDb)
        val learnedValues = offsets15(state.learned.offsetsDb)
        val songGridBands = EqGrid15.bands(songValues.toList())
        val learnedGridBands = EqGrid15.bands(learnedValues.toList())

        val layerResponses = listOf(headphoneBands, userCurveBands, songGridBands, learnedGridBands).map { bands ->
            List(GRID_POINTS) { i -> ParametricEq.responseDb(bands, GRID_HZ[i]) }
        }
        val headphoneDb = layerResponses[0]
        val userDb = layerResponses[1]
        val songDb = layerResponses[2]
        val learnedDb = layerResponses[3]

        val headphoneOn = state.headphone.enabled && headphoneBands.isNotEmpty()
        val songOn = state.song.enabled &&
            songValues.indices.any { abs(songValues[it]) >= FLAT_BAND_DB }
        val learnedOn = state.learned.enabled &&
            learnedValues.indices.any { abs(learnedValues[it]) >= FLAT_BAND_DB }
        val legacyOnly = state.user.enabled && !headphoneOn && !songOn && !learnedOn

        val layers = listOf(
            EqLayerInfo(
                EqLayer.HEADPHONE,
                "Headphone correction",
                "AutoEQ profile matched to the active headphones. Presets and Reset never change it.",
                state.headphone.enabled,
                headphoneDb,
            ),
            EqLayerInfo(
                EqLayer.USER,
                "User EQ",
                "Presets, tone pad and band sliders. Only this layer is edited by those controls.",
                state.user.enabled,
                userDb,
            ),
            EqLayerInfo(
                EqLayer.SONG,
                "Song adaptation",
                "Live adjustment for the current song. It never writes into saved sliders or presets.",
                state.song.enabled,
                songDb,
            ),
            EqLayerInfo(
                EqLayer.LEARNED,
                "Learned taste",
                "Offsets learned for this output device. Presets and Reset keep this layer.",
                state.learned.enabled,
                learnedDb,
            ),
        )

        if (legacyOnly) {
            val legacyAllFlat = abs(userCurve.preampDb) < FLAT_BAND_DB &&
                (0 until userCurve.bandCount).all { abs(userCurve.bandGainsDb[it]) < FLAT_BAND_DB }
            if (legacyAllFlat) {
                val zeros = List(GRID_POINTS) { 0f }
                return EffectiveEq(
                    gridHz = GRID_HZ,
                    combinedDb = zeros,
                    appliedDb = zeros,
                    headphoneDb = headphoneDb,
                    userDb = userDb,
                    songDb = songDb,
                    learnedDb = learnedDb,
                    headphoneEnabled = state.headphone.enabled,
                    userEnabled = state.user.enabled,
                    songEnabled = state.song.enabled,
                    learnedEnabled = state.learned.enabled,
                    layers = layers,
                    preampDb = 0f,
                    bands = emptyList(),
                    bandCount = 0,
                    maxBands = ParametricEq.MAX_EQ_BANDS,
                    approximation = EqApproximationInfo(
                        happened = false,
                        originalBandCount = 0,
                        outputBandCount = 0,
                    ),
                    curve = EqCurve.FLAT,
                    enabled = state.user.enabled,
                    legacyOnly = true,
                    state = state,
                )
            }
            val legacyGrid = userDb
            return EffectiveEq(
                gridHz = GRID_HZ,
                combinedDb = legacyGrid,
                appliedDb = List(GRID_POINTS) { i -> legacyGrid[i] + userCurve.preampDb },
                headphoneDb = headphoneDb,
                userDb = userDb,
                songDb = songDb,
                learnedDb = learnedDb,
                headphoneEnabled = state.headphone.enabled,
                userEnabled = state.user.enabled,
                songEnabled = state.song.enabled,
                learnedEnabled = state.learned.enabled,
                layers = layers,
                preampDb = userCurve.preampDb,
                bands = userCurve.bands(),
                bandCount = userCurve.bandCount,
                maxBands = ParametricEq.MAX_EQ_BANDS,
                approximation = EqApproximationInfo(
                    happened = false,
                    originalBandCount = userCurve.bandCount,
                    outputBandCount = userCurve.bandCount,
                ),
                curve = userCurve,
                enabled = true,
                legacyOnly = true,
                state = state,
            )
        }

        // Live and learned layers are 15 dB offsets added to the user layer's
        // 15-grid gains; they do not add filters of their own.
        val combinedGridGains = FloatArray(EqGrid15.BANDS) { i ->
            var gain = userGridGains[i]
            if (state.song.enabled) gain += songValues[i]
            if (state.learned.enabled) gain += learnedValues[i]
            gain.coerceIn(-EqGrid15.RANGE_DB, EqGrid15.RANGE_DB)
        }
        val combinedGridBands = sanitizeNonFlat(EqGrid15.bands(combinedGridGains.toList()))
        val active = ArrayList<EqBand>()
        if (state.headphone.enabled) active.addAll(headphoneBands)
        active.addAll(combinedGridBands)
        val nonUserActive = active.size > combinedGridBands.size ||
            (combinedGridBands.isNotEmpty() && !state.user.enabled)

        val target = List(GRID_POINTS) { i ->
            (if (state.headphone.enabled) headphoneDb[i] else 0f) +
                (if (state.user.enabled) userDb[i] else 0f) +
                (if (state.song.enabled) songDb[i] else 0f) +
                (if (state.learned.enabled) learnedDb[i] else 0f)
        }

        val (finalBands, approximation) = capBands(active, target)
        val combined = if (finalBands.isEmpty()) {
            List(GRID_POINTS) { 0f }
        } else {
            List(GRID_POINTS) { i -> ParametricEq.responseDb(finalBands, GRID_HZ[i]) }
        }
        val preampDb = if (finalBands.isEmpty()) 0f else ParametricEq.autoPreampDb(finalBands)
        val applied = List(GRID_POINTS) { i -> combined[i] + preampDb }
        val curve = if (finalBands.isEmpty()) EqCurve.FLAT else EqCurve.ofBandsWithPreamp(finalBands, preampDb)
        val engineEnabled = state.user.enabled || nonUserActive

        return EffectiveEq(
            gridHz = GRID_HZ,
            combinedDb = combined,
            appliedDb = applied,
            headphoneDb = headphoneDb,
            userDb = userDb,
            songDb = songDb,
            learnedDb = learnedDb,
            headphoneEnabled = state.headphone.enabled,
            userEnabled = state.user.enabled,
            songEnabled = state.song.enabled,
            learnedEnabled = state.learned.enabled,
            layers = layers,
            preampDb = preampDb,
            bands = finalBands,
            bandCount = finalBands.size,
            maxBands = ParametricEq.MAX_EQ_BANDS,
            approximation = approximation,
            curve = curve,
            enabled = engineEnabled,
            legacyOnly = false,
            state = state,
        )
    }

    /**
     * Learner feedback for a manual slider change: the user layer's response
     * relative to the total curve at that moment. Non-user layers are
     * subtracted, so live song adaptation that was active when the slider moved
     * is not counted again as a learned offset.
     */
    fun manualUserFeedbackOctaveDb(state: EqState, newManualBandsDb: List<Float>): FloatArray {
        val updatedUser = if (newManualBandsDb.size >= EqGrid15.BANDS) {
            state.user.copy(
                mode = UserEqMode.MANUAL,
                grid15BandsDb = newManualBandsDb.take(EqGrid15.BANDS),
                curveOverride = null,
                enabled = true,
            )
        } else {
            state.user.copy(
                mode = UserEqMode.MANUAL,
                bandGainsDb = newManualBandsDb.toList(),
                grid15BandsDb = emptyList(),
                curveOverride = null,
                enabled = true,
            )
        }
        val updated = state.copy(user = updatedUser)
        // The user layer's own response; live song adaptation and learned
        // taste are separate offsets and never enter this feedback.
        val userBands = sanitizeNonFlat(userCurve(updated.user).bands())
        val centers = ParametricEq.OCTAVE_CENTERS_HZ
        val out = FloatArray(centers.size)
        for (i in centers.indices) {
            out[i] = ParametricEq.responseDb(userBands, centers[i])
        }
        return out
    }

    /** Linear interpolation of a response sampled on [GRID_HZ], on a log-frequency axis. */
    fun sampleLogGrid(responseDb: List<Float>, hz: Float): Float {
        if (responseDb.size < 2) return 0f
        val clamped = hz.coerceIn(20f, 20_000f)
        val pos = ln(clamped / 20.0) / ln(1000.0) * (responseDb.size - 1)
        val index = pos.toInt().coerceIn(0, responseDb.size - 2)
        val fraction = (pos - index).toFloat().coerceIn(0f, 1f)
        return responseDb[index] + (responseDb[index + 1] - responseDb[index]) * fraction
    }

    private fun sanitizeNonFlat(bands: List<EqBand>): List<EqBand> {
        if (bands.isEmpty()) return emptyList()
        val out = ArrayList<EqBand>(bands.size)
        for (band in bands) {
            val clean = ParametricEq.sanitize(band)
            if (abs(clean.gainDb) >= FLAT_BAND_DB) out.add(clean)
        }
        return out
    }

    private fun capBands(
        active: List<EqBand>,
        target: List<Float>,
    ): Pair<List<EqBand>, EqApproximationInfo> {
        if (active.size <= ParametricEq.MAX_EQ_BANDS) {
            return active to EqApproximationInfo(
                happened = false,
                originalBandCount = active.size,
                outputBandCount = active.size,
            )
        }
        val working = active.sortedBy { it.freqHz }.toMutableList()
        while (working.size > ParametricEq.MAX_EQ_BANDS) {
            var bestIndex = -1
            var bestError = Float.MAX_VALUE
            var bestBand: EqBand? = null
            for (i in 0 until working.size - 1) {
                val merged = mergeBands(working[i], working[i + 1])
                val candidate = ArrayList<EqBand>(working.size - 1)
                for (j in working.indices) {
                    when {
                        j == i -> Unit
                        j == i + 1 -> candidate.add(merged)
                        else -> candidate.add(working[j])
                    }
                }
                val error = maxGridError(candidate, target)
                if (error < bestError) {
                    bestError = error
                    bestIndex = i
                    bestBand = merged
                }
            }
            if (bestIndex < 0 || bestBand == null) break
            working.removeAt(bestIndex + 1)
            working.removeAt(bestIndex)
            working.add(bestIndex, bestBand)
        }
        val error = maxGridError(working, target)
        val within = error <= APPROXIMATION_ERROR_BOUND_DB + 1e-4f
        val summary = "Merged ${active.size} bands into ${working.size} sections; max curve error " +
            "${formatDb(error)} dB (documented bound ${formatDb(APPROXIMATION_ERROR_BOUND_DB)} dB)"
        return working to EqApproximationInfo(
            happened = true,
            originalBandCount = active.size,
            outputBandCount = working.size,
            maxErrorDb = error,
            documentedErrorBoundDb = APPROXIMATION_ERROR_BOUND_DB,
            withinDocumentedBound = within,
            summary = summary,
        )
    }

    private fun mergeBands(a: EqBand, b: EqBand): EqBand {
        val weightA = abs(a.gainDb) + 1e-4f
        val weightB = abs(b.gainDb) + 1e-4f
        val logFrequency = (ln(a.freqHz.toDouble()) * weightA + ln(b.freqHz.toDouble()) * weightB) /
            (weightA + weightB)
        val frequency = exp(logFrequency).toFloat()
            .coerceIn(ParametricEq.MIN_FREQ_HZ, ParametricEq.MAX_FREQ_HZ)
        val sameType = a.type == b.type
        val type = if (sameType) a.type else EqBandType.PEAK
        val q = if (sameType) (a.q * weightA + b.q * weightB) / (weightA + weightB) else OCTAVE_Q
        val gain = (a.gainDb + b.gainDb).coerceIn(-ParametricEq.MAX_GAIN_DB, ParametricEq.MAX_GAIN_DB)
        return EqBand(type, frequency, gain, q.coerceIn(ParametricEq.MIN_Q, ParametricEq.MAX_Q))
    }

    private fun maxGridError(bands: List<EqBand>, target: List<Float>): Float {
        var maxError = 0f
        for (i in target.indices) {
            val error = abs(ParametricEq.responseDb(bands, GRID_HZ[i]) - target[i])
            if (error > maxError) maxError = error
        }
        return maxError
    }

    private fun formatDb(value: Float): String {
        val rounded = (value * 100f).toInt() / 100f
        return rounded.toString()
    }
}
