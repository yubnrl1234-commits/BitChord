package com.music.bitchord.playback.dsp

/** Per-stage status published for the UI. */
data class StageStatus(
    val id: String,
    val active: Boolean,
    val bypassed: Boolean,
    val latencyFrames: Int,
    /** Per-stage reason when bypassed: e.g. "unsupported format". */
    val bypassReason: String? = null,
)

/**
 * Observable status of the float DSP chain. Exposed through
 * DspStatusBus.status (PlaybackService publishes it after every settings or
 * output-routing change).
 */
data class DspStatus(
    val stages: List<StageStatus> = emptyList(),
    val totalLatencyFrames: Int = 0,
    /** "bit-perfect", "passthrough", "unsupported format", or null. */
    val bypassReason: String? = null,
    /** Current computed loudness-compensation shelf gains, in dB. */
    val loudnessBassGainDb: Float = 0f,
    val loudnessTrebleGainDb: Float = 0f,
    /** True when the active route can usually reproduce sub-60 Hz content. */
    val subBassRouteHint: Boolean = false,
    val anyStageActive: Boolean = false,
    /** Adaptive quality reductions active for this chain (empty when none). */
    val qualityReductions: List<String> = emptyList(),
) {
    fun stage(id: String): StageStatus? = stages.firstOrNull { it.id == id }
}
