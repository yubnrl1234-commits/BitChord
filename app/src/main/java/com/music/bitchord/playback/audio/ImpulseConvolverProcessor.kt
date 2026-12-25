package com.music.bitchord.playback.audio

import com.music.bitchord.playback.audio.convolver.ConvolverBackend
import com.music.bitchord.playback.audio.convolver.ImpulseConvolverRenderer
import com.music.bitchord.playback.dsp.ConvolverSettings
import java.io.File

/**
 * User-supplied impulse-response convolution stage. OFF by default and
 * bit-exact passthrough when inactive or when no valid IR is loaded. Stereo
 * only: mono, multichannel and Dolby Atmos streams pass through untouched.
 *
 * The WAV file named by [ConvolverSettings.irPath] is read and handed to the
 * native partitioned-FFT backend on the control side; the native backend
 * decodes, resamples to the configured sample rate, energy-normalizes the IR
 * with a peak cap, truncates it to the active length cap (1 s by default,
 * 2 s when [ConvolverSettings.allowLongIr] is set), and reports its latency.
 * No allocation happens in [process].
 *
 * Only user-supplied WAV IRs are supported. No HRIR dataset is bundled, so
 * there is no binaural HRIR mode; [setYaw] is a hook only.
 */
class ImpulseConvolverProcessor(
    private val backendFactory: (Int) -> ConvolverBackend? = ::nativeConvolverBackend,
) {
    @Volatile
    var settings: ConvolverSettings = ConvolverSettings()
        private set

    @Volatile
    private var backend: ConvolverBackend? = null

    @Volatile
    private var yaw: Float = 0f

    private var sampleRate: Int = 48_000
    private var channelCount: Int = 0
    private var loadedPath: String = ""
    private var loadedLongIr: Boolean = false
    private var loadedBytes: ByteArray? = null
    private val retired = ArrayList<ConvolverBackend>()
    private var wasActive: Boolean = false

    /** True after the adaptive guard capped the active IR to one second. */
    @Volatile
    var qualityReduced: Boolean = false
        private set

    /** Non-fatal failures of the convolver (IR read, native backend); never throws. */
    var onError: ((Throwable) -> Unit)? = null

    private fun report(error: Throwable) {
        try {
            onError?.invoke(error)
        } catch (_: Throwable) {
        }
    }

    val isActive: Boolean
        get() = settings.isActive && channelCount == 2 && (backend?.irFrames ?: 0) > 0

    val latencyFrames: Int
        get() = if (isActive) backend?.latencyFrames ?: 0 else 0

    /** Loaded IR length in frames at the configured rate, or 0. */
    val irFrames: Int
        get() = if (channelCount == 2) backend?.irFrames ?: 0 else 0

    /** Current yaw hook value in degrees; does not alter the audio. */
    val yawDegrees: Float
        get() = backend?.yawDegrees ?: yaw

    fun applySettings(value: ConvolverSettings) {
        settings = value
        val path = value.irPath.trim()
        val longIr = value.allowLongIr
        if (path == loadedPath && longIr == loadedLongIr) return
        val samePath = path == loadedPath && loadedBytes != null
        if (path.isEmpty() || !value.enabled) {
            // Drop the current IR; reading is deferred until the path is
            // enabled, and re-applying the same path later will load it.
            loadedPath = ""
            loadedLongIr = longIr
            loadedBytes = null
            rebuildBackend()
            return
        }
        loadedPath = path
        loadedLongIr = longIr
        loadedBytes = if (samePath) {
            loadedBytes
        } else {
            try {
                File(path).readBytes()
            } catch (t: Throwable) {
                // Missing or unreadable IR: leave the stage disabled and report it.
                report(t)
                null
            }
        }
        rebuildBackend()
    }

    /** Audio-thread-safe: caps the convolver to the first second of the IR. */
    fun setQualityReduced(reduced: Boolean) {
        qualityReduced = reduced
        backend?.setQualityReduced(reduced)
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(1)
        this.channelCount = channelCount
        rebuildBackend()
        wasActive = false
    }

    fun process(block: AudioBlock) {
        val current = backend
        val s = settings
        if (!s.isActive || channelCount != 2 || block.channelCount != 2 ||
            current == null || current.irFrames == 0
        ) {
            if (wasActive) {
                current?.flush()
                wasActive = false
            }
            return
        }
        val frames = minOf(block.frameCount, block.samples.size / 2)
        if (frames <= 0) return
        wasActive = true
        current.process(block.samples, 0, frames, s.normalizedMix)
    }

    fun flush() {
        backend?.flush()
        wasActive = false
    }

    fun reset() {
        backend?.reset()
        wasActive = false
    }

    /**
     * Reserved yaw hook (degrees, clamped to -180..180). There is no bundled
     * HRIR dataset or head tracking, so this never changes the audio.
     */
    fun setYaw(degrees: Float) {
        val clamped = if (degrees.isFinite()) degrees.coerceIn(-180f, 180f) else 0f
        yaw = clamped
        backend?.setYaw(clamped)
    }

    private fun rebuildBackend() {
        val old = backend
        backend = null
        if (old != null) {
            retired.add(old)
            while (retired.size > MAX_RETIRED) {
                runCatching { retired.removeAt(0).close() }
            }
        }
        val bytes = loadedBytes
        if (channelCount != 2 || bytes == null) return
        val created = try {
            backendFactory(sampleRate)
        } catch (t: Throwable) {
            // Missing native library or backend failure: stay disabled.
            report(t)
            null
        } ?: return
        if (!created.isValid) {
            runCatching { created.close() }
            return
        }
        // Default IR cap is 1 s; 2 s only when explicitly requested.
        runCatching { created.setMaxIrSeconds(if (loadedLongIr) 2f else 1f) }
        runCatching { created.setQualityReduced(qualityReduced) }
        val frames = try {
            created.loadWavIr(bytes, sampleRate)
        } catch (t: Throwable) {
            report(t)
            0
        }
        if (frames <= 0) {
            runCatching { created.close() }
            return
        }
        runCatching { created.setYaw(yaw) }
        backend = created
    }

    companion object {
        /** Uniform partition size of the native convolver, in frames. */
        const val BLOCK_FRAMES = 256

        /** Older backends are closed only after newer swaps have settled. */
        private const val MAX_RETIRED = 3

        private fun nativeConvolverBackend(sampleRate: Int): ConvolverBackend? {
            if (!ImpulseConvolverRenderer.available) return null
            return ImpulseConvolverRenderer(sampleRate).takeIf { it.isValid }
        }
    }
}
