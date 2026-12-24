package com.music.bitchord.playback.audio

import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.KaraokeProcessor
import com.music.bitchord.playback.LoudnessProcessor
import com.music.bitchord.playback.SpatialAudioProcessor
import com.music.bitchord.playback.TransitionFilterProcessor
import com.music.bitchord.playback.dsp.DspSettings
import com.music.bitchord.playback.dsp.DspStatus
import com.music.bitchord.playback.dsp.StageStatus

/**
 * Composite DSP chain, in the fixed order:
 * AnalysisTap -> Karaoke -> EQ -> loudness compensation -> transient designer ->
 * sub-harmonic -> analog warmth -> impulse convolver -> spatial widener ->
 * crossfeed -> TransitionFilter -> LoudnessProcessor + limiter.
 */
class DspChain(
    val spatial: SpatialAudioProcessor = SpatialAudioProcessor(),
    val equalizer: EqualizerProcessor = EqualizerProcessor(),
    val transition: TransitionFilterProcessor = TransitionFilterProcessor(),
    val loudness: LoudnessProcessor = LoudnessProcessor(),
    /** First: the vocal mask was computed from the track as decoded, before any shaping. */
    val karaoke: KaraokeProcessor = KaraokeProcessor(),
    /** Read-only live tonal tap; sits before every shaping stage. */
    val analysis: AnalysisTap = AnalysisTap(),
    val loudnessCompensation: LoudnessCompensationProcessor = LoudnessCompensationProcessor(),
    val transientDesigner: TransientDesignerProcessor = TransientDesignerProcessor(),
    val subHarmonic: SubHarmonicProcessor = SubHarmonicProcessor(),
    val analogWarmth: AnalogWarmthProcessor = AnalogWarmthProcessor(),
    val crossfeed: CrossfeedProcessor = CrossfeedProcessor(),
    val convolver: ImpulseConvolverProcessor = ImpulseConvolverProcessor(),
) : FloatAudioProcessor {

    private var currentSampleRate: Int = 0
    private var currentChannelCount: Int = 0

    private val analysisStage = AnalysisStage(analysis)
    private val karaokeStage = KaraokeStage(karaoke)
    private val equalizerStage = EqualizerStage(equalizer)
    private val loudnessCompStage = LoudnessCompStage(loudnessCompensation)
    private val transientStage = TransientStage(transientDesigner)
    private val subHarmonicStage = SubHarmonicStage(subHarmonic)
    private val warmthStage = WarmthStage(analogWarmth)
    private val convolverStage = ConvolverStage(convolver)
    private val spatialStage = SpatialStage(spatial)
    private val crossfeedStage = CrossfeedStage(crossfeed)
    private val transitionStage = TransitionStage(transition)
    private val loudnessStage = LoudnessStage(loudness)

    /** Ordered, fixed stage list. */
    val stages: List<DspStage> = listOf(
        analysisStage,
        karaokeStage,
        equalizerStage,
        loudnessCompStage,
        transientStage,
        subHarmonicStage,
        warmthStage,
        convolverStage,
        spatialStage,
        crossfeedStage,
        transitionStage,
        loudnessStage,
    )

    @Volatile
    var settings: DspSettings = DspSettings.DEFAULT
        private set

    /** Stages that failed once and stay bypassed; the audio path is then pre-engine. */
    private val failed = BooleanArray(stages.size)

    /** Non-fatal stage failures; never throws. Set by the service to the crash reporter. */
    var onError: ((String, Throwable) -> Unit)? = null

    init {
        // A convolver failure (missing native library, bad IR) is reported,
        // never thrown into the chain. A missing native library disables the
        // stage for good; the status then reports it as "unavailable".
        convolver.onError = { error ->
            if (error is LinkageError) {
                failed[stages.indexOf(convolverStage)] = true
            }
            reportStage(convolverStage.id, error)
        }
    }

    private fun reportStage(id: String, error: Throwable) {
        try {
            onError?.invoke(id, error)
        } catch (_: Throwable) {
        }
    }

    private inline fun guardStage(index: Int, block: () -> Unit) {
        if (failed[index]) return
        try {
            block()
        } catch (t: Throwable) {
            failed[index] = true
            reportStage(stages[index].id, t)
        }
    }

    /** Applies one immutable snapshot to this chain's stages (control side). */
    fun applySettings(value: DspSettings, musicStreamVolume: Float = 1f, playerVolume: Float = 1f) {
        val active = if (value.bypassAll) DspSettings.DEFAULT else value
        val stereoBypass = value.bypassStereoOnly
        val crossfeedOn = !stereoBypass && active.crossfeed.isActive
        guardStage(3) { loudnessCompensation.applySettings(active.loudnessCompensation) }
        guardStage(3) { loudnessCompensation.setPlaybackLevels(musicStreamVolume, playerVolume) }
        guardStage(4) {
            transientDesigner.applySettings(
                if (stereoBypass) active.transientDesigner.copy(enabled = false) else active.transientDesigner,
            )
        }
        guardStage(5) {
            subHarmonic.applySettings(
                if (stereoBypass) active.subHarmonic.copy(enabled = false) else active.subHarmonic,
            )
        }
        guardStage(6) {
            analogWarmth.applySettings(
                if (stereoBypass) active.analogWarmth.copy(enabled = false) else active.analogWarmth,
            )
        }
        guardStage(9) {
            crossfeed.applySettings(
                if (stereoBypass) active.crossfeed.copy(enabled = false) else active.crossfeed,
            )
        }
        guardStage(7) {
            convolver.applySettings(
                if (stereoBypass) active.convolver.copy(enabled = false) else active.convolver,
            )
        }
        // Widener and BS2B crossfeed are mutually exclusive; crossfeed wins.
        guardStage(8) { spatial.enabled = active.widenerEnabled && !crossfeedOn && !stereoBypass }
        settings = value
    }

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.currentSampleRate = sampleRate
        this.currentChannelCount = channelCount
        // A format change re-configures every healthy stage; a stage that
        // throws is marked failed and skipped instead of throwing again.
        for (i in stages.indices) guardStage(i) { stages[i].configure(sampleRate, channelCount) }
    }

    /** A new track has begun gaplessly on this sink; see [LoudnessProcessor.onStreamBoundary]. */
    fun onStreamBoundary() {
        karaoke.onStreamBoundary()
        loudness.onStreamBoundary()
    }

    override fun process(block: AudioBlock) {
        if (block.frameCount == 0) return

        for (i in stages.indices) {
            if (failed[i]) continue
            val stage = stages[i]
            try {
                if (stage === loudnessStage) {
                    // Evaluate after the shaping stages have processed this block:
                    // equalizer/transition flags can change during their processing.
                    loudness.holdLimiter = dspNeedsLimiter(
                        equalizerShaping = equalizer.isShaping,
                        spatialEnabled = spatial.enabled,
                        transitionFiltering = transition.isFiltering,
                        echoEngaged = transition.isEchoing,
                        loudnessCompensationActive = loudnessCompensation.isActive,
                        transientActive = transientDesigner.isActive,
                        subHarmonicActive = subHarmonic.isActive,
                        warmthActive = analogWarmth.isActive,
                        convolverActive = convolver.isActive,
                        crossfeedActive = crossfeed.isActive,
                    )
                }
                stage.process(block)
            } catch (t: Throwable) {
                // A failing stage is switched off for good; every other stage
                // and the untouched audio path continue.
                failed[i] = true
                reportStage(stage.id, t)
            }
        }
    }

    /** True when any stage that changes samples is active (used for 16-bit dither). */
    val isActive: Boolean
        get() {
            for (i in stages.indices) {
                if (failed[i]) continue
                val stage = stages[i]
                if (stage.altersSignal && stage.isActive) return true
            }
            return false
        }

    val totalLatencyFrames: Int
        get() {
            var sum = 0
            for (i in stages.indices) if (!failed[i]) sum += stages[i].latencyFrames
            return sum
        }

    fun statusSnapshot(bypassReason: String?, subBassRouteHint: Boolean): DspStatus {
        val bypassAll = bypassReason != null
        val unsupported = settings.bypassStereoOnly || currentChannelCount != 2
        val list = ArrayList<StageStatus>(stages.size)
        var latency = 0
        var anyActive = false
        for (i in stages.indices) {
            val stage = stages[i]
            val active = !bypassAll && !failed[i] && stage.isActive
            if (stage.altersSignal && active) anyActive = true
            if (!failed[i]) latency += stage.latencyFrames
            val stageReason = when {
                bypassReason != null -> bypassReason
                failed[i] -> "unavailable"
                stage.stereoOnly && unsupported && requestedActive(stage.id) -> "unsupported format"
                else -> null
            }
            list.add(
                StageStatus(
                    id = stage.id,
                    active = active,
                    bypassed = !active,
                    latencyFrames = if (failed[i]) 0 else stage.latencyFrames,
                    bypassReason = if (!active) stageReason else null,
                ),
            )
        }
        return DspStatus(
            stages = list,
            totalLatencyFrames = latency,
            bypassReason = bypassReason,
            loudnessBassGainDb = loudnessCompensation.bassGainDb,
            loudnessTrebleGainDb = loudnessCompensation.trebleGainDb,
            subBassRouteHint = subBassRouteHint,
            anyStageActive = anyActive,
        )
    }

    private fun requestedActive(id: String): Boolean = when (id) {
        "crossfeed" -> settings.crossfeed.isActive
        "transient_designer" -> settings.transientDesigner.isActive
        "sub_harmonic" -> settings.subHarmonic.isActive
        "analog_warmth" -> settings.analogWarmth.isActive
        "convolver" -> settings.convolver.isActive
        "spatial_widener" -> settings.widenerEnabled
        else -> false
    }

    @Suppress("DEPRECATION")
    override fun flush() {
        for (i in stages.indices) guardStage(i) { stages[i].flush() }
    }

    override fun reset() {
        for (i in stages.indices) guardStage(i) { stages[i].reset() }
    }

    // ---- Stage adapters ----------------------------------------------------

    private class AnalysisStage(private val p: AnalysisTap) : DspStage {
        override val id = "analysis"
        override val isActive get() = p.enabled
        override val altersSignal get() = false
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class KaraokeStage(private val p: KaraokeProcessor) : DspStage {
        private var sampleRate = 0
        override val id = "karaoke"
        override val isActive get() = p.enabled
        override val latencyFrames get() = if (sampleRate > 0 && p.enabled) (p.latencyUs * sampleRate / 1_000_000L).toInt() else 0
        override fun configure(sampleRate: Int, channelCount: Int) {
            this.sampleRate = sampleRate
            p.configure(sampleRate, channelCount)
        }
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class EqualizerStage(private val p: EqualizerProcessor) : DspStage {
        override val id = "equalizer"
        override val isActive get() = p.isShaping || p.isEnabled
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class LoudnessCompStage(private val p: LoudnessCompensationProcessor) : DspStage {
        override val id = "loudness_compensation"
        override val isActive get() = p.isActive
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class TransientStage(private val p: TransientDesignerProcessor) : DspStage {
        override val id = "transient_designer"
        override val stereoOnly get() = true
        override val isActive get() = p.isActive
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class SubHarmonicStage(private val p: SubHarmonicProcessor) : DspStage {
        override val id = "sub_harmonic"
        override val stereoOnly get() = true
        override val isActive get() = p.isActive
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class WarmthStage(private val p: AnalogWarmthProcessor) : DspStage {
        override val id = "analog_warmth"
        override val stereoOnly get() = true
        override val isActive get() = p.isActive
        override val latencyFrames get() = p.latencyFrames
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class ConvolverStage(private val p: ImpulseConvolverProcessor) : DspStage {
        override val id = "convolver"
        override val stereoOnly get() = true
        override val isActive get() = p.isActive
        override val latencyFrames get() = p.latencyFrames
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class SpatialStage(private val p: SpatialAudioProcessor) : DspStage {
        override val id = "spatial_widener"
        override val stereoOnly get() = true
        override val isActive get() = p.enabled
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class CrossfeedStage(private val p: CrossfeedProcessor) : DspStage {
        override val id = "crossfeed"
        override val stereoOnly get() = true
        override val isActive get() = p.isActive
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class TransitionStage(private val p: TransitionFilterProcessor) : DspStage {
        override val id = "transition_filter"
        override val isActive get() = p.isFiltering || p.isEchoing
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }

    private class LoudnessStage(private val p: LoudnessProcessor) : DspStage {
        override val id = "loudness_limiter"
        override val isActive get() = p.isActive
        override fun configure(sampleRate: Int, channelCount: Int) = p.configure(sampleRate, channelCount)
        override fun process(block: AudioBlock) = p.process(block)
        override fun flush() = p.flush()
        override fun reset() = p.reset()
    }
}

/** Whether any stage can lift the mix past full scale and needs the limiter. */
internal fun dspNeedsLimiter(
    equalizerShaping: Boolean,
    spatialEnabled: Boolean,
    transitionFiltering: Boolean,
    echoEngaged: Boolean,
    loudnessCompensationActive: Boolean = false,
    transientActive: Boolean = false,
    subHarmonicActive: Boolean = false,
    warmthActive: Boolean = false,
    convolverActive: Boolean = false,
    crossfeedActive: Boolean = false,
): Boolean = equalizerShaping || spatialEnabled || transitionFiltering || echoEngaged ||
    loudnessCompensationActive || transientActive || subHarmonicActive || warmthActive ||
    convolverActive || crossfeedActive
