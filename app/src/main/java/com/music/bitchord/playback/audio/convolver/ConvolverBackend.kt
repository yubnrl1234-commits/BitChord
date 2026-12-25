package com.music.bitchord.playback.audio.convolver

/**
 * Backend contract for the impulse-response convolver stage. The production
 * implementation is [ImpulseConvolverRenderer] over the native partitioned-FFT
 * convolver; tests can supply a fake.
 */
interface ConvolverBackend : AutoCloseable {
    val isValid: Boolean
    val latencyFrames: Int
    val irFrames: Int

    /** Loads a RIFF/WAVE IR for [sampleRate]. Returns IR frames, or 0 on failure. */
    fun loadWavIr(wav: ByteArray, sampleRate: Int): Int

    /** Sets the active IR length cap in seconds for future loads (1 s default, 2 s max). */
    fun setMaxIrSeconds(seconds: Float) {}

    /**
     * Audio-thread-safe adaptive quality reduction: cap convolution to the
     * first second of the IR. No allocation; plain flag write in the backend.
     */
    fun setQualityReduced(reduced: Boolean) {}

    /** Yaw hook only: no HRIR dataset is bundled, so this does not change audio. */
    fun setYaw(degrees: Float)
    val yawDegrees: Float

    /** Processes [frames] interleaved stereo frames in place. Allocation-free. */
    fun process(interleaved: FloatArray, offsetFrames: Int, frames: Int, mix: Float)

    fun flush()
    fun reset()
}
