package com.music.bitchord.playback.audio

import com.music.bitchord.playback.dsp.AnalogWarmthSettings
import com.music.bitchord.playback.dsp.WarmthModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Analog warmth: Tube or Tape saturation with polyphase oversampling (4x by
 * default, 2x when the adaptive guard lowers it), a DC blocker, drive, tone,
 * dry/wet mix and automatic output-gain compensation.
 * OFF by default and bit-exact when inactive (including 0 drive or 0 mix);
 * mono and multichannel streams pass through untouched.
 *
 * The oversampling filter is a preallocated linear-phase FIR designed as a
 * windowed sinc (Blackman-Harris), split into [K]-tap polyphase branches: 192
 * taps at 4x and 96 taps at 2x. Both cut off at the same 0.4 x input rate, so
 * the audio band is preserved and the images produced by the nonlinearity are
 * attenuated before decimation. Coefficient sets for both factors are built in
 * [configure]; switching factor on the audio thread only swaps references and
 * clears preallocated state, so it never allocates.
 *
 * Drive, tone and mix are smoothed per sample (30 ms one-pole) so parameter
 * changes cannot step/zipper between blocks. Small values in the filter state
 * are flushed to zero (denormal guard) without allocating.
 */
class AnalogWarmthProcessor {
    @Volatile
    var settings: AnalogWarmthSettings = AnalogWarmthSettings()
        private set

    private var sampleRate = 48_000
    private var channelCount = 0

    val isActive: Boolean
        get() = settings.isActive && channelCount == 2

    val latencyFrames: Int
        get() = if (isActive) LATENCY_FRAMES else 0

    /** Active oversampling factor: 4 by default, 2 after a quality reduction. */
    @Volatile
    var oversamplingFactor: Int = 4
        private set

    // Polyphase filter coefficients for both factors, allocated only in configure().
    private var up4: Array<FloatArray> = emptyArray()
    private var down4: Array<FloatArray> = emptyArray()
    private var up2: Array<FloatArray> = emptyArray()
    private var down2: Array<FloatArray> = emptyArray()
    private var inHist: Array<FloatArray> = emptyArray()
    private var osHist: Array<FloatArray> = emptyArray()

    // Per-channel filters.
    private var dcX = FloatArray(0)
    private var dcY = FloatArray(0)
    private var toneZ = FloatArray(0)
    private var shelfZ1 = FloatArray(0)
    private var shelfZ2 = FloatArray(0)
    private var ringPos = 0

    // Head-bump low shelf (Tape only), shared by both channels.
    private var shB0 = 1f; private var shB1 = 0f; private var shB2 = 0f
    private var shA1 = 0f; private var shA2 = 0f

    @Volatile private var targetDrive = 1f
    @Volatile private var targetTone = 0.5f
    @Volatile private var targetMix = 0f
    private var currentDrive = 1f
    private var currentToneCoef = 0f
    private var currentMix = 0f
    private var wasActive = false

    fun applySettings(value: AnalogWarmthSettings) {
        settings = value
        if (value.isActive) {
            targetDrive = 1f + value.normalizedDrive * (MAX_DRIVE_LINEAR - 1f)
            targetTone = value.normalizedTone
            targetMix = value.normalizedMix
        } else {
            targetMix = 0f
        }
        updateShelf()
    }

    /** Audio-thread-safe quality switch: only swaps preallocated filters/state. */
    fun setOversamplingFactor(factor: Int) {
        val wanted = if (factor <= 2) 2 else 4
        if (wanted == oversamplingFactor) return
        oversamplingFactor = wanted
        clearState()
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(1)
        this.channelCount = channelCount
        allocateFilters()
        inHist = Array(2) { FloatArray(RING) }
        osHist = Array(2) { FloatArray(RING * L_MAX) }
        dcX = FloatArray(2)
        dcY = FloatArray(2)
        toneZ = FloatArray(2)
        shelfZ1 = FloatArray(2)
        shelfZ2 = FloatArray(2)
        ringPos = 0
        updateShelf()
        if (settings.isActive) {
            currentDrive = targetDrive
            currentMix = targetMix
            currentToneCoef = toneCoefficient(targetTone)
        } else {
            currentDrive = 1f
            currentMix = 0f
            currentToneCoef = toneCoefficient(0.5f)
        }
        wasActive = false
    }

    fun process(block: AudioBlock) {
        if (!isActive) {
            if (wasActive) {
                clearState()
                wasActive = false
            }
            return
        }
        val factor = oversamplingFactor
        val up = if (factor == 2) up2 else up4
        val down = if (factor == 2) down2 else down4
        if (block.channelCount != 2 || up.isEmpty() || down.isEmpty()) return
        wasActive = true

        val frames = minOf(block.frameCount, block.samples.size / 2)
        if (frames <= 0) return
        val sr = sampleRate.toFloat()
        // Per-sample smoothing coefficient for a 30 ms time constant. A block
        // boundary is never a step in drive, tone or mix.
        val smooth = 1f - exp(-1f / (0.030f * sr))
        val targetDriveValue = targetDrive
        val targetMixValue = targetMix
        val targetToneCoef = toneCoefficient(targetTone)
        val s = settings
        val isTube = s.model == WarmthModel.TUBE
        val tubeBias = if (isTube) TUBE_BIAS else 0f
        val biasTanh = tanh(tubeBias)
        // Shelf coefficients: read the precomputed values (updated in applySettings).
        val b0 = shB0
        val b1 = shB1
        val b2 = shB2
        val a1 = shA1
        val a2 = shA2

        val samples = block.samples
        val ih0 = inHist[0]
        val ih1 = inHist[1]
        val oh0 = osHist[0]
        val oh1 = osHist[1]
        var pos = ringPos

        var drive = currentDrive
        var mix = currentMix
        var toneCoef = currentToneCoef

        var i = 0
        var f = 0
        while (f < frames) {
            // Smooth control parameters once per frame, not once per block.
            drive += (targetDriveValue - drive) * smooth
            mix += (targetMixValue - mix) * smooth
            toneCoef += (targetToneCoef - toneCoef) * smooth
            if (!drive.isFinite()) drive = 1f
            if (!mix.isFinite()) mix = 0f
            if (!toneCoef.isFinite()) toneCoef = 0f
            if (drive < 1f) drive = 1f
            if (mix < 0f) mix = 0f
            if (mix > 1f) mix = 1f
            if (toneCoef < 0f) toneCoef = 0f
            if (toneCoef > 1f) toneCoef = 1f
            val autoComp = 1f / drive

            var c = 0
            while (c < 2) {
                val ih = if (c == 0) ih0 else ih1
                val oh = if (c == 0) oh0 else oh1
                var x = samples[i + c]
                if (!x.isFinite()) {
                    x = 0f
                    samples[i + c] = 0f
                }
                val dry = flush(x)
                ih[pos] = dry

                // Upsample through the polyphase branches.
                var p = 0
                while (p < factor) {
                    val coef = up[p]
                    var sum = 0f
                    var k = 0
                    while (k < K) {
                        var idx = pos - k
                        if (idx < 0) idx += RING
                        sum += coef[k] * ih[idx]
                        k++
                    }
                    // Saturation at the oversampled rate.
                    val driven = sum * drive
                    var sat: Float
                    if (isTube) {
                        sat = tanh(driven + tubeBias) - biasTanh
                    } else {
                        sat = tanh(driven)
                    }
                    if (!sat.isFinite()) sat = 0f
                    oh[pos * L_MAX + p] = flush(sat)
                    p++
                }

                // Downsample: y[n] = sum_j h[j] * s[L*n - j].
                var wet = 0f
                p = 0
                while (p < factor) {
                    val coef = down[p]
                    var k = 0
                    while (k < K) {
                        var idx = pos - k - (if (p == 0) 0 else 1)
                        while (idx < 0) idx += RING
                        val samplePhase = if (p == 0) 0 else factor - p
                        wet += coef[k] * oh[idx * L_MAX + samplePhase]
                        k++
                    }
                    p++
                }
                wet = flush(wet)

                // DC blocker (also removes Tube's asymmetric DC).
                val dcOut = flush(wet - dcX[c] + DC_R * dcY[c])
                dcX[c] = flush(wet)
                dcY[c] = flush(dcOut)

                // Head bump low shelf (Tape).
                val z = flush(b0 * dcOut + shelfZ1[c])
                shelfZ1[c] = flush(b1 * dcOut - a1 * z + shelfZ2[c])
                shelfZ2[c] = flush(b2 * dcOut - a2 * z)

                // Gentle high-frequency roll-off / tone control.
                toneZ[c] = flush(toneZ[c] + toneCoef * (z - toneZ[c]))

                val compensated = toneZ[c] * autoComp
                var out = dry * (1f - mix) + compensated * mix
                if (!out.isFinite()) out = 0f
                samples[i + c] = flush(out)
                c++
            }
            i += 2
            pos++
            if (pos == RING) pos = 0
            f++
        }
        ringPos = pos
        currentDrive = drive
        currentMix = mix
        currentToneCoef = toneCoef
    }

    fun flush() {
        clearState()
        wasActive = false
    }

    fun reset() {
        clearState()
        settings = AnalogWarmthSettings()
        targetDrive = 1f
        targetTone = 0.5f
        targetMix = 0f
        currentDrive = 1f
        currentMix = 0f
        currentToneCoef = toneCoefficient(0.5f)
        oversamplingFactor = 4
        updateShelf()
        wasActive = false
    }

    private fun clearState() {
        ringPos = 0
        for (c in 0 until 2) {
            if (c < inHist.size) inHist[c].fill(0f)
            if (c < osHist.size) osHist[c].fill(0f)
            if (c < dcX.size) {
                dcX[c] = 0f; dcY[c] = 0f; toneZ[c] = 0f; shelfZ1[c] = 0f; shelfZ2[c] = 0f
            }
        }
    }

    private fun toneCoefficient(tone: Float): Float {
        val sr = sampleRate.toFloat()
        val isTube = settings.model == WarmthModel.TUBE
        val toneCutoff = if (isTube) {
            5_000f * (21_000f / 5_000f).pow(tone)
        } else {
            1_800f * (18_000f / 1_800f).pow(tone)
        }.coerceAtMost(sr * 0.45f)
        return 1f - exp(-2f * PI.toFloat() * toneCutoff / sr)
    }

    private fun allocateFilters() {
        if (up4.size == 4 && down2.size == 2) return
        up4 = design(4, up = true)
        down4 = design(4, up = false)
        up2 = design(2, up = true)
        down2 = design(2, up = false)
    }

    /** Windowed-sinc polyphase bank for [factor]x oversampling. */
    private fun design(factor: Int, up: Boolean): Array<FloatArray> {
        val n = factor * K
        val fc = 0.4 / factor // cutoff = 0.4 x input rate, at the oversampled rate
        val h = FloatArray(n)
        var total = 0.0
        for (j in 0 until n) {
            val t = j - (n - 1) / 2.0
            val sinc = if (abs(t) < 1e-9) 2.0 * fc else sin(2.0 * PI * fc * t) / (PI * t)
            // 4-term Blackman-Harris window (-92 dB sidelobes).
            val w1 = 2.0 * PI * j / (n - 1)
            val window = 0.35875 - 0.48829 * cos(w1) + 0.14128 * cos(2.0 * w1) - 0.01168 * cos(3.0 * w1)
            h[j] = (sinc * window).toFloat()
            total += h[j]
        }
        val norm = (1.0 / total).toFloat()
        for (j in 0 until n) h[j] *= norm
        return Array(factor) { p ->
            FloatArray(K) { k ->
                val v = h[p + factor * k]
                if (up) v * factor else v
            }
        }
    }

    private fun updateShelf() {
        if (settings.model == WarmthModel.TAPE && sampleRate > 0) {
            lowShelf(120f, 2.5f)
        } else {
            shB0 = 1f; shB1 = 0f; shB2 = 0f; shA1 = 0f; shA2 = 0f
        }
    }

    private fun lowShelf(freqHz: Float, gainDb: Float) {
        val f = freqHz.coerceAtMost(sampleRate * 0.45f)
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * f / sampleRate
        val cosW = cos(w)
        val alpha = sin(w) / 2.0 * sqrt(2.0)
        val aSqrt = sqrt(a)
        val b0 = a * ((a + 1) - (a - 1) * cosW + 2 * aSqrt * alpha)
        val b1 = 2 * a * ((a - 1) - (a + 1) * cosW)
        val b2 = a * ((a + 1) - (a - 1) * cosW - 2 * aSqrt * alpha)
        val a0 = (a + 1) + (a - 1) * cosW + 2 * aSqrt * alpha
        val a1 = -2 * ((a - 1) + (a + 1) * cosW)
        val a2 = (a + 1) + (a - 1) * cosW - 2 * aSqrt * alpha
        shB0 = (b0 / a0).toFloat(); shB1 = (b1 / a0).toFloat(); shB2 = (b2 / a0).toFloat()
        shA1 = (a1 / a0).toFloat(); shA2 = (a2 / a0).toFloat()
    }

    companion object {
        const val L = 4
        private const val L_MAX = 4
        const val K = 48
        private const val RING = K + 1
        const val LATENCY_FRAMES = 48
        private const val MAX_DRIVE_LINEAR = 8f
        private const val TUBE_BIAS = 0.18f
        private const val DC_R = 0.999f
        private const val FLUSH = 1e-20f

        /** Flush values below about -400 dB to zero so denormals cannot linger. */
        private inline fun flush(v: Float): Float = if (abs(v) < FLUSH) 0f else v
    }
}
