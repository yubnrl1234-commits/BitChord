package com.music.bitchord.playback

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.PcmBoundary
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Parametric equaliser (up to [ParametricEq.MAX_EQ_BANDS] bands), balance trim and pre-amp.
 *
 * ## Bands
 *
 * Up to [ParametricEq.MAX_EQ_BANDS] free-form bands arrive in an [EqCurve]:
 * peaking bells, low shelves and high shelves, each with its own frequency,
 * gain and Q. Legacy curves built from the fixed [EqLayout] slots are mapped
 * into the same representation at construction, so old settings and presets
 * sound identical.
 *
 * Balance is an output trim rather than an extra section, and does not run at
 * all for mono files — see [prepareChannelGains].
 *
 * ## State-variable filters
 *
 * Two-integrator state-variable sections using the trapezoidal (bilinear)
 * transform with frequency pre-warping. SVFs decouple frequency from Q and
 * keep their internal states bounded under parameter modulation, which lets
 * the user drag a band smoothly without generating transients.
 *
 * ## Gliding
 *
 * Every change is a target, not a step. Once per [GLIDE_FRAMES] frames the
 * processor glides gain (linearly), frequency (logarithmically), Q
 * (logarithmically), pre-amp and balance towards the target. This turns a
 * preset switch or a frequency drag into a short glide instead of a click or
 * zipper noise.
 *
 * ## Overs
 *
 * The curve's pre-amp is applied here; any residual overs are caught at the
 * end of the chain by [LoudnessProcessor]'s limiter, which [isShaping] keeps
 * engaged. The legacy 16-bit path has nowhere to keep overs, so it runs its
 * own [PeakLimiter].
 */
@UnstableApi
class EqualizerProcessor : BaseAudioProcessor() {

    /** What the processor is aiming at. Swapped whole, never mutated in place. */
    private class Tuning(val curve: EqCurve, val balance: Float, val glideMs: Int = 0) {
        companion object {
            val OFF = Tuning(EqCurve.FLAT, 0f)
        }
    }

    @Volatile
    private var target: Tuning = Tuning.OFF

    private var channelCount = 0
    private var sampleRate = 0

    private val currentTypes = IntArray(BANDS)
    private val currentFreqHz = FloatArray(BANDS) { 1_000f }
    private val currentGainDb = FloatArray(BANDS)
    private val currentQ = FloatArray(BANDS) { 0.707f }
    private var currentPreampDb = 0f
    private var currentBalance = 0f

    private val coeffA1 = FloatArray(BANDS)
    private val coeffA2 = FloatArray(BANDS)
    private val coeffA3 = FloatArray(BANDS)
    private val mixInput = FloatArray(BANDS)
    private val mixBand = FloatArray(BANDS)
    private val mixLow = FloatArray(BANDS)

    /** Which sections are worth running this sub-block, and how many. */
    private val activeSlots = IntArray(BANDS)
    private val running = BooleanArray(BANDS)

    /** Two integrator states per band, per channel. */
    private var state = FloatArray(0)

    /** Output trim per channel: make-up attenuation, and balance where stereo. */
    private var channelGain = FloatArray(0)

    /** One frame held back on the 16-bit path, so the limiter can see every channel of it. */
    private var frame = FloatArray(0)

    private val limiter = PeakLimiter()

    /**
     * Whether the last float block came out altered. Read by [DspChain] on the
     * audio thread to keep the end-of-chain limiter engaged for as long as
     * this can be pushing peaks past full scale.
     */
    var isShaping: Boolean = false
        private set

    /** Active sections in the last processed sub-block (diagnostics/tests). */
    internal var activeSectionCount: Int = 0
        private set

    /**
     * Aims the equaliser. Called from whoever owns the settings, not from the
     * audio thread; nothing here is read until the next sub-block boundary.
     *
     * `enabled = false` is a flat curve and a centred balance rather than a
     * bypass flag, so switching the equaliser off glides down to nothing like
     * every other change instead of cutting the current curve out from under a
     * playing track.
     */
    fun setTuning(enabled: Boolean, curve: EqCurve, balance: Float, glideMs: Int = 0) {
        target = if (enabled) Tuning(curve, balance.coerceIn(-1f, 1f), glideMs.coerceAtLeast(0)) else Tuning.OFF
    }

    val isEnabled: Boolean
        get() = target !== Tuning.OFF

    /** Configures the Float32 DSP engine for [sampleRate] and [channelCount]. */
    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        val requiredSize = channelCount * BANDS * 2
        if (state.size != requiredSize) {
            state = FloatArray(requiredSize)
        }
        if (channelGain.size != channelCount) {
            channelGain = FloatArray(channelCount) { 1f }
        }
        if (frame.size != channelCount) {
            frame = FloatArray(channelCount)
        }
        running.fill(false)
        limiter.configure(sampleRate)
        snapToTarget()
    }

    /**
     * Processes interleaved Float32 audio samples in [block] in-place.
     * Preserves dynamic headroom without clamping to [-1.0f, +1.0f].
     *
     * Zero allocation, boxing, lambdas or locks on this path.
     */
    fun process(block: AudioBlock) {
        if (channelCount < 1 || sampleRate <= 0) return
        // A block whose layout differs from the configured format is not ours
        // to process; never index outside the caller's buffer.
        if (block.channelCount != channelCount) return
        val frameCount = min(block.frameCount, block.samples.size / channelCount)
        if (frameCount == 0) return

        val tuning = target
        if (isFlat(tuning) && isSettled(tuning)) {
            isShaping = false
            return
        }
        isShaping = true

        var remaining = frameCount
        var frameOffset = 0
        while (remaining > 0) {
            val subBlock = min(remaining, GLIDE_FRAMES)
            glideTowards(tuning)
            val active = prepareSections(tuning)
            activeSectionCount = active
            prepareChannelGains()

            for (f in 0 until subBlock) {
                val baseIdx = (frameOffset + f) * channelCount
                for (channel in 0 until channelCount) {
                    var sample = block.samples[baseIdx + channel]
                    for (index in 0 until active) {
                        sample = section(activeSlots[index], channel, sample)
                    }
                    // Headroom is preserved: sample is stored directly as Float
                    block.samples[baseIdx + channel] = sample * channelGain[channel]
                }
            }
            flushDenormals(active)
            frameOffset += subBlock
            remaining -= subBlock
        }
    }

    /** 16-bit PCM, any channel count. Legacy Media3 processor path. */
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount < 1) {
            Log.w(
                TAG,
                "Equaliser inactive: encoding=${inputAudioFormat.encoding} " +
                    "channels=${inputAudioFormat.channelCount} is not 16-bit PCM",
            )
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun onFlush() {
        state.fill(0f)
        running.fill(false)
        limiter.reset()
        snapToTarget()
    }

    override fun onReset() {
        state = FloatArray(0)
        channelGain = FloatArray(0)
        frame = FloatArray(0)
        running.fill(false)
        limiter.reset()
        isShaping = false
        channelCount = 0
        sampleRate = 0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytesPerFrame = BYTES_PER_SAMPLE * channelCount
        if (bytesPerFrame == 0) return
        val frameCount = inputBuffer.remaining() / bytesPerFrame
        if (frameCount == 0) return
        val outputBuffer = replaceOutputBuffer(frameCount * bytesPerFrame)

        val tuning = target
        if (isFlat(tuning) && isSettled(tuning)) {
            limiter.reset()
            outputBuffer.put(inputBuffer)
            outputBuffer.flip()
            return
        }

        inputBuffer.order(ByteOrder.nativeOrder())
        outputBuffer.order(ByteOrder.nativeOrder())

        val invScale = 1.0f / 32768.0f
        var remaining = frameCount
        while (remaining > 0) {
            val block = min(remaining, GLIDE_FRAMES)
            glideTowards(tuning)
            val active = prepareSections(tuning)
            activeSectionCount = active
            prepareChannelGains()

            repeat(block) {
                var peak = 0f
                for (channel in 0 until channelCount) {
                    var sample = inputBuffer.short.toFloat() * invScale
                    for (index in 0 until active) {
                        sample = section(activeSlots[index], channel, sample)
                    }
                    sample *= channelGain[channel]
                    frame[channel] = sample
                    if (abs(sample) > peak) peak = abs(sample)
                }
                val gain = limiter.gainFor(peak)
                for (channel in 0 until channelCount) {
                    outputBuffer.putShort(PcmBoundary.clamp16FromFloat(frame[channel] * gain))
                }
            }
            flushDenormals(active)
            remaining -= block
        }
        outputBuffer.flip()
    }

    // ---- Gliding -----------------------------------------------------------

    private fun snapToTarget() {
        val tuning = target
        val curve = tuning.curve
        val count = curve.bandCount
        for (i in 0 until BANDS) {
            if (i < count) {
                currentTypes[i] = curve.bandTypes[i]
                currentFreqHz[i] = curve.bandFreqsHz[i].coerceAtLeast(MIN_HZ)
                currentGainDb[i] = curve.bandGainsDb[i]
                currentQ[i] = curve.bandQs[i].coerceAtLeast(MIN_Q)
            } else {
                currentTypes[i] = 0
                currentFreqHz[i] = 1_000f
                currentGainDb[i] = 0f
                currentQ[i] = 0.707f
            }
        }
        currentPreampDb = curve.preampDb
        currentBalance = tuning.balance
    }

    private fun glideTowards(tuning: Tuning) {
        val curve = tuning.curve
        val count = curve.bandCount
        val rate = rateFor(tuning.glideMs)
        for (i in 0 until BANDS) {
            if (i < count) {
                currentTypes[i] = curve.bandTypes[i]
                currentGainDb[i] = linearGlide(currentGainDb[i], curve.bandGainsDb[i], rate)
                currentFreqHz[i] = geometricGlide(currentFreqHz[i], curve.bandFreqsHz[i].coerceAtLeast(MIN_HZ), rate)
                currentQ[i] = geometricGlide(currentQ[i], curve.bandQs[i].coerceAtLeast(MIN_Q), rate)
            } else {
                currentGainDb[i] = linearGlide(currentGainDb[i], 0f, rate)
            }
        }
        currentPreampDb = linearGlide(currentPreampDb, curve.preampDb, rate)
        currentBalance = linearGlide(currentBalance, tuning.balance, rate)
    }

    /** Per-sub-block fraction: default fast glide, or timed settle in [glideMs]. */
    private fun rateFor(glideMs: Int): Float {
        if (glideMs <= 0 || sampleRate <= 0) return GLIDE_RATE
        val tauSeconds = (glideMs / 1000f) / 3f
        val rate = 1.0 - exp(-GLIDE_FRAMES.toDouble() / (sampleRate * tauSeconds))
        return rate.toFloat().coerceIn(0.001f, 1f)
    }

    private fun linearGlide(current: Float, target: Float, rate: Float): Float =
        current + (target - current) * rate

    private fun geometricGlide(current: Float, target: Float, rate: Float): Float {
        val from = ln(current.coerceAtLeast(MIN_Q))
        val to = ln(target.coerceAtLeast(MIN_Q))
        return exp(from + (to - from) * rate)
    }

    private fun isFlat(tuning: Tuning): Boolean {
        if (abs(tuning.balance) >= SETTLED_BALANCE) return false
        if (abs(tuning.curve.preampDb) >= SETTLED_DB) return false
        val count = tuning.curve.bandCount
        for (i in 0 until count) {
            if (abs(tuning.curve.bandGainsDb[i]) >= SETTLED_DB) return false
        }
        return true
    }

    private fun isSettled(tuning: Tuning): Boolean {
        if (abs(currentBalance - tuning.balance) >= SETTLED_BALANCE) return false
        if (abs(currentPreampDb - tuning.curve.preampDb) >= SETTLED_DB) return false
        val count = tuning.curve.bandCount
        for (i in 0 until BANDS) {
            val targetGain = if (i < count) tuning.curve.bandGainsDb[i] else 0f
            if (abs(currentGainDb[i] - targetGain) >= SETTLED_DB) return false
        }
        return true
    }

    // ---- Coefficients ------------------------------------------------------

    private fun prepareSections(tuning: Tuning): Int {
        val count = tuning.curve.bandCount
        var active = 0
        for (i in 0 until BANDS) {
            if (i < count && abs(currentGainDb[i]) >= SETTLED_DB) {
                updateCoefficients(i)
                activeSlots[active++] = i
                running[i] = true
            } else if (running[i]) {
                clearState(i)
                running[i] = false
            }
        }
        return active
    }

    private fun updateCoefficients(i: Int) {
        if (sampleRate <= 0) return
        val a = 10f.pow(currentGainDb[i] / 40f)
        val q = currentQ[i].coerceAtLeast(MIN_Q)
        val base = tan(Math.PI * usableFrequency(currentFreqHz[i]) / sampleRate).toFloat()
        val g: Float
        val k: Float
        when (currentTypes[i]) {
            TYPE_PEAK -> {
                g = base
                k = 1f / (q * a)
                mixInput[i] = 1f
                mixBand[i] = k * (a * a - 1f)
                mixLow[i] = 0f
            }
            TYPE_LOW_SHELF -> {
                g = base / sqrt(a)
                k = 1f / q
                mixInput[i] = 1f
                mixBand[i] = k * (a - 1f)
                mixLow[i] = a * a - 1f
            }
            else -> {
                // TYPE_HIGH_SHELF
                g = base * sqrt(a)
                k = 1f / q
                mixInput[i] = a * a
                mixBand[i] = k * (1f - a) * a
                mixLow[i] = 1f - a * a
            }
        }
        val d = 1f / (1f + g * (g + k))
        coeffA1[i] = d
        coeffA2[i] = g * d
        coeffA3[i] = g * (g * d)
    }

    private fun usableFrequency(hz: Float): Float =
        hz.coerceIn(MIN_HZ, sampleRate * MAX_FREQUENCY_FRACTION)

    private fun prepareChannelGains() {
        val preamp = 10f.pow(currentPreampDb / 20f)
        if (channelCount == 2) {
            channelGain[0] = preamp * min(1f, 1f - currentBalance)
            channelGain[1] = preamp * min(1f, 1f + currentBalance)
        } else {
            channelGain.fill(preamp)
        }
    }

    // ---- Filter ------------------------------------------------------------

    private fun section(band: Int, channel: Int, input: Float): Float {
        val i = (channel * BANDS + band) * 2
        val ic1 = state[i]
        val ic2 = state[i + 1]
        val v3 = input - ic2
        val v1 = coeffA1[band] * ic1 + coeffA2[band] * v3
        val v2 = ic2 + coeffA2[band] * ic1 + coeffA3[band] * v3
        state[i] = 2f * v1 - ic1
        state[i + 1] = 2f * v2 - ic2
        return mixInput[band] * input + mixBand[band] * v1 + mixLow[band] * v2
    }

    private fun clearState(band: Int) {
        for (channel in 0 until channelCount) {
            val i = (channel * BANDS + band) * 2
            state[i] = 0f
            state[i + 1] = 0f
        }
    }

    private fun flushDenormals(active: Int) {
        for (index in 0 until active) {
            val band = activeSlots[index]
            for (channel in 0 until channelCount) {
                val i = (channel * BANDS + band) * 2
                if (abs(state[i]) < DENORMAL_FLOOR) state[i] = 0f
                if (abs(state[i + 1]) < DENORMAL_FLOOR) state[i + 1] = 0f
            }
        }
    }

    companion object {
        private const val TAG = "BitChordEqualizer"

        private const val BANDS = ParametricEq.MAX_EQ_BANDS

        private const val TYPE_PEAK = 0
        private const val TYPE_LOW_SHELF = 1

        private const val BYTES_PER_SAMPLE = 2

        /** Frames between coefficient updates. ~1.5 ms at 44.1 kHz. */
        private const val GLIDE_FRAMES = 64

        /** Per-sub-block glide fraction. ~18 ms time constant — a fast drag still tracks. */
        private const val GLIDE_RATE = 0.08f

        /** Below this a band is doing nothing anyone can hear, so it counts as flat. */
        private const val SETTLED_DB = 0.01f

        /** Same idea for the balance trim, where the scale is -1 to 1. */
        private const val SETTLED_BALANCE = 0.0005f

        private const val MIN_Q = 0.05f
        private const val MIN_HZ = 10f

        /** Keeps `tan` away from its pole at Nyquist. */
        private const val MAX_FREQUENCY_FRACTION = 0.45f

        /** Safe noise floor threshold to prevent floating point denormals. */
        private const val DENORMAL_FLOOR = 1e-12f
    }
}
