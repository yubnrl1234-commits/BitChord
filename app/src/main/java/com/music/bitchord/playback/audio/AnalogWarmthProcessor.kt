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
 * Analog warmth: Tube or Tape saturation with 4x polyphase oversampling, a DC
 * blocker, drive, tone, dry/wet mix and automatic output-gain compensation.
 * OFF by default and bit-exact when inactive (including 0 drive or 0 mix);
 * mono and multichannel streams pass through untouched.
 *
 * The oversampling filter is a preallocated 192-tap linear-phase FIR designed
 * as a windowed sinc (Blackman-Harris) split into four 48-tap polyphase branches.
 * It preserves the audio band to about 18 kHz and attenuates the images produced
 * by the nonlinearity before decimation. No third-party filter coefficients
 * are copied.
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

    // Polyphase filter coefficients, allocated only in configure().
    private var upCoef: Array<FloatArray> = emptyArray()
    private var downCoef: Array<FloatArray> = emptyArray()
    private var inHist: Array<FloatArray> = emptyArray()
    private var osHist: Array<FloatArray> = emptyArray()

    // Per-channel filters.
    private var dcX = FloatArray(0)
    private var dcY = FloatArray(0)
    private var toneZ = FloatArray(0)
    private var shelfZ1 = FloatArray(0)
    private var shelfZ2 = FloatArray(0)
    private var ringPos = 0

    // Head-bump low shelf (Tape only).
    private var shB0 = 1f; private var shB1 = 0f; private var shB2 = 0f
    private var shA1 = 0f; private var shA2 = 0f

    @Volatile private var targetDrive = 1f
    @Volatile private var targetTone = 0.5f
    @Volatile private var targetMix = 0f
    private var currentDrive = 1f
    private var currentTone = 0.5f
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

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(1)
        this.channelCount = channelCount
        allocateFilters()
        inHist = Array(2) { FloatArray(RING) }
        osHist = Array(2) { FloatArray(RING * L) }
        dcX = FloatArray(2)
        dcY = FloatArray(2)
        toneZ = FloatArray(2)
        shelfZ1 = FloatArray(2)
        shelfZ2 = FloatArray(2)
        ringPos = 0
        updateShelf()
        if (settings.isActive) {
            currentDrive = targetDrive
            currentTone = targetTone
            currentMix = targetMix
        } else {
            currentDrive = 1f
            currentTone = 0.5f
            currentMix = 0f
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
        if (block.channelCount != 2 || upCoef.isEmpty()) return
        wasActive = true

        val frames = minOf(block.frameCount, block.samples.size / 2)
        if (frames <= 0) return
        val sr = sampleRate.toFloat()
        val blockSeconds = frames.toFloat() / sr
        val blockSmooth = 1f - exp(-blockSeconds / 0.030f)
        currentDrive += (targetDrive - currentDrive) * blockSmooth
        currentTone += (targetTone - currentTone) * blockSmooth
        currentMix += (targetMix - currentMix) * blockSmooth
        if (!currentDrive.isFinite()) currentDrive = 1f
        if (!currentTone.isFinite()) currentTone = 0.5f
        if (!currentMix.isFinite()) currentMix = 0f
        if (currentDrive < 1f) currentDrive = 1f
        if (currentTone < 0f) currentTone = 0f
        if (currentTone > 1f) currentTone = 1f
        if (currentMix < 0f) currentMix = 0f
        if (currentMix > 1f) currentMix = 1f

        val drive = currentDrive
        val mix = currentMix
        val autoComp = 1f / drive
        val isTube = settings.model == WarmthModel.TUBE
        val tubeBias = if (isTube) TUBE_BIAS else 0f
        val biasTanh = tanh(tubeBias)
        // Tone maps to the high-frequency roll-off corner.
        val toneCutoff = if (isTube) {
            5_000f * (21_000f / 5_000f).pow(currentTone)
        } else {
            1_800f * (18_000f / 1_800f).pow(currentTone)
        }.coerceAtMost(sr * 0.45f)
        val toneCoef = 1f - exp(-2f * PI.toFloat() * toneCutoff / sr)

        val samples = block.samples
        val up = upCoef
        val down = downCoef
        val ih0 = inHist[0]
        val ih1 = inHist[1]
        val oh0 = osHist[0]
        val oh1 = osHist[1]
        var pos = ringPos

        var i = 0
        var f = 0
        while (f < frames) {
            var c = 0
            while (c < 2) {
                val ih = if (c == 0) ih0 else ih1
                val oh = if (c == 0) oh0 else oh1
                var x = samples[i + c]
                if (!x.isFinite()) {
                    x = 0f
                    samples[i + c] = 0f
                }
                val dry = x
                ih[pos] = x

                // Upsample 2x through the polyphase branches.
                var p = 0
                while (p < L) {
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
                    oh[pos * L + p] = sat
                    p++
                }

                // Downsample 2x: y[n] = sum_j h[j] * s[L*n - j].
                var wet = 0f
                p = 0
                while (p < L) {
                    val coef = down[p]
                    var k = 0
                    while (k < K) {
                        var idx = pos - k - (if (p == 0) 0 else 1)
                        while (idx < 0) idx += RING
                        val samplePhase = if (p == 0) 0 else L - p
                        wet += coef[k] * oh[idx * L + samplePhase]
                        k++
                    }
                    p++
                }

                // DC blocker (also removes Tube's asymmetric DC).
                val dcOut = wet - dcX[c] + DC_R * dcY[c]
                dcX[c] = wet
                if (abs(dcX[c]) < 1e-20f) dcX[c] = 0f
                dcY[c] = dcOut
                if (abs(dcY[c]) < 1e-20f) dcY[c] = 0f

                // Head bump low shelf (Tape).
                val z = shB0 * dcOut + shelfZ1[c]
                shelfZ1[c] = shB1 * dcOut - shA1 * z + shelfZ2[c]
                shelfZ2[c] = shB2 * dcOut - shA2 * z
                if (abs(shelfZ1[c]) < 1e-20f) shelfZ1[c] = 0f
                if (abs(shelfZ2[c]) < 1e-20f) shelfZ2[c] = 0f

                // Gentle high-frequency roll-off / tone control.
                toneZ[c] += toneCoef * (z - toneZ[c])
                if (abs(toneZ[c]) < 1e-20f) toneZ[c] = 0f

                val compensated = toneZ[c] * autoComp
                var out = dry * (1f - mix) + compensated * mix
                if (!out.isFinite()) out = 0f
                samples[i + c] = out
                c++
            }
            i += 2
            pos++
            if (pos == RING) pos = 0
            f++
        }
        ringPos = pos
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
        currentTone = 0.5f
        currentMix = 0f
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

    private fun allocateFilters() {
        if (upCoef.size == L && upCoef[0].size == K) return
        val up = Array(L) { FloatArray(K) }
        val down = Array(L) { FloatArray(K) }
        val n = L * K
        val fc = 0.10 // cycles/sample at the 4x rate (19.2 kHz at 48 kHz)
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
        // Normalise DC gain to 1, then scale the interpolation branches by L.
        val norm = (1.0 / total).toFloat()
        for (j in 0 until n) h[j] *= norm
        for (p in 0 until L) {
            for (k in 0 until K) {
                val j = p + L * k
                down[p][k] = h[j]
                up[p][k] = h[j] * L
            }
        }
        upCoef = up
        downCoef = down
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
        const val K = 48
        private const val RING = K + 1
        const val LATENCY_FRAMES = 48
        private const val MAX_DRIVE_LINEAR = 8f
        private const val TUBE_BIAS = 0.18f
        private const val DC_R = 0.999f
    }
}
