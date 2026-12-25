package com.music.bitchord.playback.audio

import com.music.bitchord.playback.dsp.AnalogWarmthSettings
import com.music.bitchord.playback.dsp.ConvolverSettings
import com.music.bitchord.playback.dsp.DspSettings
import com.music.bitchord.playback.dsp.WarmthModel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Shared offline fixtures for the Room + Warmth audit: synthetic reverb IRs,
 * a deterministic music-like test signal, WAV writing and chain rendering.
 */
object AudioAuditFixtures {

    data class ChainSpec(
        val model: WarmthModel? = null,
        val drivePercent: Float = 25f,
        val irFile: File? = null,
        val irMixPercent: Float = 100f,
        val allowLongIr: Boolean = true,
        /** Loudness-normalization gain applied by the limiter stage (1 = off). */
        val gain: Float = 1f,
    ) {
        val warmthActive: Boolean get() = model != null
        val roomActive: Boolean get() = irFile != null
        val hasIr: Boolean get() = irFile != null
    }

    data class ChainRun(
        val output: FloatArray,
        val overBeforeLimiter: Long,
        val gainReduction: FloatArray?,
        val grCount: Int,
        val peak: Float,
        val chain: DspChain,
    )

    fun dspSettings(spec: ChainSpec): DspSettings = DspSettings(
        analogWarmth = if (spec.model != null) {
            AnalogWarmthSettings(
                enabled = true,
                model = spec.model,
                drivePercent = spec.drivePercent,
                tonePercent = 50f,
                mixPercent = 100f,
            )
        } else {
            AnalogWarmthSettings(enabled = false)
        },
        convolver = if (spec.irFile != null) {
            ConvolverSettings(
                enabled = true,
                irPath = spec.irFile.absolutePath,
                mixPercent = spec.irMixPercent,
                allowLongIr = spec.allowLongIr,
            )
        } else {
            ConvolverSettings(enabled = false)
        },
    )

    private val irCache = HashMap<String, File>()

    /** Writes a stereo 32-bit float WAV of exponentially decaying noise. */
    fun irFile(sampleRate: Int, seconds: Double, seed: Long = 7L): File {
        val key = "$sampleRate-$seconds-$seed"
        irCache[key]?.takeIf { it.isFile }?.let { return it }
        val n = (sampleRate * seconds).toInt().coerceAtLeast(8)
        val rnd = Random(seed)
        // Decay to about -55 dB at the end of the IR.
        val tauFrames = (n / 6.0).coerceAtLeast(1.0)
        val l = FloatArray(n)
        val r = FloatArray(n)
        for (i in 0 until n) {
            val env = exp(-i / tauFrames).toFloat()
            l[i] = rnd.nextGaussian().toFloat() * env
            r[i] = rnd.nextGaussian().toFloat() * env
        }
        // A small direct/early hit so the reverb has a clear onset.
        l[0] += 0.5f
        r[0] += 0.4f
        val dir = File("build/tmp/audio-audit").apply { mkdirs() }
        val file = File(dir, "ir-$key.wav")
        writeWavFloat32(file, l, r, sampleRate)
        irCache[key] = file
        return file
    }

    fun writeWavFloat32(file: File, left: FloatArray, right: FloatArray, sampleRate: Int) {
        val channels = 2
        val bits = 32
        val dataBytes = left.size * channels * 4
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(3) // IEEE float
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * channels * bits / 8)
        buf.putShort((channels * bits / 8).toShort())
        buf.putShort(bits.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes)
        for (i in left.indices) {
            buf.putFloat(left[i])
            buf.putFloat(right[i])
        }
        file.writeBytes(buf.array())
    }

    /**
     * Stereo music-like signal: Paul Kellet pink noise, drum bursts every
     * 0.5 s (kick thump plus decaying noise), and steady sines. After
     * [activeSeconds] it goes to digital silence for [silenceSeconds].
     */
    fun musicSignal(sampleRate: Int, activeSeconds: Double, silenceSeconds: Double): FloatArray {
        val sr = sampleRate.toDouble()
        val activeFrames = (activeSeconds * sr).toInt()
        val totalFrames = ((activeSeconds + silenceSeconds) * sr).toInt()
        val out = FloatArray(totalFrames * 2)
        val rnd = Random(1234567L)
        val pink = Array(2) { PinkNoise() }
        val sineFreqs = doubleArrayOf(110.0, 220.0, 440.0, 1000.0, 5000.0)
        val sineAmps = doubleArrayOf(0.035, 0.03, 0.025, 0.02, 0.012)
        val drumPeriod = (0.5 * sr).toInt()
        for (f in 0 until activeFrames) {
            val t = f / sr
            val frameInBeat = f % drumPeriod
            val beatIndex = f / drumPeriod
            var kick = 0.0
            var snare = 0.0
            var hat = 0.0
            val kickT = frameInBeat / sr
            if (kickT < 0.13) {
                val sweep = 55.0 + 95.0 * exp(-kickT / 0.045)
                kick = 0.38 * sin(2.0 * PI * sweep * kickT) * exp(-kickT / 0.045)
            }
            val snareT = (frameInBeat - drumPeriod / 2) / sr
            if (snareT >= 0.0 && snareT < 0.09) {
                snare = 0.22 * rnd.nextGaussian() * exp(-snareT / 0.022)
            }
            val hatT = (frameInBeat - drumPeriod / 4) / sr
            if (hatT >= 0.0 && hatT < 0.025) {
                hat = 0.05 * rnd.nextGaussian() * exp(-hatT / 0.006)
            }
            for (c in 0 until 2) {
                val white = rnd.nextGaussian()
                val p = pink[c].process(white) * 0.16
                var v = p + kick + snare + hat * if (c == 0) 1.0 else 0.8
                for (k in sineFreqs.indices) {
                    val phase = if (c == 0) 0.0 else 0.7
                    v += sineAmps[k] * sin(2.0 * PI * sineFreqs[k] * t + phase + beatIndex * 0.01)
                }
                out[f * 2 + c] = v.coerceIn(-0.75, 0.75).toFloat()
            }
        }
        return out
    }

    private class PinkNoise {
        private var b0 = 0.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var b3 = 0.0
        private var b4 = 0.0
        private var b5 = 0.0
        private var b6 = 0.0
        fun process(white: Double): Double {
            b0 = 0.99886 * b0 + white * 0.0555179
            b1 = 0.99332 * b1 + white * 0.0750759
            b2 = 0.96900 * b2 + white * 0.1538520
            b3 = 0.86650 * b3 + white * 0.3104856
            b4 = 0.55000 * b4 + white * 0.5329522
            b5 = -0.7616 * b5 - white * 0.0168980
            val pink = b0 + b1 + b2 + b3 + b4 + b5 + b6 + white * 0.5362
            b6 = white * 0.115926
            return pink * 0.11
        }
    }

    fun sineSignal(sampleRate: Int, freqHz: Double, amplitude: Double, seconds: Double): FloatArray {
        val frames = (sampleRate * seconds).toInt()
        val out = FloatArray(frames * 2)
        val w = 2.0 * PI * freqHz / sampleRate
        for (f in 0 until frames) {
            val v = (amplitude * sin(w * f)).toFloat()
            out[f * 2] = v
            out[f * 2 + 1] = v * 0.9f
        }
        return out
    }

    /**
     * Renders interleaved stereo [input] through a real DspChain, block by
     * block. Adaptive quality is off unless [adaptive] is true so audit
     * measurements use the full-quality chain.
     */
    fun renderChain(
        sampleRate: Int,
        blockFrames: Int,
        input: FloatArray,
        spec: ChainSpec,
        captureGainReduction: Boolean = false,
        adaptive: Boolean = false,
        chain: DspChain = DspChain(),
    ): ChainRun {
        chain.configure(sampleRate, 2)
        chain.adaptiveGuardEnabled = adaptive
        chain.applySettings(dspSettings(spec))
        if (spec.gain != 1f) {
            chain.loudness.track("audit", null)
            chain.loudness.gainFor = { _ -> spec.gain }
        }
        chain.metrics.resetCountersForTest()
        val frames = input.size / 2
        val out = FloatArray(input.size)
        val gr = if (captureGainReduction) FloatArray(frames + 8) else null
        chain.loudness.debugGainReduction = gr
        chain.loudness.debugGainReductionCount = 0
        val block = AudioBlock(2, blockFrames)
        var pos = 0
        while (pos < frames) {
            val n = min(blockFrames, frames - pos)
            System.arraycopy(input, pos * 2, block.samples, 0, n * 2)
            block.reset(n)
            chain.process(block)
            System.arraycopy(block.samples, 0, out, pos * 2, n * 2)
            pos += n
        }
        chain.loudness.debugGainReduction = null
        var peak = 0f
        for (v in out) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        return ChainRun(
            output = out,
            overBeforeLimiter = chain.metrics.overSamples.get(),
            gainReduction = gr,
            grCount = chain.loudness.debugGainReductionCount,
            peak = peak,
            chain = chain,
        )
    }

    fun rmsDb(samples: FloatArray, sampleRate: Int, startSeconds: Double, endSeconds: Double): Double {
        val start = (startSeconds * sampleRate).toInt().coerceAtLeast(0)
        val end = (endSeconds * sampleRate).toInt().coerceAtMost(samples.size / 2)
        if (end <= start) return -200.0
        var sum = 0.0
        var count = 0L
        for (f in start until end) {
            for (c in 0 until 2) {
                val v = samples[f * 2 + c].toDouble()
                sum += v * v
                count++
            }
        }
        if (count == 0L || sum <= 0.0) return -200.0
        return 10.0 * log10(sum / count)
    }

    /** Hann-windowed DFT amplitude at [freqHz] over a frame range. */
    fun toneAmplitude(
        samples: FloatArray,
        sampleRate: Int,
        freqHz: Double,
        startFrame: Int,
        frameCount: Int,
    ): Double {
        val n = min(frameCount, samples.size / 2 - startFrame)
        if (n <= 1) return 0.0
        val w = 2.0 * PI * freqHz / sampleRate
        var re = 0.0
        var im = 0.0
        var norm = 0.0
        for (i in 0 until n) {
            val win = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))
            val v = samples[(startFrame + i) * 2] * win
            re += v * cos(w * i)
            im += v * sin(w * i)
            norm += win
        }
        return 2.0 * sqrt(re * re + im * im) / norm
    }

    fun dbRatio(part: Double, reference: Double): Double =
        20.0 * log10((part / reference).coerceAtLeast(1e-15))

    fun countDenormals(samples: FloatArray): Int {
        var count = 0
        for (v in samples) {
            if (v != 0f && !v.isInfinite() && !v.isNaN() && abs(v) < Float.MIN_VALUE.coerceAtLeast(1.17549435e-38f)) {
                count++
            }
        }
        return count
    }

    fun countNonFinite(samples: FloatArray): Int {
        var count = 0
        for (v in samples) if (!v.isFinite()) count++
        return count
    }

    fun minGainReductionDb(gr: FloatArray, count: Int): Double {
        var minGr = 1f
        for (i in 0 until min(count, gr.size)) if (gr[i] < minGr) minGr = gr[i]
        if (minGr <= 0f) return -200.0
        return 20.0 * log10(minGr.toDouble())
    }

    fun maxGainReductionStep(gr: FloatArray, count: Int): Float {
        var maxStep = 0f
        for (i in 1 until min(count, gr.size)) {
            val step = abs(gr[i] - gr[i - 1])
            if (step > maxStep) maxStep = step
        }
        return maxStep
    }

    fun gainReductionActivePercent(gr: FloatArray, count: Int): Double {
        if (count <= 0) return 0.0
        var active = 0
        for (i in 0 until min(count, gr.size)) if (gr[i] < 0.999f) active++
        return 100.0 * active / count
    }
}
