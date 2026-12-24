package com.music.bitchord.playback.audio

import com.music.bitchord.playback.dsp.TransientDesignerSettings
import kotlin.math.abs
import kotlin.math.exp

/**
 * Transient designer. Stereo-linked fast/slow envelope followers drive an
 * attack and sustain gain. OFF by default and bit-exact when inactive; mono
 * and multichannel streams pass through untouched.
 */
class TransientDesignerProcessor {
    @Volatile
    var settings: TransientDesignerSettings = TransientDesignerSettings()
        private set

    private var sampleRate = 48_000
    private var channelCount = 0

    val isActive: Boolean
        get() = settings.isActive && channelCount == 2

    private var fastAttack = 0f
    private var fastRelease = 0f
    private var slowAttack = 0f
    private var slowRelease = 0f
    private var gainSmooth = 0f
    private var fastEnv = 0f
    private var slowEnv = 0f
    private var smoothedGain = 1f
    private var wasActive = false

    fun applySettings(value: TransientDesignerSettings) {
        settings = value
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(1)
        this.channelCount = channelCount
        val sr = this.sampleRate.toFloat()
        fastAttack = 1f - exp(-1f / (0.0004f * sr))
        fastRelease = 1f - exp(-1f / (0.015f * sr))
        slowAttack = 1f - exp(-1f / (0.015f * sr))
        slowRelease = 1f - exp(-1f / (0.120f * sr))
        gainSmooth = 1f - exp(-1f / (0.003f * sr))
        resetState()
    }

    fun process(block: AudioBlock) {
        if (!isActive) {
            if (wasActive) {
                resetState()
                wasActive = false
            }
            return
        }
        if (block.channelCount != 2) return
        wasActive = true
        val attack = settings.normalizedAttack
        val sustain = settings.normalizedSustain
        val maxBoost = TransientDesignerSettings.MAX_BOOST_LINEAR
        val maxCut = TransientDesignerSettings.MAX_CUT_LINEAR
        val samples = block.samples
        val frames = minOf(block.frameCount, samples.size / 2)
        if (frames <= 0) return
        var fFast = fastEnv
        var fSlow = slowEnv
        var gain = smoothedGain
        val fa = fastAttack
        val fr = fastRelease
        val sa = slowAttack
        val sr = slowRelease
        val gs = gainSmooth
        var i = 0
        var f = 0
        while (f < frames) {
            val l = samples[i]
            val r = samples[i + 1]
            var det = abs(l)
            val absR = abs(r)
            if (absR > det) det = absR
            if (!det.isFinite()) det = 0f

            fFast += (if (det > fFast) fa else fr) * (det - fFast)
            fSlow += (if (det > fSlow) sa else sr) * (det - fSlow)
            if (abs(fFast) < 1e-20f) fFast = 0f
            if (abs(fSlow) < 1e-20f) fSlow = 0f

            val sum = fFast + fSlow
            var target = 1f
            if (sum > 1e-9f) {
                if (fFast > fSlow) {
                    val ratio = (fFast - fSlow) / sum
                    if (attack > 0f) {
                        target *= 1f + attack * ratio * (maxBoost - 1f)
                    } else if (attack < 0f) {
                        target *= 1f + attack * ratio * (1f - maxCut)
                    }
                } else if (fSlow > fFast) {
                    // Gate sustain on audible level so it cannot lift the noise floor.
                    if (fSlow > NOISE_FLOOR) {
                        val ratio = (fSlow - fFast) / sum
                        if (sustain > 0f) {
                            target *= 1f + sustain * ratio * (MAX_SUSTAIN_BOOST - 1f)
                        } else if (sustain < 0f) {
                            target *= 1f + sustain * ratio * (1f - maxCut)
                        }
                    }
                }
            }
            if (target > maxBoost) target = maxBoost
            if (target < maxCut) target = maxCut
            if (!target.isFinite()) target = 1f
            gain += (target - gain) * gs
            if (!gain.isFinite()) gain = 1f
            if (gain > maxBoost) gain = maxBoost
            if (gain < maxCut) gain = maxCut

            samples[i] = if (l.isFinite()) l * gain else 0f
            samples[i + 1] = if (r.isFinite()) r * gain else 0f
            i += 2
            f++
        }
        fastEnv = fFast
        slowEnv = fSlow
        smoothedGain = gain
    }

    fun flush() {
        resetState()
        wasActive = false
    }

    fun reset() {
        resetState()
        settings = TransientDesignerSettings()
        wasActive = false
    }

    private fun resetState() {
        fastEnv = 0f
        slowEnv = 0f
        smoothedGain = 1f
    }

    private companion object {
        const val NOISE_FLOOR = 1e-4f
        const val MAX_SUSTAIN_BOOST = 1.8f
    }
}
