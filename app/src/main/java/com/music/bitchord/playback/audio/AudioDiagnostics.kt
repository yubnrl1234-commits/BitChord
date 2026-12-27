package com.music.bitchord.playback.audio

import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.roundToInt

/**
 * Audio-thread telemetry for one DspChain.
 *
 * Every field the audio thread writes is a preallocated array slot or a
 * volatile primitive written in place: [DspChain.process] never allocates.
 * The UI reads a copy through [AudioDiagnostics.report] on its own thread.
 */
class DspMetrics(val stageCount: Int) {
    val stageTotalNanos = AtomicLongArray(stageCount)
    val stageWorstNanos = AtomicLongArray(stageCount)
    val stageBlocks = AtomicLongArray(stageCount)
    val chainTotalNanos = AtomicLong()
    val chainWorstNanos = AtomicLong()
    val chainBlocks = AtomicLong()
    val overSamples = AtomicLong()
    val stageFailed = AtomicIntegerArray(stageCount)

    @Volatile var sampleRate: Int = 0
    @Volatile var lastBlockFrames: Int = 0
    @Volatile var budgetNanos: Long = 0L
    @Volatile var limiterReductionDb: Float = 0f
    @Volatile var limiterMaxReductionDb: Float = 0f
    @Volatile var qualityReductionMask: Int = 0
    @Volatile var adaptiveBlocksOverBudget: Int = 0

    private var overBudgetRun = 0

    fun reset(stageCount: Int) {
        for (i in 0 until stageCount) {
            stageTotalNanos.set(i, 0L)
            stageWorstNanos.set(i, 0L)
            stageBlocks.set(i, 0L)
            stageFailed.set(i, 0)
        }
        chainTotalNanos.set(0L)
        chainWorstNanos.set(0L)
        chainBlocks.set(0L)
        overSamples.set(0L)
        limiterReductionDb = 0f
        limiterMaxReductionDb = 0f
        adaptiveBlocksOverBudget = 0
        overBudgetRun = 0
    }

    fun resetCountersForTest() {
        overSamples.set(0L)
        limiterMaxReductionDb = 0f
        chainTotalNanos.set(0L)
        chainWorstNanos.set(0L)
        chainBlocks.set(0L)
        for (i in 0 until stageCount) {
            stageTotalNanos.set(i, 0L)
            stageWorstNanos.set(i, 0L)
            stageBlocks.set(i, 0L)
        }
        overBudgetRun = 0
    }

    internal fun recordStage(index: Int, nanos: Long) {
        stageTotalNanos.addAndGet(index, nanos)
        stageBlocks.incrementAndGet(index)
        var worst = stageWorstNanos.get(index)
        while (nanos > worst) {
            if (stageWorstNanos.compareAndSet(index, worst, nanos)) break
            worst = stageWorstNanos.get(index)
        }
    }

    internal fun recordBlock(totalNanos: Long) {
        chainTotalNanos.addAndGet(totalNanos)
        chainBlocks.incrementAndGet()
        var worst = chainWorstNanos.get()
        while (totalNanos > worst) {
            if (chainWorstNanos.compareAndSet(worst, totalNanos)) break
            worst = chainWorstNanos.get()
        }
    }

    internal fun overBudgetRun(): Int = overBudgetRun

    internal fun setOverBudgetRun(value: Int) {
        overBudgetRun = value
    }
}

/** Quality reduction bit flags recorded by the DspChain adaptive guard. */
object QualityReduction {
    const val WARMTH_2X = 1
    const val CONVOLVER_IR_1S = 2

    fun labels(mask: Int): List<String> {
        if (mask == 0) return emptyList()
        val out = ArrayList<String>(2)
        if (mask and WARMTH_2X != 0) out.add("warmth: 2x oversampling")
        if (mask and CONVOLVER_IR_1S != 0) out.add("convolver: IR capped to 1 s")
        return out
    }
}

data class StageDiagnostics(
    val id: String,
    val averageMs: Float,
    val worstMs: Float,
    val averagePercent: Float,
    val worstPercent: Float,
)

/** Raw platform values for car detection, shown on the Audio diagnostics screen. */
data class CarDiagnosticsInfo(
    val outputDeviceType: Int = 0,
    val outputDeviceTypeName: String = "unknown",
    val productName: String = "",
    val carConnectionState: String = "unavailable",
    val uiModeCar: Boolean = false,
    val automotive: Boolean = false,
    val detectionCategory: String = "unknown",
    val detectionReason: String = "not resolved",
)

data class AudioDiagnosticsReport(
    val sampleRate: Int = 0,
    val blockFrames: Int = 0,
    val outputEncoding: String = "unknown",
    val blockBudgetMs: Float = 0f,
    val chainAverageMs: Float = 0f,
    val chainWorstMs: Float = 0f,
    val chainAveragePercent: Float = 0f,
    val chainWorstPercent: Float = 0f,
    val limiterReductionDb: Float = 0f,
    val limiterMaxReductionDb: Float = 0f,
    val overSamples: Long = 0L,
    val underruns: Long? = null,
    val qualityReductions: List<String> = emptyList(),
    val warmthOversampling: Int = 0,
    val convolverIrFrames: Int = 0,
    val stages: List<StageDiagnostics> = emptyList(),
    val car: CarDiagnosticsInfo? = null,
) {
    fun toText(): String = buildString {
        appendLine("BitChord audio diagnostics")
        appendLine("sample rate: $sampleRate Hz")
        appendLine("block size: $blockFrames frames (${format2(blockBudgetMs)} ms budget)")
        appendLine("output encoding: $outputEncoding")
        appendLine("AudioTrack underruns: ${underruns?.toString() ?: "unavailable"}")
        appendLine("chain total: avg ${format2(chainAverageMs)} ms (${format1(chainAveragePercent)}%), worst ${format2(chainWorstMs)} ms (${format1(chainWorstPercent)}%)")
        appendLine("limiter gain reduction: ${format2(limiterReductionDb)} dB (max ${format2(limiterMaxReductionDb)} dB)")
        appendLine("samples over 0 dBFS before limiter: $overSamples")
        appendLine("active quality reductions: ${if (qualityReductions.isEmpty()) "none" else qualityReductions.joinToString()}")
        appendLine("warmth oversampling: ${if (warmthOversampling == 0) "inactive" else "${warmthOversampling}x"}")
        appendLine("convolver IR frames: $convolverIrFrames")
        car?.let { c ->
            appendLine("output device: type ${c.outputDeviceType} (${c.outputDeviceTypeName}) product \"${c.productName}\"")
            appendLine("CarConnection state: ${c.carConnectionState}")
            appendLine("UI mode car: ${if (c.uiModeCar) "yes" else "no"}  automotive feature: ${if (c.automotive) "yes" else "no"}")
            appendLine("car detection: ${c.detectionCategory} (${c.detectionReason})")
        }
        appendLine("per-stage (avg / worst):")
        for (s in stages) {
            appendLine(
                "  %-22s avg %7.3f ms (%5.1f%%)  worst %7.3f ms (%5.1f%%)".format(
                    s.id, s.averageMs, s.averagePercent, s.worstMs, s.worstPercent,
                ),
            )
        }
    }

    private fun format1(v: Float): String = "%.1f".format(v)
    private fun format2(v: Float): String = "%.3f".format(v)
}

/**
 * Process-wide diagnostics hub. PlaybackService points [chainProvider] and
 * [underrunProvider] at the audible player/sink; the diagnostics screen polls
 * [report] twice a second on the UI thread.
 */
object AudioDiagnostics {
    @Volatile var chainProvider: (() -> DspChain?)? = null
    @Volatile var underrunProvider: (() -> Int?)? = null
    @Volatile var outputEncoding: String = "unknown"

    /** Latest raw car-detection values, written by PlaybackService when the output device resolves. */
    @Volatile var carInfo: CarDiagnosticsInfo? = null

    private val underruns = AtomicLong(0L)

    /** Called from Media3's audio underrun callback (AudioTrack ran dry). */
    fun recordUnderrun() {
        underruns.incrementAndGet()
    }

    fun underrunCount(): Long = underruns.get()

    fun report(): AudioDiagnosticsReport {
        val chain = runCatching { chainProvider?.invoke() }.getOrNull()
        val underrunCount = runCatching { underrunProvider?.invoke() }.getOrNull()?.toLong() ?: underruns.get()
        if (chain == null) {
            return AudioDiagnosticsReport(outputEncoding = outputEncoding, underruns = underrunCount, car = carInfo)
        }
        val m = chain.metrics
        val sr = m.sampleRate.coerceAtLeast(1)
        val frames = m.lastBlockFrames
        val budget = if (frames > 0) frames * 1_000_000_000L / sr else m.budgetNanos
        val blockBudgetMs = budget / 1_000_000.0
        fun percent(nanos: Double): Float =
            if (budget > 0) ((nanos / budget) * 100.0).toFloat() else 0f
        val blocks = m.chainBlocks.get().coerceAtLeast(1)
        val chainAvg = m.chainTotalNanos.get().toDouble() / blocks
        val chainWorst = m.chainWorstNanos.get().toDouble()
        val stages = ArrayList<StageDiagnostics>(chain.stages.size)
        for (i in chain.stages.indices) {
            val count = m.stageBlocks.get(i).coerceAtLeast(1)
            val avg = m.stageTotalNanos.get(i).toDouble() / count
            val worst = m.stageWorstNanos.get(i).toDouble()
            stages.add(
                StageDiagnostics(
                    id = chain.stages[i].id,
                    averageMs = (avg / 1_000_000.0).toFloat(),
                    worstMs = (worst / 1_000_000.0).toFloat(),
                    averagePercent = percent(avg),
                    worstPercent = percent(worst),
                ),
            )
        }
        return AudioDiagnosticsReport(
            sampleRate = m.sampleRate,
            blockFrames = if (frames > 0) frames else 0,
            outputEncoding = outputEncoding,
            blockBudgetMs = blockBudgetMs.toFloat(),
            chainAverageMs = (chainAvg / 1_000_000.0).toFloat(),
            chainWorstMs = (chainWorst / 1_000_000.0).toFloat(),
            chainAveragePercent = percent(chainAvg),
            chainWorstPercent = percent(chainWorst),
            limiterReductionDb = m.limiterReductionDb,
            limiterMaxReductionDb = m.limiterMaxReductionDb,
            overSamples = m.overSamples.get(),
            underruns = underrunCount,
            qualityReductions = QualityReduction.labels(m.qualityReductionMask),
            warmthOversampling = if (chain.analogWarmth.isActive) chain.analogWarmth.oversamplingFactor else 0,
            convolverIrFrames = chain.convolver.irFrames,
            stages = stages,
            car = carInfo,
        )
    }

    /** Rounded percent helper for callers that want an integer load figure. */
    fun roundedPercent(value: Float): Int = value.roundToInt()
}
