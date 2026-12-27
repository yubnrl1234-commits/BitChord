package com.music.bitchord.playback.engine

import kotlinx.serialization.Serializable
import com.music.bitchord.playback.EqGrid15
import kotlin.math.abs
import kotlin.math.exp

/** Signal types that feed the per-device taste learner. */
enum class TasteSignal {
    /** A manual EQ slider change: strong ground truth. */
    MANUAL_EQ,
    /** Auto-EQ was explicitly switched off: decays learned intensity. */
    AUTO_EQ_OFF,
    /** A track was finished (>60%) without touching EQ: tiny confidence update. */
    TRACK_COMPLETED,
    /** Volume dropped within 5 s of an automatic EQ change: weak signal. */
    VOLUME_DROP,
}

/** Persisted per-device learner state. */
@Serializable
data class DeviceTasteState(
    val schemaVersion: Int = DeviceTasteState.SCHEMA_VERSION,
    val deviceKey: String,
    val weights: List<Float>,
    val covariance: List<Float>,
    val sampleCount: Int,
    val adjustmentCount: Int,
    val confidence: Float,
    val lastAutoEqChangeMs: Long = -1L,
    val lastVolumeDropAppliedMs: Long = -1L,
) {
    companion object {
        /** v2: 15 bands on [EqGrid15]. v1 (10 octave bands) migrates on load. */
        const val SCHEMA_VERSION = 2
    }
}

/** Learned offsets ready to be applied on top of a device's AutoEQ baseline. */
data class LearnedOffsets(
    val active: Boolean,
    val offsetsDb: FloatArray,
    val adjustmentCount: Int,
    val confidence: Float,
    val sampleCount: Int,
) {
    fun copy(): LearnedOffsets = LearnedOffsets(
        active,
        offsetsDb.copyOf(),
        adjustmentCount,
        confidence,
        sampleCount,
    )
}

/**
 * Per-device online ridge regression learner.
 *
 * Recursive least squares with a forgetting factor maps a 16-element feature
 * vector ([tonal vector of 15 grid bands] + bias) to 15 band offsets. Integer/float
 * precision: weights and covariance are computed in Double for stability and
 * stored as Float in the persisted JSON. A model owns roughly 1 KB of numbers
 * (well under the 2 MB per-device budget) and is isolated by [deviceKey]: one
 * model never reads or writes another device's state.
 *
 * Signals:
 * - Manual EQ change: strong ground truth (weight 1.0), increments the
 *   adjustment count and confidence.
 * - Auto-EQ explicitly off: decays confidence/intensity.
 * - Finishing a track without EQ changes: tiny confidence raise, weights move
 *   by at most an epsilon.
 * - Volume drop within 5 s of an automatic EQ change: small corrective update;
 *   ignored otherwise.
 *
 * Learned offsets are applied only after [MIN_SAMPLES_FOR_APPLY] samples,
 * scaled by confidence and hard-clamped to +/-[MAX_OFFSET_DB] (3 dB).
 *
 * Car profiles use this exact model with the schema unchanged and are isolated
 * by deviceKey, like every other device. Extension point for a cheap
 * per-profile context bucket (for example driving speed): a future schema
 * version can append context features to [FEATURES] and multiply the feature
 * vector by a bucket indicator; speed context is intentionally not collected
 * yet, so no persisted field is added now.
 */
class DeviceTasteModel(val deviceKey: String) {

    /** Flattened 15 x 16 weight matrix, row-major per output band. */
    private val weights = DoubleArray(OUTPUTS * FEATURES)
    /** 16 x 16 inverse covariance matrix. */
    private val covariance = DoubleArray(FEATURES * FEATURES) { i ->
        val row = i / FEATURES
        val col = i % FEATURES
        if (row == col) INITIAL_COVARIANCE else 0.0
    }

    var sampleCount: Int = 0
        private set
    var adjustmentCount: Int = 0
        private set
    var confidence: Float = 0f
        private set
    private var lastAutoEqChangeMs: Long = -1L
    private var lastVolumeDropAppliedMs: Long = -1L

    /** Estimated persisted footprint in bytes. */
    val estimatedBytes: Int
        get() = (weights.size + covariance.size) * Float.SIZE_BYTES + 128

    /** Strong ground truth: the listener moved a manual EQ band. */
    fun onManualEqChange(tonalVector: FloatArray, targetOffsetsDb: FloatArray) {
        val features = buildFeatures(tonalVector)
        val target = DoubleArray(OUTPUTS) { i ->
            targetOffsetsDb.getOrElse(i) { 0f }.toDouble().coerceIn(-MAX_OFFSET_DB.toDouble(), MAX_OFFSET_DB.toDouble())
        }
        rlsUpdate(features, target, weight = 1.0, lambda = FORGETTING_FACTOR)
        sampleCount++
        adjustmentCount++
        confidence = (confidence + CONFIDENCE_PER_ADJUSTMENT).coerceAtMost(1f)
    }

    /** Explicitly turning Auto-EQ off decays the learned intensity. */
    fun onAutoEqDisabled() {
        confidence = (confidence * AUTO_EQ_OFF_DECAY).coerceAtLeast(0f)
    }

    /**
     * Track finished (>60%) without touching EQ: a very small update. The
     * target is the model's own current prediction, so the residual is zero
     * and weights do not move; confidence may rise slightly.
     */
    fun onTrackCompleted(tonalVector: FloatArray) {
        val features = buildFeatures(tonalVector)
        val prediction = DoubleArray(OUTPUTS)
        dotProducts(features, prediction)
        val before = weights.copyOf()
        rlsUpdate(features, prediction, weight = TRACK_COMPLETED_WEIGHT, lambda = FORGETTING_FACTOR)
        // Guarantee the tiny-update contract even against floating-point noise.
        for (i in weights.indices) {
            val delta = weights[i] - before[i]
            if (abs(delta) > TRACK_COMPLETED_MAX_DELTA) {
                weights[i] = before[i] + if (delta > 0) TRACK_COMPLETED_MAX_DELTA else -TRACK_COMPLETED_MAX_DELTA
            }
        }
        sampleCount++
        confidence = (confidence + CONFIDENCE_PER_TRACK).coerceAtMost(1f)
    }

    /** Records that the automatic EQ changed at [nowMs]. */
    fun onAutomaticEqChange(nowMs: Long) {
        lastAutoEqChangeMs = nowMs
    }

    /**
     * A volume drop only counts when it happens within [VOLUME_DROP_WINDOW_MS]
     * (5 s) of the last automatic EQ change, and only once per automatic change.
     * Returns true when the signal was accepted.
     */
    fun onVolumeDrop(nowMs: Long, tonalVector: FloatArray): Boolean {
        if (lastAutoEqChangeMs < 0L) return false
        val elapsed = nowMs - lastAutoEqChangeMs
        if (elapsed < 0L || elapsed > VOLUME_DROP_WINDOW_MS) return false
        if (lastVolumeDropAppliedMs == lastAutoEqChangeMs) return false
        lastVolumeDropAppliedMs = lastAutoEqChangeMs
        val features = buildFeatures(tonalVector)
        val prediction = DoubleArray(OUTPUTS)
        dotProducts(features, prediction)
        // Treat a volume drop as weak evidence that the correction is a little too strong.
        val target = DoubleArray(OUTPUTS) { prediction[it] * VOLUME_DROP_SHRINK }
        rlsUpdate(features, target, weight = VOLUME_DROP_WEIGHT, lambda = FORGETTING_FACTOR)
        sampleCount++
        return true
    }

    /**
     * Predicts band offsets for [tonalVector], scaled by confidence and clamped
     * to +/-3 dB. Returns inactive offsets until the minimum sample count is
     * reached.
     */
    fun predictOffsets(tonalVector: FloatArray): LearnedOffsets {
        val out = FloatArray(OUTPUTS)
        val active = sampleCount >= MIN_SAMPLES_FOR_APPLY && confidence > 0f
        if (active) {
            val features = buildFeatures(tonalVector)
            val raw = DoubleArray(OUTPUTS)
            dotProducts(features, raw)
            for (i in 0 until OUTPUTS) {
                out[i] = (raw[i] * confidence)
                    .toFloat()
                    .coerceIn(-MAX_OFFSET_DB, MAX_OFFSET_DB)
            }
        }
        return LearnedOffsets(
            active = active,
            offsetsDb = out,
            adjustmentCount = adjustmentCount,
            confidence = confidence,
            sampleCount = sampleCount,
        )
    }

    /** Current raw weights (test/debug view). */
    internal fun weightsCopy(): FloatArray = FloatArray(weights.size) { weights[it].toFloat() }

    fun reset() {
        weights.fill(0.0)
        for (i in covariance.indices) {
            val row = i / FEATURES
            val col = i % FEATURES
            covariance[i] = if (row == col) INITIAL_COVARIANCE else 0.0
        }
        sampleCount = 0
        adjustmentCount = 0
        confidence = 0f
        lastAutoEqChangeMs = -1L
        lastVolumeDropAppliedMs = -1L
    }

    fun exportState(): DeviceTasteState = DeviceTasteState(
        schemaVersion = DeviceTasteState.SCHEMA_VERSION,
        deviceKey = deviceKey,
        weights = List(weights.size) { weights[it].toFloat() },
        covariance = List(covariance.size) { covariance[it].toFloat() },
        sampleCount = sampleCount,
        adjustmentCount = adjustmentCount,
        confidence = confidence,
        lastAutoEqChangeMs = lastAutoEqChangeMs,
        lastVolumeDropAppliedMs = lastVolumeDropAppliedMs,
    )

    /**
     * Restores persisted state. Ignores states for another device, corrupt
     * arrays or an unknown schema. Version 1 (10 octave bands) is migrated by
     * log-frequency interpolation onto [EqGrid15]; a failed migration returns
     * false so the caller can reset just that device.
     */
    fun restore(state: DeviceTasteState): Boolean {
        if (state.deviceKey != deviceKey) return false
        val migrated: DeviceTasteState? = try {
            when (state.schemaVersion) {
                DeviceTasteState.SCHEMA_VERSION -> {
                    if (state.weights.size != weights.size || state.covariance.size != covariance.size) {
                        null
                    } else if (!allFinite(state.weights) || !allFinite(state.covariance)) {
                        null
                    } else {
                        state
                    }
                }
                1 -> migrateV1(state)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
        if (migrated == null) return false
        for (i in weights.indices) weights[i] = migrated.weights[i].toDouble()
        for (i in covariance.indices) covariance[i] = migrated.covariance[i].toDouble()
        sampleCount = migrated.sampleCount.coerceAtLeast(0)
        adjustmentCount = migrated.adjustmentCount.coerceAtLeast(0)
        confidence = if (migrated.confidence.isFinite()) migrated.confidence.coerceIn(0f, 1f) else 0f
        lastAutoEqChangeMs = migrated.lastAutoEqChangeMs
        lastVolumeDropAppliedMs = migrated.lastVolumeDropAppliedMs
        return true
    }

    private fun allFinite(values: List<Float>): Boolean = values.all { it.isFinite() }

    /** v1 10-band weights/covariance interpolated onto the 15-band grid. */
    private fun migrateV1(state: DeviceTasteState): DeviceTasteState? {
        val oldBands = 10
        val oldFeatures = 11
        val oldBias = 10
        if (state.weights.size != oldBands * oldFeatures) return null
        if (state.covariance.size != oldFeatures * oldFeatures) return null
        if (!allFinite(state.weights) || !allFinite(state.covariance)) return null

        val w = EqGrid15.interpolationWeightsFrom10()
        val oldFeatureMap = Array(FEATURES) { f ->
            DoubleArray(oldFeatures) { old ->
                if (f < BANDS && old < oldBias) w[f][old].toDouble() else if (f == BIAS_INDEX && old == oldBias) 1.0 else 0.0
            }
        }
        val newWeights = DoubleArray(OUTPUTS * FEATURES)
        for (outNew in 0 until OUTPUTS) {
            for (fNew in 0 until FEATURES) {
                var sum = 0.0
                for (outOld in 0 until oldBands) {
                    val outWeight = w[outNew][outOld].toDouble()
                    if (outWeight == 0.0) continue
                    var inner = 0.0
                    for (fOld in 0 until oldFeatures) {
                        val fw = oldFeatureMap[fNew][fOld]
                        if (fw != 0.0) inner += fw * state.weights[outOld * oldFeatures + fOld]
                    }
                    sum += outWeight * inner
                }
                if (!sum.isFinite()) return null
                newWeights[outNew * FEATURES + fNew] = sum
            }
        }
        val newCov = DoubleArray(FEATURES * FEATURES)
        for (a in 0 until FEATURES) {
            for (b in 0 until FEATURES) {
                var sum = 0.0
                for (oa in 0 until oldFeatures) {
                    val wa = oldFeatureMap[a][oa]
                    if (wa == 0.0) continue
                    for (ob in 0 until oldFeatures) {
                        val wb = oldFeatureMap[b][ob]
                        if (wb != 0.0) sum += wa * wb * state.covariance[oa * oldFeatures + ob]
                    }
                }
                if (!sum.isFinite()) return null
                newCov[a * FEATURES + b] = sum
            }
        }
        return DeviceTasteState(
            schemaVersion = DeviceTasteState.SCHEMA_VERSION,
            deviceKey = state.deviceKey,
            weights = newWeights.map { it.toFloat() },
            covariance = newCov.map { it.toFloat() },
            sampleCount = state.sampleCount,
            adjustmentCount = state.adjustmentCount,
            confidence = state.confidence,
            lastAutoEqChangeMs = state.lastAutoEqChangeMs,
            lastVolumeDropAppliedMs = state.lastVolumeDropAppliedMs,
        )
    }

    // ---- RLS core ----------------------------------------------------------

    private fun buildFeatures(tonalVector: FloatArray): DoubleArray {
        val x = DoubleArray(FEATURES)
        for (i in 0 until BANDS) {
            x[i] = tonalVector.getOrElse(i) { 0f }.toDouble().coerceIn(-60.0, 60.0)
        }
        x[BIAS_INDEX] = 1.0
        return x
    }

    private fun dotProducts(features: DoubleArray, out: DoubleArray) {
        for (o in 0 until OUTPUTS) {
            var sum = 0.0
            val base = o * FEATURES
            for (f in 0 until FEATURES) sum += weights[base + f] * features[f]
            out[o] = sum
        }
    }

    /**
     * Weighted recursive least squares with forgetting.
     * Measurement noise R = 1 / weight, so a weight of 1 is ordinary RLS and
     * tiny weights produce correspondingly tiny parameter steps.
     */
    private fun rlsUpdate(features: DoubleArray, target: DoubleArray, weight: Double, lambda: Double) {
        val w = weight.coerceAtLeast(1e-6)
        val px = DoubleArray(FEATURES)
        for (row in 0 until FEATURES) {
            var sum = 0.0
            val base = row * FEATURES
            for (col in 0 until FEATURES) sum += covariance[base + col] * features[col]
            px[row] = sum
        }
        var xPx = 0.0
        for (i in 0 until FEATURES) xPx += features[i] * px[i]
        val denom = lambda / w + xPx
        if (denom <= 0.0 || !denom.isFinite()) return
        val k = DoubleArray(FEATURES) { px[it] / denom }

        for (o in 0 until OUTPUTS) {
            val base = o * FEATURES
            var predicted = 0.0
            for (f in 0 until FEATURES) predicted += weights[base + f] * features[f]
            val residual = target[o] - predicted
            for (f in 0 until FEATURES) weights[base + f] += k[f] * residual
        }

        // Covariance update: P <- (P - k * (x^T P)) / lambda
        val xP = DoubleArray(FEATURES)
        for (col in 0 until FEATURES) {
            var sum = 0.0
            for (row in 0 until FEATURES) sum += features[row] * covariance[row * FEATURES + col]
            xP[col] = sum
        }
        for (row in 0 until FEATURES) {
            val base = row * FEATURES
            for (col in 0 until FEATURES) {
                covariance[base + col] = (covariance[base + col] - k[row] * xP[col]) / lambda
            }
        }
        // Keep covariance bounded so long sessions cannot overflow.
        for (i in covariance.indices) {
            val v = covariance[i]
            if (!v.isFinite()) {
                covariance.fill(0.0)
                for (d in 0 until FEATURES) covariance[d * FEATURES + d] = INITIAL_COVARIANCE
                return
            }
            if (abs(v) > MAX_COVARIANCE) covariance[i] = if (v > 0) MAX_COVARIANCE else -MAX_COVARIANCE
        }
    }

    companion object {
        const val BANDS = EqGrid15.BANDS
        const val FEATURES = BANDS + 1
        const val OUTPUTS = BANDS
        const val MIN_SAMPLES_FOR_APPLY = 5
        const val MAX_OFFSET_DB = 3f
        const val MAX_STORAGE_BYTES = 2 * 1024 * 1024
        const val VOLUME_DROP_WINDOW_MS = 5_000L

        private const val BIAS_INDEX = BANDS
        private const val FORGETTING_FACTOR = 0.995
        private const val INITIAL_COVARIANCE = 10.0
        private const val MAX_COVARIANCE = 1_000.0
        private const val CONFIDENCE_PER_ADJUSTMENT = 0.18f
        private const val CONFIDENCE_PER_TRACK = 0.01f
        private const val AUTO_EQ_OFF_DECAY = 0.7f
        private const val TRACK_COMPLETED_WEIGHT = 1e-4
        private const val TRACK_COMPLETED_MAX_DELTA = 1e-5
        private const val VOLUME_DROP_WEIGHT = 0.05
        private const val VOLUME_DROP_SHRINK = 0.8
    }
}

/** Keeps one [DeviceTasteModel] per deviceKey, isolated from each other. */
class DeviceTasteRegistry {
    private val models = LinkedHashMap<String, DeviceTasteModel>()

    fun modelFor(deviceKey: String): DeviceTasteModel =
        models.getOrPut(deviceKey) { DeviceTasteModel(deviceKey) }

    fun peek(deviceKey: String): DeviceTasteModel? = models[deviceKey]

    fun resetDevice(deviceKey: String) {
        models[deviceKey]?.reset()
    }

    fun all(): Map<String, DeviceTasteModel> = models.toMap()
}
