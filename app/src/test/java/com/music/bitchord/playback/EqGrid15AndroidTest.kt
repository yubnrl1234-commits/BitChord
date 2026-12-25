package com.music.bitchord.playback

import com.music.bitchord.playback.audio.AudioBlock
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EqGrid15AndroidTest {

    private fun block(): AudioBlock {
        val block = AudioBlock(channelCount = 2, capacityFrames = 512)
        for (i in 0 until 512 * 2) block.samples[i] = sin(i * 0.02).toFloat()
        return block
    }

    @Test
    fun `inactive zero bands are skipped and only active sections run`() {
        val tenActive = List(15) { i -> if (i < 10) 2f else 0f }
        val fifteenActive = List(15) { 2f }
        val p10 = EqualizerProcessor().apply {
            configure(48_000, 2)
            setTuning(true, EqGrid15.curve(tenActive), 0f)
        }
        val p15 = EqualizerProcessor().apply {
            configure(48_000, 2)
            setTuning(true, EqGrid15.curve(fifteenActive), 0f)
        }
        val b = block()
        for (p in listOf(p10, p15)) {
            repeat(40) {
                b.reset(512)
                p.process(b)
            }
        }
        assertEquals(10, p10.activeSectionCount)
        assertEquals(15, p15.activeSectionCount)
    }

    @Test
    fun `all zero curve returns the input bit exactly and runs no sections`() {
        val processor = EqualizerProcessor()
        processor.configure(48_000, 2)
        processor.setTuning(true, EqGrid15.curve(List(15) { 0f }), 0f)
        val block = AudioBlock(channelCount = 2, capacityFrames = 256)
        for (i in 0 until 256 * 2) block.samples[i] = sin(i * 0.05).toFloat()
        val expected = block.samples.copyOf(512)
        block.reset(256)
        processor.process(block)
        assertEquals(0, processor.activeSectionCount)
        for (i in expected.indices) {
            assertEquals(expected[i].toRawBits(), block.samples[i].toRawBits())
        }
    }

    @Test
    fun `fifteen active bands process the audio path with no allocation`() {
        val bands = List(15) { i -> if (i % 3 == 0) 2f else -1f }
        val curve = EqGrid15.curve(bands)
        val processor = EqualizerProcessor()
        processor.configure(48_000, 2)
        processor.setTuning(true, curve, 0f)
        val block = block()
        repeat(2_000) {
            block.reset(512)
            processor.process(block)
        }
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val allocatedBytes = Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getCurrentThreadAllocatedBytes")
        repeat(500) {
            block.reset(512)
            processor.process(block)
        }
        val overheadStart = allocatedBytes.invoke(bean) as Long
        val overhead = (allocatedBytes.invoke(bean) as Long) - overheadStart
        val before = allocatedBytes.invoke(bean) as Long
        repeat(500) {
            block.reset(512)
            processor.process(block)
        }
        val allocated = ((allocatedBytes.invoke(bean) as Long) - before) - overhead
        assertTrue("15-band EQ audio path allocated $allocated bytes", allocated <= 0L)
    }

    @Test
    fun `measure per-block CPU at ten and fifteen active bands`() {
        val configs = listOf(
            10 to List(15) { i -> if (i < 10) 2f else 0f },
            15 to List(15) { 2f },
        )
        val blocks = 4_000
        val frames = 512
        val results = HashMap<Int, Double>()
        for ((bandCount, gains) in configs) {
            val processor = EqualizerProcessor()
            processor.configure(48_000, 2)
            processor.setTuning(true, EqGrid15.curve(gains), 0f)
            val block = block()
            // Warm up the interpreter/JIT and settle the glide.
            repeat(3_000) {
                block.reset(frames)
                processor.process(block)
            }
            val start = System.nanoTime()
            repeat(blocks) {
                block.reset(frames)
                processor.process(block)
            }
            val elapsedNs = System.nanoTime() - start
            val nsPerBlock = elapsedNs.toDouble() / blocks
            results[bandCount] = nsPerBlock
            println(
                "EQ_BENCH bands=$bandCount blocks=$blocks frames=$frames " +
                    "nsPerBlock=${"%.1f".format(nsPerBlock)} " +
                    "usPerBlock=${"%.3f".format(nsPerBlock / 1_000.0)} " +
                    "nsPerFrame=${"%.3f".format(nsPerBlock / frames)}"
            )
        }
        val ten = results.getValue(10)
        val fifteen = results.getValue(15)
        assertTrue(ten > 0.0 && fifteen > 0.0)
        assertTrue("15 bands must stay in the same cost class as 10", fifteen < ten * 4.0)
    }
}
