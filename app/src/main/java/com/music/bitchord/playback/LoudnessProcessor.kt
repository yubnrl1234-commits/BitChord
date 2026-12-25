package com.music.bitchord.playback

import com.music.bitchord.playback.audio.AudioBlock
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Loudness normalization, applied inside one player's own DSP chain, plus the
 * peak limiter that keeps the result — and a crossfade built on it — from
 * clipping.
 *
 * ## Why per player, not a session effect
 *
 * This used to be a single platform `LoudnessEnhancer` on the audio session
 * both players share. One effect means one gain, so at every crossfade the
 * outgoing track was re-levelled to the *incoming* track's figure the moment
 * the blend began: a quiet-mastered song leaving was suddenly boosted, a loud
 * one suddenly ducked, for the whole length of the overlap. Here each player
 * carries its own track's gain, so the two sides of a blend are each levelled
 * for the song they are actually playing.
 *
 * ## Which track
 *
 * The gain is read lazily through [gainFor] on the audio thread rather than
 * pushed in as a number. A YouTube figure often resolves a few seconds after
 * the track starts (the substitute lookup wins the race), and a pushed value
 * needed a retry timer to pick it up; a lazy read picks it up on the next
 * block, glided rather than stepped.
 *
 * [mediaId] is the track this chain is processing. At a gapless boundary the
 * sink calls [onStreamBoundary], which promotes [nextMediaId] at the exact
 * sample the new track begins — the service's own track-change callback
 * fires when the track becomes *audible*, which is an AudioTrack buffer too
 * late for a chain that runs ahead of the speaker.
 *
 * ## The limiter
 *
 * Only engages when a positive normalization gain could push a track past
 * full scale, or while [holdLimiter] says an earlier stage — the equaliser,
 * analog warmth, the convolver, a widener — could have. A 5 ms look-ahead
 * delay gives the gain a short ramp before a peak arrives: attack is a
 * fast one-pole whose time constant is tied to the look-ahead (about 0.36 ms
 * at 48 kHz), release is 80 ms. The old per-sample instant attack followed
 * every peak of the waveform, so on a hot Room + Warmth signal the gain
 * reduction chattered at audio rate — heard as a fast crackly artefact.
 * The gain reduction now moves smoothly, and the output stays under the
 * ceiling.
 *
 * It sits at the end of the chain so an EQ boost that normalization then
 * turns down was never an over, and limiting it on the way through would
 * have squashed it for nothing. When no stage is active it parks and the
 * chain is bit-exact again (the look-ahead is only engaged while limiting
 * may be needed).
 *
 * ## Blend trim
 *
 * [setBlendTrim] is what the crossfade drives, and it is a plain gain, not a
 * lower limiter ceiling. Two tracks faded equal-power sum to more than either
 * alone — up to 1.41 at the midpoint — so a little headroom is taken off both
 * while they overlap. It was first done by limiting each side's peaks to
 * `1 / (inGain + outGain)`, which on modern masters (peaking near 0 dBFS
 * almost continuously) meant limiting both songs by 3 dB for the whole blend:
 * audible pumping and grit, heard as the two songs clashing. A smooth trim of
 * `1 / sqrt(inGain + outGain)` costs at most 1.5 dB at the midpoint, keeps
 * the sum's peaks within 1.19 — rare enough to leave to the mixer — and
 * changes no waveform's shape.
 */
class LoudnessProcessor {

    /** Linear gain for a media id: 1 when unknown or normalization is off. Must be thread-safe. */
    @Volatile
    var gainFor: (String) -> Float = { 1f }

    /** The track this chain is currently processing. */
    @Volatile
    var mediaId: String? = null

    /** The track that follows [mediaId] gaplessly on this player, if any. */
    @Volatile
    var nextMediaId: String? = null

    @Volatile
    private var trimTarget = 1f

    /**
     * Keeps the limiter running even with no gain of this stage's own to
     * apply. Set by [com.music.bitchord.playback.audio.DspChain] before every
     * block, on the audio thread, from whether any earlier stage is active.
     */
    var holdLimiter = false

    /** True while the last processed block was scaled or limited. */
    var isActive: Boolean = false
        private set

    /** Current limiter gain reduction in dB (0 when no reduction). Updated per block. */
    @Volatile
    var gainReductionDb: Float = 0f
        private set

    /**
     * Test-only capture of the per-frame applied gain reduction (linear).
     * Null in production; when set the audio thread writes plain floats into
     * this preallocated array and never allocates.
     */
    var debugGainReduction: FloatArray? = null
    var debugGainReductionCount: Int = 0

    private var sampleRate = 0
    private var channelCount = 0
    private var currentGain = 1f
    private var currentTrim = 1f
    private var reduction = 1f
    private var glideCoef = 1f
    private var releaseCoef = 1f
    private var attackCoef = 1f
    private var lookaheadFrames = 0

    // Look-ahead state, all preallocated in configure().
    private var delayChannels = 0
    private val frameScratch = FloatArray(MAX_LOOKAHEAD_CHANNELS)
    private var delayLine = FloatArray(0)
    private var delayPos = 0
    private var queueSeq = LongArray(0)
    private var queueValue = FloatArray(0)
    private var queueHead = 0
    private var queueSize = 0
    private var frameSeq = 0L

    /**
     * Look-ahead is only engaged while there is audio that may reach the
     * limiter: any DSP stage is active ([holdLimiter]), the limiter has
     * already seen an over on this track, or the current block contains one.
     * A plain gain (attenuation or blend trim) with no overs stays sample
     * aligned and never touches the delay line.
     */
    private var lookaheadEngaged = false

    /** Set by anything that breaks continuity, so the next block snaps rather than glides. */
    @Volatile
    private var snap = true

    /** Points this chain at a track, and the one after it. Called from the app thread. */
    fun track(mediaId: String?, nextMediaId: String?) {
        this.mediaId = mediaId
        this.nextMediaId = nextMediaId
    }

    /**
     * Headroom taken off this track while it overlaps another: 1 between
     * transitions, a little lower during one. Glided on the audio thread.
     */
    fun setBlendTrim(value: Float) {
        trimTarget = value.coerceIn(MIN_TRIM, 1f)
    }

    fun onStreamBoundary() {
        nextMediaId?.let { mediaId = it }
        snap = true
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        glideCoef = coefficient(GLIDE_SECONDS, sampleRate)
        releaseCoef = coefficient(RELEASE_SECONDS, sampleRate)
        lookaheadFrames = if (sampleRate <= 0) 0 else (LOOKAHEAD_SECONDS * sampleRate).roundToInt().coerceAtLeast(1)
        // Attack time constant tied to the look-ahead: the gain gets ~14 time
        // constants of advance warning before a peak leaves the delay line.
        attackCoef = if (lookaheadFrames <= 0) 1f else (1.0 - exp(-14.0 / lookaheadFrames)).toFloat()
        delayChannels = channelCount.coerceIn(1, MAX_LOOKAHEAD_CHANNELS)
        delayLine = FloatArray(lookaheadFrames * delayChannels)
        val qCap = lookaheadFrames + 2
        queueSeq = LongArray(qCap)
        queueValue = FloatArray(qCap)
        snap = true
        clearLimiterState()
    }

    fun flush() {
        reduction = 1f
        snap = true
        isActive = false
        gainReductionDb = 0f
        clearLimiterState()
    }

    fun reset() {
        sampleRate = 0
        channelCount = 0
        reduction = 1f
        snap = true
        isActive = false
        gainReductionDb = 0f
        clearLimiterState()
    }

    private fun clearLimiterState() {
        delayLine.fill(0f)
        queueSeq.fill(0L)
        queueValue.fill(0f)
        delayPos = 0
        queueHead = 0
        queueSize = 0
        frameSeq = 0L
    }

    fun process(block: AudioBlock) {
        // Use the block's own channel count and clamp to the buffer that is
        // actually present: Media3 can deliver a block of any size or channel
        // layout (route/format change), and the limiter must never index past it.
        val channels = block.channelCount
        if (block.frameCount == 0 || channels < 1 || sampleRate <= 0) return
        val samples = block.samples
        val frames = minOf(block.frameCount, samples.size / channels)
        if (frames <= 0) return

        val targetGain = targetGain()
        val targetTrim = trimTarget
        if (snap) {
            currentGain = targetGain
            currentTrim = targetTrim
            snap = false
            lookaheadEngaged = false
            clearLimiterState()
        }
        // Parked: nothing to scale and nothing that could clip. Returning before
        // touching a sample keeps the chain bit-exact while normalization is off
        // or the track happens to need no correction.
        if (!holdLimiter && targetGain == 1f && targetTrim >= 1f &&
            abs(currentGain - 1f) < SETTLED && currentTrim >= 1f - SETTLED && reduction >= PARK_REDUCTION
        ) {
            currentGain = 1f
            currentTrim = 1f
            reduction = 1f
            gainReductionDb = 0f
            isActive = false
            lookaheadEngaged = false
            if (delayPos != 0 || queueSize != 0 || frameSeq != 0L) clearLimiterState()
            return
        }

        isActive = true
        val debug = debugGainReduction
        var debugIndex = debugGainReductionCount
        // Decide whether this block needs the look-ahead delay line. A block
        // whose largest sample, even after the gain glide, cannot pass the
        // ceiling is a plain gain and runs sample-aligned with no delay.
        var needsLookahead = holdLimiter || lookaheadEngaged
        if (!needsLookahead) {
            val maxScale = maxOf(abs(currentGain), abs(targetGain)) * maxOf(currentTrim, targetTrim)
            var blockPeak = 0f
            for (i in 0 until frames * channels) {
                val a = abs(samples[i])
                if (a > blockPeak) blockPeak = a
            }
            if (blockPeak * maxScale > LIMIT) needsLookahead = true
        }
        if (needsLookahead && !lookaheadEngaged) {
            lookaheadEngaged = true
            clearLimiterState()
        }
        val useLookahead = needsLookahead && lookaheadFrames > 0 && channels <= delayChannels
        val qCap = queueValue.size
        var qHead = queueHead
        var qSize = queueSize
        var dPos = delayPos
        var seq = frameSeq
        var gain = currentGain
        var trim = currentTrim
        var gr = reduction

        var index = 0
        for (frame in 0 until frames) {
            gain += (targetGain - gain) * glideCoef
            trim += (targetTrim - trim) * glideCoef
            val scale = gain * trim

            if (useLookahead) {
                // Read the delayed frame (old input), then store the new one.
                val slot = dPos * delayChannels
                var peak = 0f
                for (channel in 0 until channels) {
                    frameScratch[channel] = delayLine[slot + channel]
                    val value = samples[index + channel]
                    val magnitude = abs(value)
                    if (magnitude > peak) peak = magnitude
                    delayLine[slot + channel] = if (value.isFinite()) value else 0f
                }
                peak *= scale
                if (!peak.isFinite()) peak = 0f

                // Monotonic queue of peaks over the look-ahead window.
                while (qSize > 0) {
                    val back = (qHead + qSize - 1) % qCap
                    if (queueValue[back] <= peak) qSize-- else break
                }
                val tail = (qHead + qSize) % qCap
                queueValue[tail] = peak
                queueSeq[tail] = seq
                qSize++
                val minSeq = seq - lookaheadFrames
                while (qSize > 0 && queueSeq[qHead] < minSeq) {
                    qHead = (qHead + 1) % qCap
                    qSize--
                }
                val windowPeak = if (qSize > 0) queueValue[qHead] else peak
                val wanted = if (windowPeak > LIMIT) LIMIT / windowPeak else 1f
                gr = if (wanted < gr) {
                    gr + (wanted - gr) * attackCoef
                } else {
                    gr + (wanted - gr) * releaseCoef
                }
                if (!gr.isFinite()) gr = wanted
                if (gr < 0f) gr = 0f
                if (gr > 1f) gr = 1f
                if (debug != null && debugIndex < debug.size) {
                    debug[debugIndex++] = gr
                }
                val applied = scale * gr
                for (channel in 0 until channels) {
                    val out = frameScratch[channel] * applied
                    samples[index + channel] = if (out.isFinite()) out else 0f
                }
                if (++dPos == lookaheadFrames) dPos = 0
                seq++
            } else if (needsLookahead) {
                // Safety fallback for an unexpected channel layout: same
                // smoothed attack/release shape, without the delay line.
                var peak = 0f
                for (channel in 0 until channels) {
                    val magnitude = abs(samples[index + channel])
                    if (magnitude > peak) peak = magnitude
                }
                peak *= scale
                val wanted = if (peak > LIMIT) LIMIT / peak else 1f
                gr = if (wanted < gr) {
                    gr + (wanted - gr) * attackCoef
                } else {
                    gr + (wanted - gr) * releaseCoef
                }
                if (!gr.isFinite()) gr = wanted
                if (gr < 0f) gr = 0f
                if (gr > 1f) gr = 1f
                if (debug != null && debugIndex < debug.size) {
                    debug[debugIndex++] = gr
                }
                val applied = scale * gr
                for (channel in 0 until channels) {
                    val out = samples[index + channel] * applied
                    samples[index + channel] = if (out.isFinite()) out else 0f
                }
            } else {
                // Plain gain, sample aligned, no over can leave this block.
                gr = 1f
                if (debug != null && debugIndex < debug.size) {
                    debug[debugIndex++] = gr
                }
                for (channel in 0 until channels) {
                    val out = samples[index + channel] * scale
                    samples[index + channel] = if (out.isFinite()) out else 0f
                }
            }
            index += channels
        }
        currentGain = gain
        currentTrim = trim
        reduction = gr
        queueHead = qHead
        queueSize = qSize
        delayPos = dPos
        frameSeq = seq
        debugGainReductionCount = debugIndex
        gainReductionDb = if (gr >= 1f) 0f else (20.0 * log10(gr.toDouble())).toFloat().coerceAtMost(0f)
    }

    private fun targetGain(): Float = mediaId?.let { runCatching { gainFor(it) }.getOrNull() } ?: 1f

    private fun coefficient(seconds: Double, rate: Int): Float =
        if (rate <= 0) 1f else (1.0 - exp(-1.0 / (seconds * rate))).toFloat()

    companion object {
        /** Just under full scale, so float and 16-bit outputs round the same way. */
        private const val LIMIT = 0.985f

        /** Never let a trim request take more than 6 dB off a track. */
        private const val MIN_TRIM = 0.5f

        /** Time constant for gain and trim changes: long enough not to zipper. */
        private const val GLIDE_SECONDS = 0.04

        /** How quickly the limiter lets go after a peak. */
        private const val RELEASE_SECONDS = 0.08

        /** Look-ahead delay: enough warning for the gain to settle before a peak. */
        const val LOOKAHEAD_SECONDS = 0.005

        /** Widest channel layout the limiter keeps a delay line for. */
        private const val MAX_LOOKAHEAD_CHANNELS = 8

        private const val SETTLED = 1e-4f

        /** Little enough reduction left (about 0.25 dB) to drop it outright when parking. */
        private const val PARK_REDUCTION = 0.97f
    }
}
