package com.music.bitchord.playback.audio

import com.music.bitchord.playback.dsp.CrossfeedSettings
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

/**
 * Stereo BS2B/Meier-style crossfeed. OFF by default and bit-exact when
 * inactive. Mono and multichannel streams pass through untouched.
 *
 * Topology follows the published libbs2b description: a first-order low-pass
 * path at the preset cutoff per channel feeds the opposite channel through a
 * gain derived from the preset level (GB_lo = -level*5/6 - 3 dB, as in libbs2b
 * bs2b.c). A stereo difference is folded across at low frequencies only, while
 * a centred mono signal cancels the difference and stays centred.
 * Reference: https://bs2b.sourceforge.net/ and libbs2b bs2b.h/bs2b.c (MIT).
 */
class CrossfeedProcessor {
    @Volatile
    var settings: CrossfeedSettings = CrossfeedSettings()
        private set

    val isActive: Boolean get() = settings.isActive && channelCount == 2

    @Volatile private var targetCutoffHz: Float = CrossfeedSettings.DEFAULT_CUTOFF_HZ
    @Volatile private var targetFeed: Float = 0f

    private var sampleRate: Int = 48_000
    private var channelCount: Int = 0
    private var currentCutoffHz: Float = CrossfeedSettings.DEFAULT_CUTOFF_HZ
    private var lpCoef: Float = 0f
    private var feed: Float = 0f
    private var smoothCoef: Float = 0f
    private var lpL: Float = 0f
    private var lpR: Float = 0f
    private var wasActive: Boolean = false

    fun applySettings(value: CrossfeedSettings) {
        settings = value
        if (value.isActive) {
            targetCutoffHz = value.effectiveCutoffHz
            // libbs2b low-frequency feed gain in dB.
            val feedDb = -value.effectiveLevelDb * (5f / 6f) - 3f
            targetFeed = 10f.pow(feedDb / 20f)
        } else {
            targetCutoffHz = CrossfeedSettings.DEFAULT_CUTOFF_HZ
            targetFeed = 0f
        }
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(1)
        this.channelCount = channelCount
        smoothCoef = 1f - exp(-1f / (0.02f * this.sampleRate))
        currentCutoffHz = targetCutoffHz
        lpCoef = coefficient(currentCutoffHz)
        if (!settings.isActive) feed = 0f
        lpL = 0f
        lpR = 0f
        wasActive = false
    }

    fun process(block: AudioBlock) {
        if (!settings.isActive) {
            if (wasActive) {
                lpL = 0f
                lpR = 0f
                feed = 0f
                wasActive = false
            }
            return
        }
        if (channelCount != 2 || block.channelCount != 2) return
        wasActive = true
        if (currentCutoffHz != targetCutoffHz) {
            currentCutoffHz += (targetCutoffHz - currentCutoffHz) * 0.05f
            lpCoef = coefficient(currentCutoffHz)
        }
        val target = targetFeed
        val smooth = smoothCoef
        val a = lpCoef
        val samples = block.samples
        val frames = minOf(block.frameCount, samples.size / 2)
        if (frames <= 0) return
        var f = feed
        var left = lpL
        var right = lpR
        var i = 0
        val end = frames * 2
        while (i < end) {
            val l = samples[i]
            val r = samples[i + 1]
            f += (target - f) * smooth
            left += a * (l - left)
            right += a * (r - right)
            if (abs(left) < 1e-20f) left = 0f
            if (abs(right) < 1e-20f) right = 0f
            samples[i] = l + f * (right - left)
            samples[i + 1] = r + f * (left - right)
            i += 2
        }
        feed = f
        lpL = left
        lpR = right
    }

    fun flush() {
        lpL = 0f
        lpR = 0f
        feed = 0f
        wasActive = false
    }

    fun reset() {
        flush()
        settings = CrossfeedSettings()
        targetCutoffHz = CrossfeedSettings.DEFAULT_CUTOFF_HZ
        targetFeed = 0f
    }

    private fun coefficient(cutoffHz: Float): Float {
        val w = (2.0 * Math.PI * cutoffHz / sampleRate).toFloat()
        return (1f - exp(-w)).coerceIn(0.0001f, 1f)
    }
}
