package com.music.bitchord

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.music.bitchord.playback.EqComposer
import com.music.bitchord.playback.EqGrid15
import com.music.bitchord.playback.EqState
import com.music.bitchord.playback.EqualizerPreset
import com.music.bitchord.playback.EqualizerProcessor
import com.music.bitchord.playback.ParametricEq
import com.music.bitchord.playback.PeakLimiter
import com.music.bitchord.playback.TonePad
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the equaliser actually does to a signal.
 *
 * The risk this covers is not that the code throws — it is that a filter is
 * quietly the wrong shape. A state-variable section with a mistyped output mix
 * still runs, still sounds like *something*, and is indistinguishable by ear
 * from one that is correct until you go looking for the decibels you asked for.
 * So every test here measures: a sine goes in, its amplitude is read out of the
 * result by correlation at the frequency it was generated at, and the gain is
 * compared against what the curve promised.
 */
class EqualizerProcessorTest {

    @Test
    fun `a band lifts its own centre by the decibels it was given`() {
        // All fifteen grid bands are peaking bells, and a bell's gain at its
        // centre is the gain it was set to.
        for (band in 0 until EqGrid15.BANDS) {
            val gain = measureBand(band, BOOST_DB)
            assertEquals("band $band at +$BOOST_DB dB", BOOST_DB.toDouble(), gain, TOLERANCE_DB)
        }
    }

    @Test
    fun `a band cuts its own centre by the decibels it was given`() {
        for (band in 0 until EqGrid15.BANDS) {
            val gain = measureBand(band, -BOOST_DB)
            assertEquals("band $band at -$BOOST_DB dB", -BOOST_DB.toDouble(), gain, TOLERANCE_DB)
        }
    }

    /** The two end bands are peaking bells at 25 Hz and 16 kHz like the rest of the grid. */
    @Test
    fun `the grid ends are peaks at their centres`() {
        assertEquals("25 Hz peak", BOOST_DB.toDouble(), measureBand(0, BOOST_DB, 25.0), TOLERANCE_DB)
        assertEquals("16 kHz peak", BOOST_DB.toDouble(), measureBand(14, BOOST_DB, 16_000.0), TOLERANCE_DB)
    }

    /** The pad's horizontal axis: left warm, right bright, by equal amounts. */
    @Test
    fun `the tone pad tilts the spectrum without moving its middle`() {
        val bright = TonePad.curve(x = TonePad.STEPS, y = 0, focused = false)
        val corner = TonePad.STEPS * TonePad.DB_PER_STEP

        val processor = EqualizerProcessor()
        processor.setTuning(enabled = true, curve = bright, balance = 0f)
        val lowEnd = measure(processor, 60.0) - bright.preampDb
        val expectedTreble = ParametricEq.responseDb(bright.bands(), 6_000f).toDouble()
        val highEnd = measure(processor, 6_000.0) - bright.preampDb

        assertEquals("bass cut at x=+5", -corner.toDouble(), lowEnd, TILT_TOLERANCE_DB)
        assertTrue("the tilt curve should lift 6 kHz by at least 3.5 dB, was $expectedTreble", expectedTreble > 3.5)
        assertEquals("treble lifted at x=+5", expectedTreble, highEnd, TILT_TOLERANCE_DB)
    }

    /** And its vertical one, which only ever touches the middle. */
    @Test
    fun `the tone pad's contour moves the mids and leaves the ends alone`() {
        val forward = TonePad.curve(x = 0, y = TonePad.STEPS, focused = true)
        val processor = EqualizerProcessor()
        processor.setTuning(enabled = true, curve = forward, balance = 0f)

        val mids = measure(processor, 1_000.0) - forward.preampDb
        val bass = measure(processor, 60.0) - forward.preampDb

        val expected = (TonePad.STEPS * TonePad.DB_PER_STEP).toDouble()
        assertEquals("1 kHz lifted", expected, mids, TOLERANCE_DB)
        assertTrue("60 Hz should be left alone, was $bass dB", abs(bass) < 0.5)
    }

    /** Focused is narrower than Broad, and that is the whole of the difference. */
    @Test
    fun `focused is narrower than broad at the same setting`() {
        val steps = TonePad.STEPS
        val broadCurve = TonePad.curve(0, steps, focused = false)
        val focusedCurve = TonePad.curve(0, steps, focused = true)
        val broad = EqualizerProcessor().also {
            it.setTuning(true, broadCurve, 0f)
        }
        val focused = EqualizerProcessor().also {
            it.setTuning(true, focusedCurve, 0f)
        }

        // An octave below the 1 kHz centre, where the two skirts are furthest
        // apart: the wide bell is still lifting and the narrow one has let go.
        val broadSkirt = measure(broad, 500.0) - broadCurve.preampDb
        val focusedSkirt = measure(focused, 500.0) - focusedCurve.preampDb
        assertTrue(
            "broad ($broadSkirt dB) should reach further than focused ($focusedSkirt dB)",
            broadSkirt > focusedSkirt + 1.5,
        )
    }

    @Test
    fun `balance silences the side it is pushed away from`() {
        val processor = EqualizerProcessor()
        processor.setTuning(enabled = true, curve = EqGrid15.curve(EqualizerPreset.FLAT.bands), balance = -1f)
        val output = run(processor, stereoTone(1_000.0))

        val right = (1 until output.size step 2).maxOf { abs(output[it].toInt()) }
        val left = (0 until output.size step 2).maxOf { abs(output[it].toInt()) }
        assertEquals("hard left should mute the right channel", 0, right)
        assertTrue("hard left should leave the left channel alone, peaked at $left", left > 7_000)
    }

    /**
     * The make-up only takes back half of a boost, so every band up as far as
     * it goes on a loud tone runs well past the top of a 16-bit sample. The
     * limiter has to hold it under its ceiling rather than leave the clamp to
     * square it off.
     */
    @Test
    fun `boosting every band at once does not clip`() {
        val processor = EqualizerProcessor()
        val bands = List(EqGrid15.BANDS) { EqGrid15.RANGE_DB }
        processor.setTuning(enabled = true, curve = EqGrid15.curve(bands), balance = 0f)

        val input = stereoTone(400.0, amplitude = 24_000.0)
        val output = run(processor, input)
        val peak = output.maxOf { abs(it.toInt()) }
        val ceiling = PeakLimiter.CEILING * 32_768
        assertTrue("output peaked at $peak, past the limiter's $ceiling", peak <= ceiling + 1)
    }

    /** The make-up is the full auto pre-amp: minus the summed response's largest positive gain. */
    @Test
    fun `the make-up takes back the summed response peak`() {
        val bands = MutableList(EqGrid15.BANDS) { 0f }
        bands[8] = EqGrid15.RANGE_DB
        val curve = EqGrid15.curve(bands)
        assertEquals(-EqGrid15.RANGE_DB, curve.preampDb, 0.2f)
        assertEquals(ParametricEq.autoPreampDb(curve.bands()), curve.preampDb, 1e-4f)
    }

    @Test
    fun `a switched-off equaliser hands the signal back untouched`() {
        val processor = EqualizerProcessor()
        processor.setTuning(enabled = false, curve = EqGrid15.curve(EqualizerPreset.ROCK.bands), balance = 0.5f)
        val input = stereoTone(1_000.0)
        assertArrayEqualsShort(input, run(processor, input))
    }

    /**
     * Switching off mid-track glides down rather than cutting, so the buffers
     * either side of the change are neither identical nor silent — but once the
     * glide lands, the passthrough has to be exact again. A processor that
     * settled a hair off flat would sit there quantising every sample it touched
     * for the rest of the session.
     */
    @Test
    fun `once the switch-off has glided down the passthrough is exact again`() {
        val processor = EqualizerProcessor()
        processor.setTuning(enabled = true, curve = EqGrid15.curve(EqualizerPreset.BASS_BOOST.bands), balance = 0f)
        val format = AudioProcessor.AudioFormat(SAMPLE_RATE, 2, C.ENCODING_PCM_16BIT)
        processor.configure(format)
        processor.flush()

        val chunk = stereoTone(1_000.0, frames = 4_096)
        drain(processor, chunk)
        processor.setTuning(enabled = false, curve = EqGrid15.curve(EqualizerPreset.FLAT.bands), balance = 0f)
        // A second of audio is far longer than the glide needs.
        repeat(12) { drain(processor, chunk) }
        assertArrayEqualsShort(chunk, drain(processor, chunk))
    }

    @Test
    fun `every preset covers every band`() {
        for (preset in EqualizerPreset.entries) {
            if (preset == EqualizerPreset.CUSTOM) continue
            assertEquals(
                "${preset.name} should have one value per band",
                EqGrid15.BANDS,
                preset.bandsDb.size,
            )
        }
    }

    @Test
    fun `a preset's own bands name it, and anything else is custom`() {
        assertEquals(EqualizerPreset.ROCK, EqualizerPreset.matching(EqualizerPreset.ROCK.bands))
        assertEquals(EqualizerPreset.CUSTOM, EqualizerPreset.matching(List(EqGrid15.BANDS) { 7f }))
    }

    /** Attenuation only — a curve is never allowed to make itself louder. */
    @Test
    fun `the make-up attenuation never becomes a boost`() {
        for (preset in EqualizerPreset.entries) {
            if (preset == EqualizerPreset.CUSTOM) continue
            val preamp = EqGrid15.curve(preset.bands).preampDb
            assertTrue("${preset.name} asked for $preamp dB of make-up", preamp <= 0.001f)
        }
    }

    @Test
    fun `legacy default settings stay the idle flat chain`() {
        val effective = EqComposer.compose(EqState())
        assertTrue(!effective.enabled)
        val processor = EqualizerProcessor()
        processor.setTuning(effective.enabled, effective.curve, 0f)
        val input = stereoTone(1_000.0)
        assertArrayEqualsShort(input, run(processor, input))
    }

    @Test
    fun `legacy manual fixture migrates and matches the old response at old centres`() {
        val legacy = listOf(6f, 4f, 0f, -2f, 1f, 2f, 3f)
        val migrated = EqGrid15.migrateLegacyBands(legacy)
        val newCurve = EqGrid15.curve(migrated)
        val oldBands = EqGrid15.legacyManualBands(legacy)
        val processor = EqualizerProcessor()
        processor.setTuning(enabled = true, curve = newCurve, balance = 0f)
        val newBands = EqGrid15.bands(migrated)
        for (hz in EqGrid15.LEGACY_CENTRES_HZ) {
            val before = ParametricEq.responseDb(oldBands, hz)
            val after = ParametricEq.responseDb(newBands, hz)
            assertEquals("migrated curve at $hz Hz", before.toDouble(), after.toDouble(), 0.5)
            // Verify the processor realises that curve below the bilinear warping region.
            if (hz <= 6_000f) {
                val measured = measure(processor, hz.toDouble()) - newCurve.preampDb
                assertEquals("migrated processor at $hz Hz", after.toDouble(), measured, 0.5)
            }
        }
    }

    // ---- Harness -----------------------------------------------------------

    /** Sets one band and reports what the cascade did at [atHz], net of make-up. */
    private fun measureBand(
        band: Int,
        gainDb: Float,
        atHz: Double = EqGrid15.CENTERS_HZ[band].toDouble(),
    ): Double {
        val bands = MutableList(EqGrid15.BANDS) { 0f }
        bands[band] = gainDb
        val curve = EqGrid15.curve(bands)
        val processor = EqualizerProcessor()
        processor.setTuning(enabled = true, curve = curve, balance = 0f)
        return measure(processor, atHz) - curve.preampDb
    }

    /** Gain in decibels at [hz], measured rather than predicted. */
    private fun measure(processor: EqualizerProcessor, hz: Double): Double {
        val input = stereoTone(hz)
        val output = run(processor, input)
        return 20 * log10(amplitudeAt(output, hz) / amplitudeAt(input, hz))
    }

    /**
     * Correlation against the generating frequency, over a window holding a
     * whole number of its cycles. Rejects the quantisation noise and any
     * harmonics an RMS would have counted as signal.
     */
    private fun amplitudeAt(samples: ShortArray, hz: Double): Double {
        var real = 0.0
        var imaginary = 0.0
        var count = 0
        for (frame in SETTLE_FRAMES until samples.size / 2) {
            val angle = 2 * PI * hz * frame / SAMPLE_RATE
            val value = samples[frame * 2].toDouble()
            real += value * cos(angle)
            imaginary += value * sin(angle)
            count++
        }
        return 2 * sqrt(real * real + imaginary * imaginary) / count
    }

    private fun stereoTone(
        hz: Double,
        amplitude: Double = AMPLITUDE,
        frames: Int = TONE_FRAMES,
    ): ShortArray {
        val samples = ShortArray(frames * 2)
        for (frame in 0 until frames) {
            val value = (amplitude * sin(2 * PI * hz * frame / SAMPLE_RATE)).toInt().toShort()
            samples[frame * 2] = value
            samples[frame * 2 + 1] = value
        }
        return samples
    }

    /** Configures, flushes and pushes [input] through in realistic chunks. */
    private fun run(processor: EqualizerProcessor, input: ShortArray): ShortArray {
        val format = AudioProcessor.AudioFormat(SAMPLE_RATE, 2, C.ENCODING_PCM_16BIT)
        processor.configure(format)
        processor.flush()
        val output = ShortArray(input.size)
        var written = 0
        var offset = 0
        while (offset < input.size) {
            val length = minOf(CHUNK_SAMPLES, input.size - offset)
            val chunk = drain(processor, input.copyOfRange(offset, offset + length))
            chunk.copyInto(output, written)
            written += chunk.size
            offset += length
        }
        return output
    }

    private fun drain(processor: EqualizerProcessor, input: ShortArray): ShortArray {
        processor.queueInput(input.toBuffer())
        val out = processor.output
        val result = ShortArray(out.remaining() / 2)
        out.order(ByteOrder.nativeOrder()).asShortBuffer().get(result)
        return result
    }

    private fun ShortArray.toBuffer(): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(size * 2).order(ByteOrder.nativeOrder())
        forEach { buffer.putShort(it) }
        buffer.flip()
        return buffer
    }

    private fun assertArrayEqualsShort(expected: ShortArray, actual: ShortArray) {
        assertEquals("sample count", expected.size, actual.size)
        for (index in expected.indices) {
            if (expected[index] != actual[index]) {
                throw AssertionError(
                    "sample $index: expected ${expected[index]} but was ${actual[index]}",
                )
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 48_000

        /** Two seconds, so every frequency under test holds whole cycles in the window. */
        const val TONE_FRAMES = SAMPLE_RATE * 2

        /** Half a second of run-up, discarded: the filters need a moment to ring up. */
        const val SETTLE_FRAMES = SAMPLE_RATE / 2

        const val CHUNK_SAMPLES = 4_096 * 2

        /** Well below full scale, so a boost under test has somewhere to go. */
        const val AMPLITUDE = 8_000.0

        const val BOOST_DB = 6f

        const val TOLERANCE_DB = 0.4

        /** The tilt pair's shelves overlap slightly, so their ends read a touch shy. */
        const val TILT_TOLERANCE_DB = 0.8
    }
}
