package com.music.bitchord.playback.audio

import com.music.bitchord.playback.ParametricEq
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin

/**
 * Read-only live tonal analysis tap.
 *
 * Runs first in [DspChain], before any EQ or other shaping, so the measurement
 * always describes the signal as decoded and EQ changes cannot feed back into
 * it. Ten octave-band biquad band-pass filters feed leaky energy integrators;
 * every ~50 ms the levels are published into a preallocated double buffer that
 * the control coroutine reads every 2 s.
 *
 * The audio-thread path allocates nothing, takes no locks and runs no
 * analysis or learning: it only filters, integrates and copies ten floats.
 */
class AnalysisTap {

    /** Off while bit-perfect or passthrough bypass is active. */
    @Volatile
    var enabled: Boolean = true

    private var sampleRate = 0
    private var channelCount = 0

    private val b0 = FloatArray(BANDS)
    private val b1 = FloatArray(BANDS)
    private val b2 = FloatArray(BANDS)
    private val a1 = FloatArray(BANDS)
    private val a2 = FloatArray(BANDS)

    /** Per-band integrator states for the band-pass biquads (transposed direct form II). */
    private val z1 = FloatArray(BANDS)
    private val z2 = FloatArray(BANDS)

    /** Leaky energy per band. */
    private val energy = FloatArray(BANDS)

    /** Double buffer of published band levels in dB, and the active slot index. */
    private val published = Array(2) { FloatArray(BANDS) { SILENCE_DB } }
    @Volatile
    private var publishedIndex = 0

    /** 0 = reader idle, 1 = control side is copying the front buffer. */
    private val readerBusy = AtomicInteger(0)

    private var leakCoefficient = 0f
    private var publishIntervalFrames = 1
    private var framesSincePublish = 0
    private var samplesProcessed = 0L

    val bandCount: Int get() = BANDS

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        if (sampleRate <= 0) return

        val q = OCTAVE_Q
        for (i in 0 until BANDS) {
            val freq = ParametricEq.OCTAVE_CENTERS_HZ[i].coerceAtMost(sampleRate * 0.45f)
            val w0 = 2.0 * PI * freq / sampleRate
            val sinW0 = sin(w0)
            val cosW0 = cos(w0)
            val alpha = sinW0 / (2.0 * q)
            val a0 = 1.0 + alpha
            // Constant 0 dB peak-gain band-pass (RBJ).
            b0[i] = (alpha / a0).toFloat()
            b1[i] = 0f
            b2[i] = (-alpha / a0).toFloat()
            a1[i] = ((-2.0 * cosW0) / a0).toFloat()
            a2[i] = ((1.0 - alpha) / a0).toFloat()
        }
        leakCoefficient = (1.0 - exp(-1.0 / (sampleRate * ENERGY_TAU_SECONDS))).toFloat()
        publishIntervalFrames = (sampleRate * PUBLISH_SECONDS).toInt().coerceAtLeast(1)
        reset()
    }

    /** Audio thread: filter, integrate, and occasionally publish a snapshot. No allocation. */
    fun process(block: AudioBlock) {
        if (!enabled || block.frameCount == 0 || sampleRate <= 0) return
        val samples = block.samples
        // Use the block's own channel count and clamp to the buffer that is
        // actually there: Media3 can deliver a block of any size or channel
        // layout (route/format change), and the tap must never index past it.
        val channels = block.channelCount
        if (channels <= 0) return
        val frames = minOf(block.frameCount, samples.size / channels)
        if (frames <= 0) return
        val invChannels = 1f / channels
        val leak = leakCoefficient

        var publishCountdown = publishIntervalFrames - framesSincePublish
        for (frame in 0 until frames) {
            val base = frame * channels
            var mono = samples[base]
            for (c in 1 until channels) mono += samples[base + c]
            mono *= invChannels

            for (band in 0 until BANDS) {
                val y = b0[band] * mono + z1[band]
                z1[band] = b1[band] * mono - a1[band] * y + z2[band]
                z2[band] = b2[band] * mono - a2[band] * y
                energy[band] += (y * y - energy[band]) * leak
            }
            publishCountdown--
            if (publishCountdown <= 0) {
                publish()
                publishCountdown = publishIntervalFrames
                framesSincePublish = 0
            } else {
                framesSincePublish++
            }
        }
        samplesProcessed += frames
    }

    private fun publish() {
        if (readerBusy.get() != 0) return
        val back = 1 - publishedIndex
        val target = published[back]
        for (band in 0 until BANDS) {
            val e = energy[band]
            target[band] = if (e > 0f) (10.0 * log10(e.toDouble() + 1e-12)).toFloat() else SILENCE_DB
        }
        publishedIndex = back
    }

    /**
     * Control side: copies the latest ten band levels (dB) into [out].
     * Returns false only if [out] is too small or the writer is busy.
     */
    fun readLevels(out: FloatArray): Boolean {
        if (out.size < BANDS) return false
        if (!readerBusy.compareAndSet(0, 1)) return false
        val front = publishedIndex
        val source = published[front]
        for (band in 0 until BANDS) out[band] = source[band]
        readerBusy.set(0)
        return true
    }

    /** Control side: last published levels as a fresh array (allocates; not for audio). */
    fun snapshot(): FloatArray {
        val out = FloatArray(BANDS)
        readLevels(out)
        return out
    }

    /** Clears filter memory, energy and published levels. */
    fun reset() {
        z1.fill(0f)
        z2.fill(0f)
        energy.fill(0f)
        for (slot in published.indices) published[slot].fill(SILENCE_DB)
        publishedIndex = 0
        framesSincePublish = 0
        samplesProcessed = 0L
    }

    fun flush() {
        z1.fill(0f)
        z2.fill(0f)
        energy.fill(0f)
        framesSincePublish = 0
    }

    val processedSamples: Long get() = samplesProcessed

    companion object {
        const val BANDS = 10
        const val SILENCE_DB = -120f

        /** About one octave of bandwidth per band. */
        private const val OCTAVE_Q = 1.414f

        /** Energy integrator time constant. */
        private const val ENERGY_TAU_SECONDS = 0.25

        /** How often the audio thread publishes levels to the double buffer. */
        private const val PUBLISH_SECONDS = 0.05
    }
}
