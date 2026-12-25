package com.music.bitchord.playback.audio

import com.music.bitchord.playback.LoudnessProcessor
import com.music.bitchord.playback.audio.AudioAuditFixtures.ChainSpec
import com.music.bitchord.playback.audio.convolver.ImpulseConvolverRenderer
import com.music.bitchord.playback.dsp.AnalogWarmthSettings
import com.music.bitchord.playback.dsp.ConvolverSettings
import com.music.bitchord.playback.dsp.WarmthModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * STEP 3 quality checks (oversampling at every rate/block size, Tape noise,
 * denormal flush, zipper-free parameter changes) and STEP 4 CPU/queue checks
 * (per-stage timing, adaptive quality guard, IR length cap, 2x fallback).
 */
class WarmthLimiterQualityTest {

    private fun renderWarmth(
        rate: Int,
        model: WarmthModel,
        drivePercent: Float,
        blockFrames: Int,
        input: FloatArray,
        oversamplingFactor: Int = 4,
    ): FloatArray {
        val p = AnalogWarmthProcessor()
        p.configure(rate, 2)
        if (oversamplingFactor != 4) p.setOversamplingFactor(oversamplingFactor)
        p.applySettings(
            AnalogWarmthSettings(
                enabled = true,
                model = model,
                drivePercent = drivePercent,
                tonePercent = 50f,
                mixPercent = 100f,
            ),
        )
        p.configure(rate, 2)
        if (oversamplingFactor != 4) p.setOversamplingFactor(oversamplingFactor)
        val out = FloatArray(input.size)
        val block = AudioBlock(2, blockFrames)
        var pos = 0
        val total = input.size / 2
        while (pos < total) {
            val n = minOf(blockFrames, total - pos)
            System.arraycopy(input, pos * 2, block.samples, 0, n * 2)
            block.reset(n)
            p.process(block)
            System.arraycopy(block.samples, 0, out, pos * 2, n * 2)
            pos += n
        }
        return out
    }

    @Test
    fun `warmth oversampling is active and block-size invariant at 44_1 and 48 kHz`() {
        for (rate in intArrayOf(44_100, 48_000)) {
            val seconds = 0.8
            val frames = (rate * seconds).toInt()
            val freq = 1_000.0
            val input = FloatArray(frames * 2) { i ->
                val t = (i / 2).toDouble() / rate
                (0.28 * sin(2.0 * PI * freq * t)).toFloat()
            }
            for (model in WarmthModel.entries) {
                val reference = renderWarmth(rate, model, 85f, 4096, input)
                for (block in intArrayOf(256, 1024, 1500)) {
                    val out = renderWarmth(rate, model, 85f, block, input)
                    var maxDiff = 0f
                    for (i in out.indices) {
                        val d = abs(out[i] - reference[i])
                        if (d > maxDiff) maxDiff = d
                    }
                    assertTrue(
                        "${model.label} @$rate block $block differs from 4096 by $maxDiff",
                        maxDiff < 1e-5f,
                    )
                }
                // A harmonic product proves saturation really ran at both rates
                // and at the odd block size (not an accidental bit-exact bypass).
                // Tube is asymmetric (strong 2nd harmonic); Tape is symmetric
                // (strong 3rd harmonic, 2nd far below -50 dB).
                val odd = renderWarmth(rate, model, 85f, 1500, input)
                val start = odd.size / 2 - 8192
                val f1 = AudioAuditFixtures.toneAmplitude(odd, rate, freq, start, 8192)
                val productFreq = if (model == WarmthModel.TUBE) freq * 2.0 else freq * 3.0
                val product = AudioAuditFixtures.toneAmplitude(odd, rate, productFreq, start, 8192)
                assertTrue("${model.label} @$rate fundamental $f1", f1 > 0.05)
                assertTrue(
                    "${model.label} @$rate harmonic ${productFreq}Hz ${AudioAuditFixtures.dbRatio(product, f1)} dB",
                    AudioAuditFixtures.dbRatio(product, f1) > -45.0,
                )
                val p = AnalogWarmthProcessor()
                p.configure(rate, 2)
                assertEquals(4, p.oversamplingFactor)
            }
        }
    }

    @Test
    fun `tape has no noise generator, dither or hiss model`() {
        for (model in WarmthModel.entries) {
            val p = AnalogWarmthProcessor()
            p.configure(48_000, 2)
            p.applySettings(
                AnalogWarmthSettings(
                    enabled = true,
                    model = model,
                    drivePercent = 100f,
                    tonePercent = 0f,
                    mixPercent = 100f,
                ),
            )
            p.configure(48_000, 2)
            val silent = AudioBlock(2, 4096)
            silent.reset(4096)
            p.process(silent)
            for (i in 0 until 4096 * 2) {
                assertEquals("${model.label} generated noise from silence at $i", 0f, silent.samples[i], 0f)
            }
        }
    }

    @Test
    fun `warmth and convolver tails flush denormals and reach exact silence`() {
        val rate = 48_000
        val seconds = 2.5
        val frames = (rate * seconds).toInt()
        val impulse = FloatArray(frames * 2)
        impulse[0] = 0.8f
        impulse[1] = 0.7f
        for (model in WarmthModel.entries) {
            val out = renderWarmth(rate, model, 90f, 1024, impulse)
            assertTrue("${model.label} tail has denormals", AudioAuditFixtures.countDenormals(out) == 0)
            // Last 200 ms must be flushed to exact zero by the denormal guard.
            var nonZero = 0
            val tailStart = frames - rate / 5
            for (i in tailStart * 2 until frames * 2) if (out[i] != 0f) nonZero++
            assertEquals("${model.label} warmth tail did not reach silence", 0, nonZero)
        }

        assumeTrue("Host native convolver not built", ImpulseConvolverRenderer.available)
        val ir = AudioAuditFixtures.irFile(rate, 0.3)
        val processor = ImpulseConvolverProcessor()
        processor.configure(rate, 2)
        processor.applySettings(ConvolverSettings(enabled = true, irPath = ir.absolutePath, mixPercent = 100f))
        val out = FloatArray(frames * 2)
        val block = AudioBlock(2, 512)
        var pos = 0
        while (pos < frames) {
            val n = minOf(512, frames - pos)
            System.arraycopy(impulse, pos * 2, block.samples, 0, n * 2)
            block.reset(n)
            processor.process(block)
            System.arraycopy(block.samples, 0, out, pos * 2, n * 2)
            pos += n
        }
        assertEquals("convolver tail has denormals", 0, AudioAuditFixtures.countDenormals(out))
        var nonZero = 0
        val tailStart = frames - rate / 5
        for (i in tailStart * 2 until frames * 2) if (out[i] != 0f) nonZero++
        assertEquals("convolver tail did not reach exact silence", 0, nonZero)
    }

    @Test
    fun `warmth parameter changes cannot zipper between blocks`() {
        val rate = 48_000
        val blockFrames = 4096
        val frames = blockFrames * 3
        val input = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val v = (0.28 * sin(2.0 * PI * 1000.0 * f / rate)).toFloat()
            input[f * 2] = v
            input[f * 2 + 1] = v
        }
        val p = AnalogWarmthProcessor()
        p.configure(rate, 2)
        p.applySettings(
            AnalogWarmthSettings(enabled = true, model = WarmthModel.TAPE, drivePercent = 25f, tonePercent = 50f, mixPercent = 0f),
        )
        p.configure(rate, 2)
        val out = FloatArray(input.size)
        val block = AudioBlock(2, blockFrames)
        fun processBlock(index: Int) {
            System.arraycopy(input, index * blockFrames * 2, block.samples, 0, blockFrames * 2)
            block.reset(blockFrames)
            p.process(block)
            System.arraycopy(block.samples, 0, out, index * blockFrames * 2, blockFrames * 2)
        }
        processBlock(0)
        // Jump drive and mix at a block boundary: per-block smoothing used to
        // apply most of the step at once (up to 94% for a 4096-frame block).
        p.applySettings(
            AnalogWarmthSettings(enabled = true, model = WarmthModel.TAPE, drivePercent = 100f, tonePercent = 0f, mixPercent = 100f),
        )
        processBlock(1)
        processBlock(2)
        var maxDiff = 0f
        val start = blockFrames * 2 - 4
        val end = blockFrames * 2 + 2048
        for (i in start + 2 until end * 2 step 2) {
            val d = abs(out[i] - out[i - 2])
            if (d > maxDiff) maxDiff = d
        }
        // A 1 kHz, 0.28 sine moves at most 0.037 per sample; a step would jump far more.
        assertTrue("zipper step at boundary: max sample delta $maxDiff", maxDiff < 0.08f)
    }

    @Test
    fun `limiter look-ahead, attack and release move gain reduction smoothly under the ceiling`() {
        val rate = 48_000
        val lp = LoudnessProcessor()
        lp.configure(rate, 2)
        lp.holdLimiter = true
        val frames = (rate * 0.8).toInt()
        val jump = (rate * 0.10).toInt()
        val releaseStart = (rate * 0.30).toInt()
        val debug = FloatArray(frames + 8)
        lp.debugGainReduction = debug
        val blockFrames = 480
        val input = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val amp = when {
                f < jump -> 0.2f
                f < releaseStart -> 1.6f
                else -> 0.2f
            }
            input[f * 2] = amp
            input[f * 2 + 1] = amp
        }
        val out = FloatArray(frames * 2)
        val block = AudioBlock(2, blockFrames)
        var pos = 0
        while (pos < frames) {
            val n = minOf(blockFrames, frames - pos)
            System.arraycopy(input, pos * 2, block.samples, 0, n * 2)
            block.reset(n)
            lp.process(block)
            System.arraycopy(block.samples, 0, out, pos * 2, n * 2)
            pos += n
        }
        val lookahead = (LoudnessProcessor.LOOKAHEAD_SECONDS * rate).roundToInt()
        assertTrue("look-ahead frames $lookahead", lookahead in 200..300)
        // First look-ahead frames of the active limiter are silent (the delay line).
        for (i in 0 until lookahead - 2) {
            assertTrue("look-ahead delay did not hold frame $i", abs(out[i * 2]) < 1e-6f)
        }
        // The attack begins as soon as the loud frame enters the look-ahead window,
        // and is settled before that frame leaves the delay line.
        val atEnter = debug[jump]
        val afterLookahead = debug[jump + lookahead]
        assertTrue("attack did not start at peak entry: $atEnter", atEnter < 0.99f)
        assertTrue("attack did not settle within look-ahead: $afterLookahead", afterLookahead <= 0.66f)
        // No output sample is over the ceiling, and the peak is limited not muted.
        var peak = 0f
        for (f in jump until releaseStart + rate / 100) {
            val a = maxOf(abs(out[f * 2]), abs(out[(f * 2) + 1]))
            if (a > peak) peak = a
        }
        assertTrue("peak $peak over ceiling", peak <= 0.985f + 1e-4f)
        assertTrue("loud section was muted (peak $peak)", peak > 0.9f)
        // Release is slow: a little after the burst it is still limited, and
        // about three time constants later (80 ms each) it has mostly let go.
        assertTrue("release too fast", debug[releaseStart + 48] < 0.85f)
        assertTrue("release did not recover", debug[releaseStart + (rate * 0.24).toInt()] > 0.95f)
        // Gain reduction moves smoothly, never in one-sample steps.
        var maxStep = 0f
        for (i in 1 until frames) {
            val step = abs(debug[i] - debug[i - 1])
            if (step > maxStep) maxStep = step
        }
        assertTrue("gain reduction chattered: max step $maxStep", maxStep < 0.05f)
        lp.debugGainReduction = null
    }

    @Test
    fun `limiter gain reduction is smooth on a Room plus Warmth signal`() {
        assumeTrue("Host native convolver not built", ImpulseConvolverRenderer.available)
        val rate = 48_000
        val input = AudioAuditFixtures.musicSignal(rate, 1.5, 0.2)
        val spec = ChainSpec(
            model = WarmthModel.TAPE,
            drivePercent = 100f,
            irFile = AudioAuditFixtures.irFile(rate, 1.0),
            allowLongIr = true,
            gain = 6f,
        )
        val run = AudioAuditFixtures.renderChain(
            sampleRate = rate,
            blockFrames = 256,
            input = input,
            spec = spec,
            captureGainReduction = true,
        )
        val gr = run.gainReduction
        assertTrue("limiter was not exercised", gr != null && run.grCount > 0 && run.chain.metrics.limiterMaxReductionDb < -0.1f)
        val maxStep = AudioAuditFixtures.maxGainReductionStep(gr!!, run.grCount)
        val activity = AudioAuditFixtures.gainReductionActivePercent(gr, run.grCount)
        assertTrue("limiter active $activity%", activity > 0.0)
        assertTrue("limiter chattered: max gain-reduction step $maxStep", maxStep < 0.05f)
        assertTrue("peak ${run.peak}", run.peak <= 0.985f + 1e-3f)
    }

    @Test
    fun `convolver IR defaults to 1 second and 2 seconds only on request`() {
        assumeTrue("Host native convolver not built", ImpulseConvolverRenderer.available)
        val rate = 48_000
        val ir2s = AudioAuditFixtures.irFile(rate, 2.0)
        val processor = ImpulseConvolverProcessor()
        processor.configure(rate, 2)
        processor.applySettings(ConvolverSettings(enabled = true, irPath = ir2s.absolutePath, mixPercent = 100f))
        assertTrue(processor.isActive)
        val shortFrames = processor.irFrames
        assertTrue("default IR cap ${shortFrames} should be ~1 s", shortFrames in rate - 512..rate + 256)
        processor.applySettings(
            ConvolverSettings(enabled = true, irPath = ir2s.absolutePath, mixPercent = 100f, allowLongIr = true),
        )
        assertTrue(processor.isActive)
        val longFrames = processor.irFrames
        assertTrue("requested IR ${longFrames} should be ~2 s", longFrames in 2 * rate - 1024..2 * rate + 256)
    }

    @Test
    fun `adaptive guard reduces oversampling then IR length and records it in DspStatus`() {
        assumeTrue("Host native convolver not built", ImpulseConvolverRenderer.available)
        val rate = 48_000
        val ir2s = AudioAuditFixtures.irFile(rate, 2.0)
        val chain = DspChain()
        chain.configure(rate, 2)
        val spec = ChainSpec(
            model = WarmthModel.TUBE,
            drivePercent = 65f,
            irFile = ir2s,
            allowLongIr = true,
        )
        chain.applySettings(AudioAuditFixtures.dspSettings(spec))
        // With the convolver active Warmth defaults to 2x; force 4x here to
        // prove the adaptive guard takes the first step down to 2x.
        chain.analogWarmth.setOversamplingFactor(4)
        chain.adaptiveGuardEnabled = true
        chain.adaptiveConsecutiveBlocks = 8
        // Force every block to look over the 70% budget threshold.
        chain.adaptiveBudgetOverrideNanos = 1L
        val block = AudioBlock(2, 256)
        block.reset(256)
        repeat(7) {
            chain.process(block)
            assertEquals("reduced too early at block $it", 0, chain.metrics.qualityReductionMask)
        }
        assertEquals(4, chain.analogWarmth.oversamplingFactor)
        chain.process(block)
        assertEquals(2, chain.analogWarmth.oversamplingFactor)
        assertTrue(chain.metrics.qualityReductionMask and QualityReduction.WARMTH_2X != 0)
        assertFalse(chain.convolver.qualityReduced)
        repeat(8) { chain.process(block) }
        assertTrue(chain.convolver.qualityReduced)
        assertTrue(chain.metrics.qualityReductionMask and QualityReduction.CONVOLVER_IR_1S != 0)
        val status = chain.statusSnapshot(null, false)
        assertTrue(status.qualityReductions.any { it.contains("warmth") })
        assertTrue(status.qualityReductions.any { it.contains("convolver") })
        // No allocation in the audio path is structural; here we also confirm the
        // preallocated block still processes cleanly after the reduction.
        block.reset(256)
        chain.process(block)
    }

    @Test
    fun `stage timing and whole-chain load are measured against the block budget`() {
        assumeTrue("Host native convolver not built", ImpulseConvolverRenderer.available)
        val rate = 48_000
        val blockFrames = 256
        val input = AudioAuditFixtures.musicSignal(rate, 0.5, 0.0)
        val warmthOnly = ChainSpec(
            model = WarmthModel.TUBE,
            drivePercent = 65f,
        )
        val withRoom = ChainSpec(
            model = WarmthModel.TUBE,
            drivePercent = 65f,
            irFile = AudioAuditFixtures.irFile(rate, 1.0),
            allowLongIr = true,
        )

        fun runChain(oversampling: Int, spec: ChainSpec): DspMetrics {
            val chain = DspChain()
            chain.configure(rate, 2)
            chain.adaptiveGuardEnabled = false
            chain.applySettings(AudioAuditFixtures.dspSettings(spec))
            if (!spec.hasIr) chain.analogWarmth.setOversamplingFactor(oversampling)
            val block = AudioBlock(2, blockFrames)
            val frames = input.size / 2
            var pos = 0
            while (pos + blockFrames <= frames) {
                System.arraycopy(input, pos * 2, block.samples, 0, blockFrames * 2)
                block.reset(blockFrames)
                chain.process(block)
                pos += blockFrames
            }
            return chain.metrics
        }

        // Warm the JIT so the 4x-vs-2x comparison is not measuring compilation.
        runChain(4, warmthOnly)
        runChain(2, warmthOnly)
        val warmIndex = DspChain().stages.map { it.id }.indexOf("analog_warmth")
        fun warmthAvgNs(metrics: DspMetrics): Double =
            metrics.stageTotalNanos.get(warmIndex).toDouble() / metrics.stageBlocks.get(warmIndex).coerceAtLeast(1)
        val avg4 = minOf(warmthAvgNs(runChain(4, warmthOnly)), warmthAvgNs(runChain(4, warmthOnly)))
        val avg2 = minOf(warmthAvgNs(runChain(2, warmthOnly)), warmthAvgNs(runChain(2, warmthOnly)))
        println("warmth 4x avg %.4f ms vs 2x avg %.4f ms".format(avg4 / 1e6, avg2 / 1e6))
        assertTrue("2x ($avg2 ns) was not cheaper than 4x ($avg4 ns)", avg2 <= avg4 * 1.05)

        // With the convolver active the chain must select 2x automatically.
        assertEquals(2, DspChain().let { c ->
            c.configure(rate, 2)
            c.applySettings(AudioAuditFixtures.dspSettings(withRoom))
            c.analogWarmth.oversamplingFactor
        })
        val budgetMs = blockFrames * 1000.0 / rate
        val chain = runChain(4, withRoom).let { m ->
            val blocks = m.chainBlocks.get().coerceAtLeast(1)
            val avgMs = m.chainTotalNanos.get().toDouble() / blocks / 1_000_000.0
            val worstMs = m.chainWorstNanos.get().toDouble() / 1_000_000.0
            println("=== chain CPU: block=$blockFrames budget=${"%.3f".format(budgetMs)} ms ===")
            println(
                "chain total: avg ${"%.4f".format(avgMs)} ms (${"%.1f".format(avgMs / budgetMs * 100)}%), " +
                    "worst ${"%.4f".format(worstMs)} ms (${"%.1f".format(worstMs / budgetMs * 100)}%)",
            )
            m
        }
        val stages = DspChain().stages.map { it.id }
        for (i in stages.indices) {
            val blocks = chain.stageBlocks.get(i)
            if (blocks <= 0L) continue
            val avgMs = chain.stageTotalNanos.get(i).toDouble() / blocks / 1_000_000.0
            val worstMs = chain.stageWorstNanos.get(i).toDouble() / 1_000_000.0
            println(
                "stage %-22s avg %8.4f ms (%5.1f%%)  worst %8.4f ms (%5.1f%%)".format(
                    stages[i], avgMs, avgMs / budgetMs * 100, worstMs, worstMs / budgetMs * 100,
                ),
            )
        }
        assertTrue("chain blocks were not recorded", chain.chainBlocks.get() > 0)
        assertTrue("budget was not recorded", chain.budgetNanos == blockFrames * 1_000_000_000L / rate)
        val warmthIndex = stages.indexOf("analog_warmth")
        val convolverIndex = stages.indexOf("convolver")
        assertTrue(chain.stageTotalNanos.get(warmthIndex) > 0)
        assertTrue(chain.stageTotalNanos.get(convolverIndex) > 0)

    }
}
