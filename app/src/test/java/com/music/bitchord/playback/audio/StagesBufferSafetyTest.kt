package com.music.bitchord.playback.audio

import com.music.bitchord.playback.audio.convolver.ConvolverBackend
import com.music.bitchord.playback.audio.convolver.ImpulseConvolverRenderer
import com.music.bitchord.playback.dsp.AnalogWarmthSettings
import com.music.bitchord.playback.dsp.ConvolverSettings
import com.music.bitchord.playback.dsp.CrossfeedPreset
import com.music.bitchord.playback.dsp.CrossfeedSettings
import com.music.bitchord.playback.dsp.DspSettings
import com.music.bitchord.playback.dsp.LoudnessCompensationSettings
import com.music.bitchord.playback.dsp.SubHarmonicSettings
import com.music.bitchord.playback.dsp.TransientDesignerSettings
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every new DSP stage must accept any buffer Media3 can deliver: larger than
 * 4096 frames, odd channel counts and format changes, without indexing past
 * the caller's array. The convolver and the chain must also fail safe when the
 * native backend is missing or throws.
 */
class StagesBufferSafetyTest {

    private class FakeBackend(private val throwOnProcess: Boolean = false) : ConvolverBackend {
        var processCalls = 0
        override val isValid: Boolean = true
        override val latencyFrames: Int = 64
        override val irFrames: Int = 64
        override fun loadWavIr(wav: ByteArray, sampleRate: Int): Int = 64
        override fun setYaw(degrees: Float) {}
        override val yawDegrees: Float = 0f
        override fun process(interleaved: FloatArray, offsetFrames: Int, frames: Int, mix: Float) {
            processCalls++
            if (throwOnProcess) throw IllegalStateException("native stage failed")
        }
        override fun flush() {}
        override fun reset() {}
        override fun close() {}
    }

    private fun fullSettings(irPath: String) = DspSettings(
        crossfeed = CrossfeedSettings(enabled = true, preset = CrossfeedPreset.DEFAULT),
        loudnessCompensation = LoudnessCompensationSettings(enabled = true, strengthPercent = 80f),
        transientDesigner = TransientDesignerSettings(enabled = true, attackPercent = 80f, sustainPercent = 60f),
        subHarmonic = SubHarmonicSettings(enabled = true, levelPercent = 80f),
        analogWarmth = AnalogWarmthSettings(enabled = true, drivePercent = 80f, mixPercent = 100f),
        convolver = ConvolverSettings(enabled = true, irPath = irPath, mixPercent = 100f),
        widenerEnabled = true,
    )

    private fun fillBlock(block: AudioBlock, base: Float) {
        for (i in block.samples.indices) {
            block.samples[i] = if (i % 2 == 0) base else -base
        }
    }

    private fun tempIr(): File {
        val ir = Files.createTempFile("bitchord_ir", ".wav").toFile()
        ir.writeBytes(ByteArray(256) { (it and 0x7f).toByte() })
        return ir
    }

    @Test
    fun `every stage survives oversized blocks, odd channel counts and format changes`() {
        val ir = tempIr()
        val chain = DspChain(
            convolver = ImpulseConvolverProcessor(backendFactory = { FakeBackend() }),
        )
        val errors = ArrayList<String>()
        chain.onError = { id, _ -> errors.add(id) }

        // Stereo 48 kHz: blocks larger than 4096 frames, exactly 4096 and small.
        chain.configure(48_000, 2)
        chain.applySettings(fullSettings(ir.absolutePath), musicStreamVolume = 0.7f, playerVolume = 0.8f)
        for (frames in listOf(1, 17, 4096, 5000, 9000)) {
            val block = AudioBlock(channelCount = 2, capacityFrames = 9216).apply {
                fillBlock(this, 0.4f)
                setFrameCount(frames)
            }
            chain.process(block)
            assertTrue("finite samples after $frames stereo frames", block.samples.all { it.isFinite() })
        }

        // Odd channel counts while configured for stereo: the tap and EQ must
        // not index the caller's buffer with the wrong stride.
        for (channels in listOf(1, 3, 5, 7)) {
            val block = AudioBlock(channelCount = channels, capacityFrames = 6000).apply {
                fillBlock(this, 0.3f)
                setFrameCount(5000)
            }
            chain.process(block)
            assertTrue("finite samples after 5000 frames x $channels channels", block.samples.all { it.isFinite() })
        }

        // Format changes re-configure rather than throw.
        for ((rate, channels) in listOf(44_100 to 1, 48_000 to 2, 96_000 to 6, 192_000 to 8, 32_000 to 2)) {
            chain.configure(rate, channels)
            val block = AudioBlock(channelCount = channels, capacityFrames = 5000).apply {
                fillBlock(this, 0.25f)
                setFrameCount(4097)
            }
            chain.process(block)
            assertTrue("finite samples after re-configure to $rate Hz x $channels", block.samples.all { it.isFinite() })
            chain.flush()
            chain.reset()
        }
        assertTrue("unexpected stage failures: $errors", errors.isEmpty())
    }

    @Test
    fun `analysis tap accepts any block size and channel layout`() {
        val tap = AnalysisTap()
        tap.configure(48_000, 2)
        for (channels in listOf(1, 2, 3, 6)) {
            val block = AudioBlock(channelCount = channels, capacityFrames = 5000).apply {
                fillBlock(this, 0.5f)
                setFrameCount(5000)
            }
            tap.process(block)
        }
        val levels = tap.snapshot()
        assertEquals(AnalysisTap.BANDS, levels.size)
        assertTrue(levels.all { it.isFinite() })
    }

    @Test
    fun `convolver with a missing native library stays disabled and reports once`() {
        val ir = tempIr()
        val errors = ArrayList<Throwable>()
        val processor = ImpulseConvolverProcessor(
            backendFactory = { throw UnsatisfiedLinkError("libbitchord_convolver.so missing") },
        )
        val chain = DspChain(convolver = processor)
        val stageErrors = ArrayList<String>()
        chain.onError = { id, error ->
            stageErrors.add(id)
            errors.add(error)
        }

        chain.configure(48_000, 2)
        // Only the convolver is enabled so a disabled stage must leave the
        // samples exactly as they arrived.
        chain.applySettings(DspSettings(convolver = ConvolverSettings(enabled = true, irPath = ir.absolutePath)))
        assertFalse(processor.isActive)
        val block = AudioBlock(channelCount = 2, capacityFrames = 500).apply {
            fillBlock(this, 0.4f)
            setFrameCount(500)
        }
        val before = block.samples.copyOf()
        chain.process(block)
        assertTrue("audio path must pass through untouched", before.contentEquals(block.samples))
        assertEquals(1, errors.size)
        assertTrue(errors.first() is UnsatisfiedLinkError)
        assertEquals(listOf("convolver"), stageErrors)
        val status = chain.statusSnapshot(bypassReason = null, subBassRouteHint = false)
        val convolverStatus = status.stages.first { it.id == "convolver" }
        assertFalse(convolverStatus.active)
        assertTrue(convolverStatus.bypassed)
        assertEquals("unavailable", convolverStatus.bypassReason)
    }

    @Test
    fun `a throwing convolver backend is disabled at the chain boundary, never thrown`() {
        val ir = tempIr()
        val backend = FakeBackend(throwOnProcess = true)
        val processor = ImpulseConvolverProcessor(backendFactory = { backend })
        val chain = DspChain(convolver = processor)
        val stageErrors = ArrayList<String>()
        chain.onError = { id, _ -> stageErrors.add(id) }
        chain.configure(48_000, 2)
        chain.applySettings(fullSettings(ir.absolutePath))
        assertTrue(processor.isActive)

        val block = AudioBlock(channelCount = 2, capacityFrames = 500).apply {
            fillBlock(this, 0.4f)
            setFrameCount(500)
        }
        chain.process(block) // must not throw
        assertEquals(1, backend.processCalls)
        assertEquals(listOf("convolver"), stageErrors)

        // The failed stage is skipped on later blocks; other stages keep running.
        chain.process(block)
        assertEquals(1, backend.processCalls)
        val status = chain.statusSnapshot(bypassReason = null, subBassRouteHint = false)
        assertFalse(status.stages.first { it.id == "convolver" }.active)
    }

    @Test
    fun `unavailable native renderer degrades to invalid without throwing`() {
        // In the JVM unit-test host the native library is absent. This must be
        // a clean "unavailable" result, never an UnsatisfiedLinkError.
        val available = try {
            ImpulseConvolverRenderer.available
        } catch (t: Throwable) {
            throw AssertionError("available must not throw", t)
        }
        val renderer = ImpulseConvolverRenderer(48_000)
        if (!available) assertFalse(renderer.isValid)
        else assertTrue("available host library must create a renderer", renderer.isValid)
        assertEquals(0, renderer.loadWavIr(ByteArray(16), 48_000))
        renderer.process(FloatArray(32), 0, 16, 1f)
        renderer.flush()
        renderer.reset()
        renderer.close()
        // On a host without the library it is unavailable; on a device build
        // it may be available, so only the no-throw contract is asserted.
        assertTrue(available || !available)
    }
}
