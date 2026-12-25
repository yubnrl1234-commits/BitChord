package com.music.bitchord.playback.audio.convolver

/**
 * JNI bridge to the native uniform partitioned-FFT impulse-response convolver
 * (native/convolver/). Only user-supplied WAV IRs are loaded; no HRIR dataset
 * is bundled, so there is no binaural HRIR mode.
 *
 * [loadWavIr] runs on the control thread (parsing, resampling, normalization,
 * FFT partitioning). After that, [process] runs on the playback thread, takes
 * the Java array with critical access and performs no allocation or locking.
 */
class ImpulseConvolverRenderer(val sampleRate: Int) : ConvolverBackend {

    @Volatile
    private var handle: Long = try {
        if (available && sampleRate > 0) nativeCreate(sampleRate) else 0L
    } catch (_: Throwable) {
        // Linked library without the expected symbol (ABI/version mismatch):
        // report unavailable instead of crashing.
        0L
    }

    override val isValid: Boolean
        get() = handle != 0L

    override val latencyFrames: Int
        get() {
            val h = handle
            return if (h != 0L) try { nativeLatencyFrames(h) } catch (_: Throwable) { 0 } else 0
        }

    override val irFrames: Int
        get() {
            val h = handle
            return if (h != 0L) try { nativeIrFrames(h) } catch (_: Throwable) { 0 } else 0
        }

    override fun loadWavIr(wav: ByteArray, sampleRate: Int): Int {
        val h = handle
        if (h == 0L || wav.isEmpty() || sampleRate != this.sampleRate) return 0
        return try {
            nativeLoadWav(h, wav, sampleRate)
        } catch (_: Throwable) {
            0
        }
    }

    override fun setMaxIrSeconds(seconds: Float) {
        val h = handle
        if (h != 0L) try { nativeSetMaxIrSeconds(h, seconds) } catch (_: Throwable) { }
    }

    override fun setQualityReduced(reduced: Boolean) {
        val h = handle
        if (h != 0L) try { nativeSetQualityReduced(h, reduced) } catch (_: Throwable) { }
    }

    /** Reserved yaw hook for a future HRIR renderer; no audio effect today. */
    override fun setYaw(degrees: Float) {
        val h = handle
        if (h != 0L) try { nativeSetYaw(h, degrees) } catch (_: Throwable) { }
    }

    override val yawDegrees: Float
        get() {
            val h = handle
            return if (h != 0L) try { nativeYaw(h) } catch (_: Throwable) { 0f } else 0f
        }

    override fun process(interleaved: FloatArray, offsetFrames: Int, frames: Int, mix: Float) {
        val h = handle
        if (h == 0L || frames <= 0) return
        if (offsetFrames < 0 || offsetFrames + frames > interleaved.size / 2) return
        try {
            nativeProcess(h, interleaved, offsetFrames, frames, mix)
        } catch (_: Throwable) {
            // The native stage failed: stop using it. The processor's
            // process() checks `isValid` through its cached backend, so a
            // failed call leaves the samples untouched.
            handle = 0L
        }
    }

    override fun flush() {
        val h = handle
        if (h != 0L) try { nativeClear(h) } catch (_: Throwable) { }
    }

    override fun reset() {
        val h = handle
        if (h != 0L) try { nativeClear(h) } catch (_: Throwable) { }
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) try { nativeDestroy(h) } catch (_: Throwable) { }
    }

    companion object {
        /**
         * The native library loads from the system path on Android. Unit tests
         * on a Linux host compile the same C++ sources and pass the library
         * path in this system property; when it is absent nothing changes.
         */
        val available: Boolean = runCatching {
            val hostPath = System.getProperty("bitchord.host.native")
            if (!hostPath.isNullOrBlank()) {
                System.load(hostPath)
                true
            } else {
                System.loadLibrary("bitchord_convolver")
            }
        }.isSuccess

        @JvmStatic private external fun nativeCreate(sampleRate: Int): Long
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeLoadWav(handle: Long, wav: ByteArray, sampleRate: Int): Int
        @JvmStatic private external fun nativeLatencyFrames(handle: Long): Int
        @JvmStatic private external fun nativeIrFrames(handle: Long): Int
        @JvmStatic private external fun nativeSetYaw(handle: Long, degrees: Float)
        @JvmStatic private external fun nativeYaw(handle: Long): Float
        @JvmStatic private external fun nativeSetMaxIrSeconds(handle: Long, seconds: Float)
        @JvmStatic private external fun nativeSetQualityReduced(handle: Long, reduced: Boolean)
        @JvmStatic private external fun nativeClear(handle: Long)
        @JvmStatic private external fun nativeProcess(
            handle: Long,
            interleaved: FloatArray,
            offsetFrames: Int,
            frames: Int,
            mix: Float,
        )
    }
}
