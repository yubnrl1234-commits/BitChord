package com.music.bitchord.playback.audio

import com.music.bitchord.playback.dsp.SubHarmonicSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * Octave-down sub-harmonic synthesizer. The mono sum is band-limited to
 * roughly 40-120 Hz (4th-order high-pass + low-pass), its zero crossings drive
 * a phase-locked half-frequency oscillator, and a 25 Hz high-pass removes DC
 * before the result is mixed equally into both channels. OFF by default and
 * bit-exact when inactive; mono and multichannel streams pass through untouched.
 */
class SubHarmonicProcessor {
    @Volatile
    var settings: SubHarmonicSettings = SubHarmonicSettings()
        private set

    private var sampleRate = 48_000
    private var channelCount = 0

    val isActive: Boolean
        get() = settings.isActive && channelCount == 2

    // Band-limit biquad coefficients (two cascaded sections per edge).
    private var hpB0 = 1f; private var hpB1 = 0f; private var hpB2 = 0f; private var hpA1 = 0f; private var hpA2 = 0f
    private var lpB0 = 1f; private var lpB1 = 0f; private var lpB2 = 0f; private var lpA1 = 0f; private var lpA2 = 0f
    private var subHpB0 = 1f; private var subHpB1 = 0f; private var subHpB2 = 0f
    private var subHpA1 = 0f; private var subHpA2 = 0f

    private var hpZ1 = 0f; private var hpZ2 = 0f
    private var hp2Z1 = 0f; private var hp2Z2 = 0f
    private var lpZ1 = 0f; private var lpZ2 = 0f
    private var lp2Z1 = 0f; private var lp2Z2 = 0f
    private var lp3Z1 = 0f; private var lp3Z2 = 0f
    private var subZ1 = 0f; private var subZ2 = 0f

    private var env = 0f
    private var envAttack = 0f
    private var envRelease = 0f
    private var mixSmooth = 0f
    private var mix = 0f
    private var targetMix = 0f

    private var prevLow = 0f
    private var prevCrossFrame = -1
    private var frameCounter = 0
    private var periodFrames = 0f
    private var freqEstimate = 70f
    private var phase = 0f
    private var silentFrames = 0
    private var locked = false
    private var lowAbsentFrames = 0
    private var monoEnv = 0f
    private var monoAttack = 0f
    private var monoRelease = 0f
    private var wasActive = false

    fun applySettings(value: SubHarmonicSettings) {
        settings = value
        targetMix = if (value.isActive) value.normalizedLevel * SubHarmonicSettings.MAX_MIX else 0f
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(1)
        this.channelCount = channelCount
        val sr = this.sampleRate.toFloat()
        envAttack = 1f - exp(-1f / (0.002f * sr))
        envRelease = 1f - exp(-1f / (0.150f * sr))
        mixSmooth = 1f - exp(-1f / (0.020f * sr))
        monoAttack = 1f - exp(-1f / (0.002f * sr))
        monoRelease = 1f - exp(-1f / (0.050f * sr))
        highPass(40f, 0.707f) // band high-pass
        lowPass(120f, 0.707f) // band low-pass
        subHighPass(25f, 0.707f) // DC / safety high-pass
        clearState()
    }

    fun process(block: AudioBlock) {
        if (!isActive) {
            if (wasActive) {
                clearState()
                wasActive = false
            }
            return
        }
        if (block.channelCount != 2) return
        wasActive = true
        val samples = block.samples
        val frames = minOf(block.frameCount, samples.size / 2)
        if (frames <= 0) return
        val target = targetMix
        val mixStep = mixSmooth
        var m = mix
        val sr = sampleRate.toFloat()
        var e = env
        var h1z1 = hpZ1; var h1z2 = hpZ2
        var h2z1 = hp2Z1; var h2z2 = hp2Z2
        var l1z1 = lpZ1; var l1z2 = lpZ2
        var l2z1 = lp2Z1; var l2z2 = lp2Z2
        var l3z1 = lp3Z1; var l3z2 = lp3Z2
        var sz1 = subZ1; var sz2 = subZ2
        var prev = prevLow
        var prevCross = prevCrossFrame
        var period = periodFrames
        var fEst = freqEstimate
        var ph = phase
        var silent = silentFrames
        var absent = lowAbsentFrames
        var me = monoEnv
        var fc = frameCounter

        var i = 0
        var f = 0
        while (f < frames) {
            var l = samples[i]
            var r = samples[i + 1]
            if (!l.isFinite()) { l = 0f; samples[i] = 0f }
            if (!r.isFinite()) { r = 0f; samples[i + 1] = 0f }
            val mono = (l + r) * 0.5f
            if (abs(l) < 1e-6f && abs(r) < 1e-6f) {
                if (silent < 1000) silent++
            } else {
                silent = 0
            }

            // 4th-order 40 Hz high-pass.
            var y = hpB0 * mono + h1z1
            h1z1 = hpB1 * mono - hpA1 * y + h1z2
            h1z2 = hpB2 * mono - hpA2 * y
            var y2 = hpB0 * y + h2z1
            h2z1 = hpB1 * y - hpA1 * y2 + h2z2
            h2z2 = hpB2 * y - hpA2 * y2
            // 4th-order 120 Hz low-pass.
            var z = lpB0 * y2 + l1z1
            l1z1 = lpB1 * y2 - lpA1 * z + l1z2
            l1z2 = lpB2 * y2 - lpA2 * z
            var low2 = lpB0 * z + l2z1
            l2z1 = lpB1 * z - lpA1 * low2 + l2z2
            l2z2 = lpB2 * z - lpA2 * low2
            val low = lpB0 * low2 + l3z1
            l3z1 = lpB1 * low2 - lpA1 * low + l3z2
            l3z2 = lpB2 * low2 - lpA2 * low

            if (abs(h1z1) < 1e-20f) h1z1 = 0f
            if (abs(l1z1) < 1e-20f) l1z1 = 0f

            val absLow = abs(low)
            e += (if (absLow > e) envAttack else envRelease) * (absLow - e)
            if (absLow < 1e-20f) e = 0f
            // If the low band stays absent for a few ms, clear the envelope so
            // filter start-up ringing cannot leave a sub-harmonic tail on input
            // that has no low content.
            if (absLow < ENV_GATE * 0.25f) {
                if (absent < 1000) absent++
                if (absent > 240) e = 0f
            } else {
                absent = 0
            }
            val absMono = abs(mono)
            me += (if (absMono > me) monoAttack else monoRelease) * (absMono - me)

            if (silent > 64) {
                e = 0f
                ph = 0f
                locked = false
                prev = 0f
                prevCross = -1
                period = 0f
                locked = false
                absent = 0
                me = 0f
                sz1 = 0f
                sz2 = 0f
            }

            var crossing = false
            if (prev < 0f && low >= 0f) {
                crossing = true
                if (prevCross >= 0) {
                    val p = (fc - prevCross).toFloat()
                    if (p > 4f && p < sr / 25f) {
                        period = if (period == 0f) p else period + 0.35f * (p - period)
                        val measured = sr / period
                        if (measured in 30f..120f) {
                            fEst += 0.25f * (measured - fEst)
                        }
                    }
                }
                prevCross = fc
            }
            prev = low

            if (crossing && !locked) {
                // Start the half-frequency oscillator at phase zero once; afterwards
                // it runs freely at the tracked frequency (a full sub cycle spans
                // two input crossings, so re-zeroing every crossing would double it).
                ph = 0f
                locked = true
            }
            ph += (PI.toFloat() * fEst / sr)
            if (ph >= (2.0 * PI).toFloat()) ph -= (2.0 * PI).toFloat()
            if (ph < 0f) ph = 0f

            m += (target - m) * mixStep
            var sub = if (e > ENV_GATE && e > me * LOW_DOMINANCE) sin(ph) * e * ENVELOPE_SCALE * m else 0f
            if (sub != 0f) {
                // 25 Hz high-pass: removes DC and very low rumble.
                val out = subHpB0 * sub + sz1
                sz1 = subHpB1 * sub - subHpA1 * out + sz2
                sz2 = subHpB2 * sub - subHpA2 * out
                if (abs(sz1) < 1e-20f) sz1 = 0f
                if (abs(sz2) < 1e-20f) sz2 = 0f
                sub = out
                if (!sub.isFinite()) sub = 0f
                samples[i] = l + sub
                samples[i + 1] = r + sub
            }

            i += 2
            f++
            fc++
        }
        env = e
        hpZ1 = h1z1; hpZ2 = h1z2
        hp2Z1 = h2z1; hp2Z2 = h2z2
        lpZ1 = l1z1; lpZ2 = l1z2
        lp2Z1 = l2z1; lp2Z2 = l2z2
        lp3Z1 = l3z1; lp3Z2 = l3z2
        subZ1 = sz1; subZ2 = sz2
        mix = m
        prevLow = prev
        prevCrossFrame = prevCross
        periodFrames = period
        freqEstimate = fEst
        phase = ph
        frameCounter = fc
        silentFrames = silent
        lowAbsentFrames = absent
        monoEnv = me
    }

    fun flush() {
        clearState()
        wasActive = false
    }

    fun reset() {
        clearState()
        settings = SubHarmonicSettings()
        targetMix = 0f
        wasActive = false
    }

    private fun clearState() {
        hpZ1 = 0f; hpZ2 = 0f
        hp2Z1 = 0f; hp2Z2 = 0f
        lpZ1 = 0f; lpZ2 = 0f
        lp2Z1 = 0f; lp2Z2 = 0f
        lp3Z1 = 0f; lp3Z2 = 0f
        subZ1 = 0f; subZ2 = 0f
        env = 0f
        mix = 0f
        prevLow = 0f
        prevCrossFrame = -1
        locked = false
        frameCounter = 0
        periodFrames = 0f
        freqEstimate = 70f
        phase = 0f
        silentFrames = 0
        lowAbsentFrames = 0
        monoEnv = 0f
    }

    private fun highPass(freqHz: Float, q: Float) {
        val f = freqHz.coerceAtMost(sampleRate * 0.45f)
        val w = 2.0 * PI * f / sampleRate
        val cosW = kotlin.math.cos(w)
        val alpha = kotlin.math.sin(w) / (2.0 * q)
        val a0 = 1 + alpha
        hpB0 = ((1 + cosW) / 2 / a0).toFloat()
        hpB1 = (-(1 + cosW) / a0).toFloat()
        hpB2 = hpB0
        hpA1 = (-2 * cosW / a0).toFloat()
        hpA2 = ((1 - alpha) / a0).toFloat()
    }

    private fun lowPass(freqHz: Float, q: Float) {
        val f = freqHz.coerceAtMost(sampleRate * 0.45f)
        val w = 2.0 * PI * f / sampleRate
        val cosW = kotlin.math.cos(w)
        val alpha = kotlin.math.sin(w) / (2.0 * q)
        val a0 = 1 + alpha
        lpB0 = ((1 - cosW) / 2 / a0).toFloat()
        lpB1 = ((1 - cosW) / a0).toFloat()
        lpB2 = lpB0
        lpA1 = (-2 * cosW / a0).toFloat()
        lpA2 = ((1 - alpha) / a0).toFloat()
    }

    private fun subHighPass(freqHz: Float, q: Float) {
        val f = freqHz.coerceAtMost(sampleRate * 0.45f)
        val w = 2.0 * PI * f / sampleRate
        val cosW = kotlin.math.cos(w)
        val alpha = kotlin.math.sin(w) / (2.0 * q)
        val a0 = 1 + alpha
        subHpB0 = ((1 + cosW) / 2 / a0).toFloat()
        subHpB1 = (-(1 + cosW) / a0).toFloat()
        subHpB2 = subHpB0
        subHpA1 = (-2 * cosW / a0).toFloat()
        subHpA2 = ((1 - alpha) / a0).toFloat()
    }

    companion object {
        const val ENV_GATE = 5e-4f
        const val ENVELOPE_SCALE = 0.75f
        const val LOW_DOMINANCE = 0.05f
    }
}
