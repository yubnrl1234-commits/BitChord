package com.music.bitchord.playback

import com.music.bitchord.playback.audio.AudioBlock
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Test

/** The composed EQ curve must reach both players without allocating on the audio path. */
class EqAudioPathAllocationTest {

    @Test
    fun `composed equalizer curve allocates nothing while processing`() {
        val state = EqState(
            headphone = HeadphoneCorrectionLayer(
                enabled = true,
                bands = listOf(
                    EqBand(EqBandType.LOW_SHELF, 105f, 4f, 0.7f),
                    EqBand(EqBandType.PEAK, 1_000f, 3f, 1.4f),
                    EqBand(EqBandType.HIGH_SHELF, 4_000f, 2f, 0.7f),
                ),
            ),
            user = UserEqLayer(
                mode = UserEqMode.MANUAL,
                grid15BandsDb = listOf(4f, 2f, 0f, 1f, 0f, -1f, 2f, 0f, 1f, 0f, 2f, 0f, -1f, 0f, 1f),
                enabled = true,
            ),
            song = SongAdaptationLayer(enabled = true, offsetsDb = List(10) { 1f }),
            learned = LearnedTasteLayer(enabled = true, offsetsDb = List(10) { i -> if (i % 2 == 0) 1f else 0f }),
        )
        val effective = EqComposer.compose(state)
        assertTrue(effective.bandCount <= ParametricEq.MAX_BANDS)

        val processor = EqualizerProcessor()
        processor.configure(48_000, 2)
        processor.setTuning(true, effective.curve, 0f)

        val block = AudioBlock(channelCount = 2, capacityFrames = 512)
        for (i in 0 until 512 * 2) block.samples[i] = sin(i * 0.02).toFloat()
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
        assertTrue("composed EQ audio path allocated $allocated bytes", allocated <= 0L)
    }
}
