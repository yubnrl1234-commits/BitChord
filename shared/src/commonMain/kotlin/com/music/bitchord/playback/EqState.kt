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

/** Which macro the user layer is driven by. Both act on the 15-band grid. */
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
 * Layer 2: the user's own EQ on the single 15-band model.
 *
 * [grid15BandsDb] holds the fifteen graphic gains. [advancedBands], when not
 * empty, replaces the fixed grid with free parametric bands (Advanced mode).
 * [toneX]/[toneY]/[focused] drive the Dynamic macro: the tone pad computes a
 * separate smooth tilt/contour offset curve across the fifteen bands and never
 * writes into [grid15BandsDb], so presets and sliders keep their values when
 * the puck moves.
 */
data class UserEqLayer(
    val presetId: String = EqualizerPreset.FLAT.name,
    val mode: UserEqMode = UserEqMode.DYNAMIC,
    val toneX: Int = 0,
    val toneY: Int = 0,
    val focused: Boolean = false,
    val grid15BandsDb: List<Float> = List(EqGrid15.BANDS) { 0f },
    val advancedBands: List<EqBand> = emptyList(),
    val enabled: Boolean = false,
)

/**
 * Layer 3: live per-song adaptation offsets on the fifteen-band grid. These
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
    /** The tone macro's own 15-band contribution, separate from user slider gains. */
    val toneDb: List<Float> = emptyList(),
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
    val state: EqState = EqState(),
)

/**
 * Pure composition of the four layers on the single 15-band model.
 *
 * Decibel responses add exactly across cascaded filters, so the combined curve
 * is the sum of the layer curves. The auto pre-amp is the negative of the
 * largest positive gain of the total summed response, which keeps every
 * combination at or below unity. The user layer is either the tone macro
 * (Dynamic), the fifteen graphic gains (Manual) or the free parametric bands
 * of Advanced mode; presets and sliders are one list of gains on [EqGrid15].
 *
 * The cascade supports [ParametricEq.MAX_EQ_BANDS] sections. If enabled layers
 * together need more, nearby bands are merged greedily until the list fits.
 * Live song adaptation and learned taste are offsets on [EqGrid15], added to
 * the user layer's gains in graphic mode, so they add no sections of their own.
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

    /** The user layer's bands on the single model: tone macro, grid or Advanced bands. */
    fun userBands(layer: UserEqLayer): List<EqBand> {
        if (layer.advancedBands.isNotEmpty()) return ParametricEq.sanitizeAll(layer.advancedBands)
        if (layer.mode == UserEqMode.DYNAMIC) {
            return EqGrid15.bands(TonePad.gains(layer.toneX, layer.toneY, layer.focused))
        }
        return EqGrid15.bands(layer.grid15BandsDb)
    }

    /** The user layer's curve on the single 15-band model. */
    fun userCurve(layer: UserEqLayer): EqCurve = EqCurve.ofBands(userBands(layer))

    /** The tone macro as its own fifteen gains, whether or not Dynamic is driving. */
    fun toneGains(layer: UserEqLayer): List<Float> =
        EqGrid15.sanitizeGains(TonePad.gains(layer.toneX, layer.toneY, layer.focused))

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

    fun compose(state: EqState): EffectiveEq {
        val headphoneBands = sanitizeNonFlat(state.headphone.bands)
        val userLayerBands = sanitizeNonFlat(userBands(state.user))
        val toneGains = toneGains(state.user)
        val toneBands = sanitizeNonFlat(EqGrid15.bands(toneGains))
        val songValues = offsets15(state.song.offsetsDb)
        val learnedValues = offsets15(state.learned.offsetsDb)
        val songGridBands = EqGrid15.bands(songValues.toList())
        val learnedGridBands = EqGrid15.bands(learnedValues.toList())

        val layerResponses = listOf(headphoneBands, userLayerBands, songGridBands, learnedGridBands).map { bands ->
            List(GRID_POINTS) { i -> ParametricEq.responseDb(bands, GRID_HZ[i]) }
        }
        val headphoneDb = layerResponses[0]
        val userDb = layerResponses[1]
        val toneDb = List(GRID_POINTS) { i -> ParametricEq.responseDb(toneBands, GRID_HZ[i]) }
        val songDb = layerResponses[2]
        val learnedDb = layerResponses[3]

        val headphoneOn = state.headphone.enabled && headphoneBands.isNotEmpty()
        val songOn = state.song.enabled &&
            songValues.indices.any { abs(songValues[it]) >= FLAT_BAND_DB }
        val learnedOn = state.learned.enabled &&
            learnedValues.indices.any { abs(learnedValues[it]) >= FLAT_BAND_DB }
        val userOn = state.user.enabled
        val userFlat = userLayerBands.isEmpty() && !userOn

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
                "Presets, tone pad and 15-band sliders. Only this layer is edited by those controls.",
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

        val advanced = state.user.advancedBands.isNotEmpty()
        val active = ArrayList<EqBand>()
        if (state.headphone.enabled) active.addAll(headphoneBands)
        if (advanced) {
            if (userOn) active.addAll(userLayerBands)
            // Song and learned offsets are added as one extra grid only when
            // Advanced bands are in use; graphic mode folds them into the grid.
            if (songOn || learnedOn) {
                val extra = FloatArray(EqGrid15.BANDS) { i ->
                    var gain = 0f
                    if (state.song.enabled) gain += songValues[i]
                    if (state.learned.enabled) gain += learnedValues[i]
                    gain.coerceIn(-EqGrid15.RANGE_DB, EqGrid15.RANGE_DB)
                }
                active.addAll(sanitizeNonFlat(EqGrid15.bands(extra.toList())))
            }
        } else {
            val userGridGains = when {
                state.user.mode == UserEqMode.DYNAMIC -> toneGains
                else -> EqGrid15.sanitizeGains(state.user.grid15BandsDb)
            }
            val combinedGridGains = FloatArray(EqGrid15.BANDS) { i ->
                var gain = if (userOn) userGridGains[i] else 0f
                if (state.song.enabled && songOn) gain += songValues[i]
                if (state.learned.enabled && learnedOn) gain += learnedValues[i]
                gain.coerceIn(-EqGrid15.RANGE_DB, EqGrid15.RANGE_DB)
            }
            if (userOn || songOn || learnedOn) {
                active.addAll(sanitizeNonFlat(EqGrid15.bands(combinedGridGains.toList())))
            }
        }

        val target = List(GRID_POINTS) { i ->
            (if (state.headphone.enabled) headphoneDb[i] else 0f) +
                (if (userOn) userDb[i] else 0f) +
                (if (state.song.enabled && songOn) songDb[i] else 0f) +
                (if (state.learned.enabled && learnedOn) learnedDb[i] else 0f)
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
        val engineEnabled = userOn || headphoneOn || songOn || learnedOn

        return EffectiveEq(
            gridHz = GRID_HZ,
            combinedDb = combined,
            appliedDb = applied,
            headphoneDb = headphoneDb,
            userDb = userDb,
            toneDb = toneDb,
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
        val updatedUser = state.user.copy(
            mode = UserEqMode.MANUAL,
            grid15BandsDb = EqGrid15.sanitizeGains(newManualBandsDb),
            advancedBands = emptyList(),
            enabled = true,
        )
        val updated = state.copy(user = updatedUser)
        // The user layer's own response; live song adaptation and learned
        // taste are separate offsets and never enter this feedback.
        val userBands = sanitizeNonFlat(userBands(updated.user))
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
