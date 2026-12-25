package com.music.bitchord.playback.audio

import com.music.bitchord.playback.EqBand
import com.music.bitchord.playback.EqBandType
import com.music.bitchord.playback.parametricCurve
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisTapTest {

    private val sampleRate = 48_000

    @Test
    fun `a 1 kHz tone peaks the 1 kHz octave band`() {
        val tap = AnalysisTap()
        tap.configure(sampleRate, 2)
        val block = AudioBlock(channelCount = 2, capacityFrames = 4096)
        var n = 0
        repeat(12) { // 1.024 s
            for (f in 0 until 4096) {
                val s = (0.4 * sin(2 * PI * 1_000.0 * (n + f) / sampleRate)).toFloat()
                block.samples[f * 2] = s
                block.samples[f * 2 + 1] = s
            }
            block.reset(4096)
            tap.process(block)
            n += 4096
        }
        val levels = tap.snapshot()
        val peakBand = levels.indices.maxByOrNull { levels[it] }!!
        // 1 kHz is index 5 in [31.5, 63, 125, 250, 500, 1000, ...].
        assertEquals(5, peakBand)
        assertTrue("1 kHz band should dominate 500 Hz", levels[5] > levels[4] + 6f)
        assertTrue("1 kHz band should dominate 2 kHz", levels[5] > levels[6] + 6f)
    }

    @Test
    fun `analysis tap runs before the equalizer so EQ does not feed back into it`() {
        val chainNoEq = DspChain()
        val chainWithEq = DspChain()
        chainNoEq.configure(sampleRate, 2)
        chainWithEq.configure(sampleRate, 2)
        chainWithEq.equalizer.setTuning(
            enabled = true,
            curve = parametricCurve(listOf(EqBand(EqBandType.PEAK, 1_000f, 12f, 1.0f))),
            balance = 0f,
        )

        val block = AudioBlock(channelCount = 2, capacityFrames = 4096)
        var n = 0
        repeat(12) {
            for (f in 0 until 4096) {
                val s = (0.3 * sin(2 * PI * 1_000.0 * (n + f) / sampleRate)).toFloat()
                block.samples[f * 2] = s
                block.samples[f * 2 + 1] = s
            }
            block.reset(4096)
            chainNoEq.process(block)
            // Restore the original samples for the second chain.
            for (f in 0 until 4096) {
                val s = (0.3 * sin(2 * PI * 1_000.0 * (n + f) / sampleRate)).toFloat()
                block.samples[f * 2] = s
                block.samples[f * 2 + 1] = s
            }
            block.reset(4096)
            chainWithEq.process(block)
            n += 4096
        }
        val a = chainNoEq.analysis.snapshot()
        val b = chainWithEq.analysis.snapshot()
        var maxDiff = 0f
        for (i in 0 until 10) {
            val d = abs(a[i] - b[i])
            if (d > maxDiff) maxDiff = d
        }
        assertEquals("analysis must see the pre-EQ signal", 0f, maxDiff, 0.01f)
    }

    @Test
    fun `analysis tap and chain allocate nothing on the audio path`() {
        val chain = DspChain()
        chain.configure(sampleRate, 2)
        val block = AudioBlock(channelCount = 2, capacityFrames = 512)
        for (i in 0 until 512 * 2) block.samples[i] = sin(i * 0.02).toFloat()
        repeat(2_000) {
            block.reset(512)
            chain.process(block)
        }
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val allocatedBytes = Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getCurrentThreadAllocatedBytes")
        // Warm the measurement loop itself, then measure steady state.
        repeat(500) {
            block.reset(512)
            chain.process(block)
        }
        // Reflection boxes its return value and arguments; calibrate that fixed cost
        // with an empty window so only allocations inside process() remain. Take the
        // minimum of several windows: a rare JVM safepoint/deopt event can allocate
        // once in a window, while a leak inside process() allocates in every window.
        val windows = LongArray(4) {
            val overheadStart = allocatedBytes.invoke(bean) as Long
            val overhead = (allocatedBytes.invoke(bean) as Long) - overheadStart
            val before = allocatedBytes.invoke(bean) as Long
            repeat(500) {
                block.reset(512)
                chain.process(block)
            }
            ((allocatedBytes.invoke(bean) as Long) - before) - overhead
        }
        val allocated = windows.min()
        assertTrue("audio-path process() allocated $allocated bytes (windows ${windows.joinToString()})", allocated <= 0L)
    }

    @Test
    fun `measure analysis tap CPU cost per second of audio`() {
        val tap = AnalysisTap()
        tap.configure(sampleRate, 2)
        val block = AudioBlock(channelCount = 2, capacityFrames = 4096)
        for (i in 0 until 4096 * 2) block.samples[i] = sin(i * 0.03).toFloat()

        // Warm up.
        repeat(100) {
            block.reset(4096)
            tap.process(block)
        }
        val blocks = 2_500 // 2500 * 4096 / 48000 = ~213 seconds of audio
        val start = System.nanoTime()
        repeat(blocks) {
            block.reset(4096)
            tap.process(block)
        }
        val elapsedNs = System.nanoTime() - start
        val audioSeconds = blocks * 4096.0 / sampleRate
        val nsPerAudioSecond = elapsedNs / audioSeconds
        val realtimePercent = (elapsedNs / 1e9) / audioSeconds * 100.0
        println(
            "AnalysisTap CPU (JVM host, not phone): %.2f ms per audio-second, %.2f%% of realtime".format(
                nsPerAudioSecond / 1_000_000.0,
                realtimePercent,
            ),
        )
        assertTrue(
            "analysis tap should be far faster than realtime, got $realtimePercent%",
            realtimePercent < 25.0,
        )
    }
}
