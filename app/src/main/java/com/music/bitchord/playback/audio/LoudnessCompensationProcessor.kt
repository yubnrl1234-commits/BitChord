package com.music.bitchord.playback.audio

import com.music.bitchord.playback.dsp.LoudnessCompensationMath
import com.music.bitchord.playback.dsp.LoudnessCompensationMath.ShelfGains
import com.music.bitchord.playback.dsp.LoudnessCompensationSettings
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Relative equal-loudness shelf compensation. OFF by default and bit-exact
 * when inactive or when the computed gains are zero.
 *
 * The low and high shelf gains follow ISO 226 equal-loudness contours in shape
 * (bass rises faster than treble as level falls) and are capped at +10 dB /
 * +6 dB. Absolute SPL is unknowable: it depends on the transducer, its
 * coupling to the ear and the listener's hearing, none of which the app can
 * measure. This stage is therefore a relative approximation driven only by
 * the music stream volume x player volume against a user-set reference level.
 * ISO 226:2003 is referenced for the contour relationship; no table is copied.
 */
class LoudnessCompensationProcessor {
    @Volatile
    var settings: LoudnessCompensationSettings = LoudnessCompensationSettings()
        private set

    /** Current computed shelf gains in dB (target values exposed in DspStatus). */
    @Volatile
    var bassGainDb: Float = 0f
        private set
    @Volatile
    var trebleGainDb: Float = 0f
        private set

    val isActive: Boolean
        get() = settings.isActive && (bassGainDb > 0.001f || trebleGainDb > 0.001f)

    private var musicStreamVolume = 1f
    private var playerVolume = 1f

    private var sampleRate = 48_000
    private var channelCount = 0

    private var lowZ1 = FloatArray(0)
    private var lowZ2 = FloatArray(0)
    private var highZ1 = FloatArray(0)
    private var highZ2 = FloatArray(0)

    // Biquad coefficients for the slow (120 Hz) and fast (8 kHz) shelves.
    private var lb0 = 1f; private var lb1 = 0f; private var lb2 = 0f
    private var la1 = 0f; private var la2 = 0f
    private var hb0 = 1f; private var hb1 = 0f; private var hb2 = 0f
    private var ha1 = 0f; private var ha2 = 0f

    private var currentBassDb = 0f
    private var currentTrebleDb = 0f
    private var wasActive = false

    fun applySettings(value: LoudnessCompensationSettings) {
        settings = value
        recompute()
    }

    fun setPlaybackLevels(musicStreamVolume: Float, playerVolume: Float) {
        this.musicStreamVolume = musicStreamVolume
        this.playerVolume = playerVolume
        recompute()
    }

    private fun recompute() {
        val gains: ShelfGains =
            LoudnessCompensationMath.shelfGains(musicStreamVolume, playerVolume, settings)
        bassGainDb = gains.bassDb
        trebleGainDb = gains.trebleDb
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(1)
        this.channelCount = channelCount
        lowZ1 = FloatArray(channelCount)
        lowZ2 = FloatArray(channelCount)
        highZ1 = FloatArray(channelCount)
        highZ2 = FloatArray(channelCount)
        currentBassDb = if (settings.isActive) bassGainDb else 0f
        currentTrebleDb = if (settings.isActive) trebleGainDb else 0f
        updateCoefficients()
        wasActive = false
    }

    fun process(block: AudioBlock) {
        if (!isActive) {
            if (wasActive) {
                clearState()
                currentBassDb = 0f
                currentTrebleDb = 0f
                updateCoefficients()
                wasActive = false
            }
            return
        }
        if (channelCount <= 0 || block.channelCount != channelCount) return
        wasActive = true

        val targetBass = bassGainDb
        val targetTreble = trebleGainDb
        if (!currentBassDb.isFinite()) currentBassDb = 0f
        if (!currentTrebleDb.isFinite()) currentTrebleDb = 0f
        val tau = 0.04f
        val blockSeconds = block.frameCount.toFloat() / sampleRate
        val smooth = 1f - exp(-blockSeconds / tau)
        currentBassDb += (targetBass - currentBassDb) * smooth
        currentTrebleDb += (targetTreble - currentTrebleDb) * smooth
        if (abs(targetBass - currentBassDb) < 0.0005f) currentBassDb = targetBass
        if (abs(targetTreble - currentTrebleDb) < 0.0005f) currentTrebleDb = targetTreble
        updateCoefficients()

        val samples = block.samples
        val frames = block.frameCount
        val channels = channelCount
        val b0L = lb0; val b1L = lb1; val b2L = lb2; val a1L = la1; val a2L = la2
        val b0H = hb0; val b1H = hb1; val b2H = hb2; val a1H = ha1; val a2H = ha2
        var i = 0
        val framesEnd = minOf(frames, samples.size / channels)
        if (framesEnd <= 0) return
        var f = 0
        while (f < framesEnd) {
            var c = 0
            while (c < channels) {
                var x = samples[i + c]
                // Non-finite input must not poison filter state.
                if (!x.isFinite()) x = 0f
                var y = b0L * x + lowZ1[c]
                lowZ1[c] = b1L * x - a1L * y + lowZ2[c]
                lowZ2[c] = b2L * x - a2L * y
                if (abs(lowZ1[c]) < 1e-20f) lowZ1[c] = 0f
                if (abs(lowZ2[c]) < 1e-20f) lowZ2[c] = 0f
                var z = b0H * y + highZ1[c]
                highZ1[c] = b1H * y - a1H * z + highZ2[c]
                highZ2[c] = b2H * y - a2H * z
                if (abs(highZ1[c]) < 1e-20f) highZ1[c] = 0f
                if (abs(highZ2[c]) < 1e-20f) highZ2[c] = 0f
                samples[i + c] = z
                c++
            }
            i += channels
            f++
        }
    }

    fun flush() {
        clearState()
        currentBassDb = if (settings.isActive) bassGainDb else 0f
        currentTrebleDb = if (settings.isActive) trebleGainDb else 0f
        updateCoefficients()
        wasActive = false
    }

    fun reset() {
        clearState()
        settings = LoudnessCompensationSettings()
        musicStreamVolume = 1f
        playerVolume = 1f
        bassGainDb = 0f
        trebleGainDb = 0f
        currentBassDb = 0f
        currentTrebleDb = 0f
        updateCoefficients()
        wasActive = false
    }

    private fun clearState() {
        for (c in lowZ1.indices) {
            lowZ1[c] = 0f
            lowZ2[c] = 0f
            highZ1[c] = 0f
            highZ2[c] = 0f
        }
    }

    private fun updateCoefficients() {
        if (sampleRate <= 0) return
        // Low shelf at 120 Hz, high shelf at 8 kHz, slope S = 1 (RBJ cookbook).
        lowShelf(120f, currentBassDb)
        highShelf(8_000f, currentTrebleDb)
    }

    private fun lowShelf(freqHz: Float, gainDb: Float) {
        val f = freqHz.coerceAtMost(sampleRate * 0.45f)
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * Math.PI * f / sampleRate
        val cosW = kotlin.math.cos(w)
        val sinW = kotlin.math.sin(w)
        val alpha = sinW / 2.0 * sqrt(2.0)
        val aSqrt = sqrt(a)
        val b0 = a * ((a + 1) - (a - 1) * cosW + 2 * aSqrt * alpha)
        val b1 = 2 * a * ((a - 1) - (a + 1) * cosW)
        val b2 = a * ((a + 1) - (a - 1) * cosW - 2 * aSqrt * alpha)
        val a0 = (a + 1) + (a - 1) * cosW + 2 * aSqrt * alpha
        val a1 = -2 * ((a - 1) + (a + 1) * cosW)
        val a2 = (a + 1) + (a - 1) * cosW - 2 * aSqrt * alpha
        lb0 = (b0 / a0).toFloat(); lb1 = (b1 / a0).toFloat(); lb2 = (b2 / a0).toFloat()
        la1 = (a1 / a0).toFloat(); la2 = (a2 / a0).toFloat()
    }

    private fun highShelf(freqHz: Float, gainDb: Float) {
        val f = freqHz.coerceAtMost(sampleRate * 0.45f)
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * Math.PI * f / sampleRate
        val cosW = kotlin.math.cos(w)
        val sinW = kotlin.math.sin(w)
        val alpha = sinW / 2.0 * sqrt(2.0)
        val aSqrt = sqrt(a)
        val b0 = a * ((a + 1) + (a - 1) * cosW + 2 * aSqrt * alpha)
        val b1 = -2 * a * ((a - 1) + (a + 1) * cosW)
        val b2 = a * ((a + 1) + (a - 1) * cosW - 2 * aSqrt * alpha)
        val a0 = (a + 1) - (a - 1) * cosW + 2 * aSqrt * alpha
        val a1 = 2 * ((a - 1) - (a + 1) * cosW)
        val a2 = (a + 1) - (a - 1) * cosW - 2 * aSqrt * alpha
        hb0 = (b0 / a0).toFloat(); hb1 = (b1 / a0).toFloat(); hb2 = (b2 / a0).toFloat()
        ha1 = (a1 / a0).toFloat(); ha2 = (a2 / a0).toFloat()
    }
}
