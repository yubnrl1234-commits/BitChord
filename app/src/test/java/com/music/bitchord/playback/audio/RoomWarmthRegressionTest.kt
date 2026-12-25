package com.music.bitchord.playback.audio

import com.music.bitchord.playback.audio.AudioAuditFixtures.ChainSpec
import com.music.bitchord.playback.audio.convolver.ImpulseConvolverRenderer
import com.music.bitchord.playback.dsp.WarmthModel
import java.io.File
import java.util.Locale
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * STEP 1 offline reproduction + STEP 2 gain-staging checks.
 *
 * Renders a music-like stereo signal (pink noise + drum bursts + sines)
 * through the real DspChain with Warmth (Tube/Tape at default, medium and max
 * drive), the native convolver loaded with synthetic reverb IRs (0.3 s, 1 s,
 * 2 s) and both together, at 44.1 and 48 kHz, across block sizes 256, 1024,
 * 4096 and odd 1500. Measures peak, pre-limiter overs, limiter gain-reduction
 * activity and rate of change, THD+N, alias products, DC, NaN/Inf/denormals,
 * loudness change and the reverb tail, prints a table and writes it to
 * build/reports/room-warmth-audit.txt.
 */
class RoomWarmthRegressionTest {

    companion object {
        private const val ACTIVE_SECONDS = 1.02
        private const val SILENCE_SECONDS = 0.4
        private val RATES = intArrayOf(44_100, 48_000)
        private val BLOCKS = intArrayOf(256, 1024, 4096, 1500)
        private val IR_SECONDS = doubleArrayOf(0.3, 1.0, 2.0)
        private val MAX_LIMITER_GR_STEP = 0.05f
        private const val MAX_ROOM_LOUDNESS_DB = 1.0
        private const val MAX_ALIAS_DB = -55.0

        @JvmStatic
        @BeforeClass
        fun requireNativeConvolver() {
            assumeTrue(
                "Host native convolver not built; the Room+Warmth audit needs the real native stage",
                ImpulseConvolverRenderer.available,
            )
        }
    }

    private data class WarmthSpec(val model: WarmthModel, val drivePercent: Float) {
        val label: String get() = "${model.label} ${drivePercent.toInt()}%"
    }

    private data class Probes(val thdDb: Double, val aliasDb: Double, val aliasFreq: Double)

    private data class Row(
        val case: String,
        val rate: Int,
        val block: Int,
        val peak: Float,
        val over: Long,
        val grDb: Double,
        val grActivePct: Double,
        val grStep: Float,
        val thdDb: Double?,
        val aliasDb: Double?,
        val dc: Double,
        val nonFinite: Int,
        val denormals: Int,
        val tailDb: Double,
        val rmsDb: Double,
        val warmth: WarmthSpec?,
        val irSeconds: Double?,
        val hot: Boolean = false,
    )

    private val probeCache = HashMap<String, Probes>()

    private fun warmthSpecs(): List<WarmthSpec> = listOf(
        WarmthSpec(WarmthModel.TUBE, 25f),
        WarmthSpec(WarmthModel.TUBE, 65f),
        WarmthSpec(WarmthModel.TUBE, 100f),
        WarmthSpec(WarmthModel.TAPE, 25f),
        WarmthSpec(WarmthModel.TAPE, 65f),
        WarmthSpec(WarmthModel.TAPE, 100f),
    )

    private fun probes(rate: Int, warmth: WarmthSpec): Probes? {
        val key = "$rate-${warmth.label}"
        probeCache[key]?.let { return it }
        val spec = ChainSpec(model = warmth.model, drivePercent = warmth.drivePercent)
        val probeFrames = 32_768
        val totalSeconds = 1.2
        val probesToRun = intArrayOf(1_000, 9_000)
        val results = DoubleArray(2)
        val aliasFreq = DoubleArray(1)

        // 1 kHz probe: total harmonic distortion plus noise relative to the fundamental.
        run {
            val input = AudioAuditFixtures.sineSignal(rate, 1_000.0, 0.25, totalSeconds)
            val out = AudioAuditFixtures.renderChain(rate, 256, input, spec).output
            val start = out.size / 2 - probeFrames
            val fundamental = AudioAuditFixtures.toneAmplitude(out, rate, 1_000.0, start, probeFrames)
            var harmonics = 0.0
            for (n in 2..9) {
                val h = AudioAuditFixtures.toneAmplitude(out, rate, 1_000.0 * n, start, probeFrames)
                harmonics += h * h
            }
            results[0] = AudioAuditFixtures.dbRatio(kotlin.math.sqrt(harmonics), fundamental)
        }

        // 9 kHz probe: worst alias product folded back by the output sample rate.
        run {
            val freq = 9_000.0
            val input = AudioAuditFixtures.sineSignal(rate, freq, 0.25, totalSeconds)
            val out = AudioAuditFixtures.renderChain(rate, 256, input, spec).output
            val start = out.size / 2 - probeFrames
            val fundamental = AudioAuditFixtures.toneAmplitude(out, rate, freq, start, probeFrames)
            var worst = 0.0
            var worstFreq = 0.0
            for (n in 2..7) {
                val product = n * freq
                if (product <= rate / 2.0) continue
                var alias = product % rate
                if (alias > rate / 2.0) alias = rate - alias
                if (alias < 100.0 || abs(alias - freq) < 300.0) continue
                val amp = AudioAuditFixtures.toneAmplitude(out, rate, alias, start, probeFrames)
                if (amp > worst) {
                    worst = amp
                    worstFreq = alias
                }
            }
            results[1] = AudioAuditFixtures.dbRatio(worst, fundamental)
            aliasFreq[0] = worstFreq
        }
        val p = Probes(results[0], results[1], aliasFreq[0])
        probeCache[key] = p
        return p
    }

    private fun measure(
        case: String,
        rate: Int,
        block: Int,
        warmth: WarmthSpec?,
        irSeconds: Double?,
        input: FloatArray,
        gain: Float = 1f,
    ): Row {
        val ir = irSeconds?.let { AudioAuditFixtures.irFile(rate, it) }
        val spec = ChainSpec(
            model = warmth?.model,
            drivePercent = warmth?.drivePercent ?: 25f,
            irFile = ir,
            allowLongIr = true,
            gain = gain,
        )
        val run = AudioAuditFixtures.renderChain(
            sampleRate = rate,
            blockFrames = block,
            input = input,
            spec = spec,
            captureGainReduction = true,
            adaptive = false,
        )
        val gr = run.gainReduction
        val grCount = run.grCount
        val grDb = if (gr != null && grCount > 0) {
            AudioAuditFixtures.minGainReductionDb(gr, grCount)
        } else {
            0.0
        }
        val grActive = if (gr != null) AudioAuditFixtures.gainReductionActivePercent(gr, grCount) else 0.0
        val grStep = if (gr != null) AudioAuditFixtures.maxGainReductionStep(gr, grCount) else 0f
        val dc = abs(
            (0 until input.size / 2).sumOf { f ->
                (run.output[f * 2] + run.output[f * 2 + 1]).toDouble()
            } / (input.size).coerceAtLeast(1),
        )
        val activeEnd = minOf(ACTIVE_SECONDS, input.size / 2 / rate.toDouble())
        val rms = AudioAuditFixtures.rmsDb(run.output, rate, 0.15, activeEnd)
        val tailStart = (ACTIVE_SECONDS + SILENCE_SECONDS - 0.15)
        val tail = AudioAuditFixtures.rmsDb(run.output, rate, tailStart, ACTIVE_SECONDS + SILENCE_SECONDS)
        val probe = warmth?.let { probes(rate, it) }
        return Row(
            case = case,
            rate = rate,
            block = block,
            peak = run.peak,
            over = run.overBeforeLimiter,
            grDb = grDb,
            grActivePct = grActive,
            grStep = grStep,
            thdDb = probe?.thdDb,
            aliasDb = probe?.aliasDb,
            dc = dc,
            nonFinite = AudioAuditFixtures.countNonFinite(run.output),
            denormals = AudioAuditFixtures.countDenormals(run.output),
            tailDb = tail,
            rmsDb = rms,
            warmth = warmth,
            irSeconds = irSeconds,
            hot = gain != 1f,
        )
    }

    @Test
    fun `room and warmth audit renders the matrix, prints the table and stays within thresholds`() {
        val rows = ArrayList<Row>()
        val signalCache = HashMap<Int, FloatArray>()
        fun signal(rate: Int): FloatArray =
            signalCache.getOrPut(rate) { AudioAuditFixtures.musicSignal(rate, ACTIVE_SECONDS, SILENCE_SECONDS) }

        // Room alone across IR lengths and block sizes (block-size sweep).
        for (rate in RATES) {
            for (ir in IR_SECONDS) {
                for (block in BLOCKS) {
                    rows.add(measure("room ${ir}s b$block", rate, block, null, ir, signal(rate)))
                }
            }
        }
        // Warmth alone across models and drive levels.
        for (rate in RATES) {
            for (w in warmthSpecs()) {
                rows.add(measure("${w.label} only", rate, 256, w, null, signal(rate)))
            }
        }
        // Both together: every model/drive/IR combination, plus a block sweep.
        for (rate in RATES) {
            for (w in warmthSpecs()) {
                for (ir in IR_SECONDS) {
                    rows.add(measure("${w.label} + room ${ir}s", rate, 256, w, ir, signal(rate)))
                }
            }
            for (block in BLOCKS) {
                val w = WarmthSpec(WarmthModel.TAPE, 65f)
                rows.add(measure("Tape 65% + room 1.0s b$block", rate, block, w, 1.0, signal(rate)))
            }
            // Hotter, mastered-level signal (loudness gain > 1) to exercise the limiter.
            rows.add(
                measure(
                    "hot Tube 65% + room 1.0s", rate, 256,
                    WarmthSpec(WarmthModel.TUBE, 65f), 1.0, signal(rate), gain = 6f,
                ),
            )
            rows.add(
                measure(
                    "hot Tape 100% + room 1.0s", rate, 256,
                    WarmthSpec(WarmthModel.TAPE, 100f), 1.0, signal(rate), gain = 6f,
                ),
            )
        }

        val table = StringBuilder()
        table.appendLine("BitChord Room+Warmth audit (fixed chain, real native convolver, JVM host)")
        table.appendLine("signal: pink noise + drum bursts + sines, 1.02 s active + 0.40 s silence; convolver mix 100%")
        table.appendLine("columns: case | sr | block | peak | over0dB | GR dB | GR%% | GR step | THD+N dB | alias dB | DC | nan | denorm | tail dB | rms dBFS | flags")
        for (r in rows) {
            val flags = ArrayList<String>()
            if (r.over > 0) flags.add("over0=${r.over}")
            if (r.grActivePct > 0.0) flags.add("limiter")
            if (r.grStep > MAX_LIMITER_GR_STEP) flags.add("GR-STEP")
            if (r.peak > 0.985f + 1e-3f) flags.add("PEAK")
            if (r.aliasDb != null && r.aliasDb > MAX_ALIAS_DB) flags.add("ALIAS")
            if (r.denormals > 0) flags.add("DENORM")
            if (r.nonFinite > 0) flags.add("NAN")
            table.append(
                String.format(
                    Locale.ROOT,
                    "%-30s | %5d | %4d | %7.4f | %7d | %6.2f | %5.1f%% | %6.4f | %9s | %8s | %8.5f | %3d | %4d | %7.1f | %7.2f | %s",
                    r.case, r.rate, r.block, r.peak, r.over, r.grDb, r.grActivePct, r.grStep,
                    r.thdDb?.let { String.format(Locale.ROOT, "%7.2f", it) } ?: "  clean",
                    r.aliasDb?.let { String.format(Locale.ROOT, "%8.2f", it) } ?: "   clean",
                    r.dc, r.nonFinite, r.denormals, r.tailDb, r.rmsDb, flags.joinToString(","),
                ),
            )
            table.appendLine()
        }

        // Loudness deltas: Room vs dry (room-only) and Room+Warmth vs Warmth-only.
        val warmthOnly = rows.filter { it.irSeconds == null && it.warmth != null }
            .associateBy { Triple(it.rate, it.warmth, it.block) }
        val roomOnly = rows.filter { it.irSeconds != null && it.warmth == null }
        val both = rows.filter { it.irSeconds != null && it.warmth != null }
        var maxRoomDelta = 0.0
        for (r in roomOnly) {
            val input = signal(r.rate)
            val dryRms = AudioAuditFixtures.rmsDb(input, r.rate, 0.15, ACTIVE_SECONDS)
            val delta = r.rmsDb - dryRms
            if (delta > maxRoomDelta) maxRoomDelta = delta
        }
        var maxRoomWithWarmthDelta = 0.0
        var worstRoomWithWarmth = ""
        for (r in both) {
            if (r.hot) continue
            val base = warmthOnly[Triple(r.rate, r.warmth, r.block)] ?: continue
            val delta = r.rmsDb - base.rmsDb
            if (delta > maxRoomWithWarmthDelta) {
                maxRoomWithWarmthDelta = delta
                worstRoomWithWarmth = "${r.case} @${r.rate}/b${r.block} (${"%.2f".format(Locale.ROOT, delta)} dB)"
            }
        }
        table.appendLine()
        table.appendLine("max loudness rise, Room alone vs dry: ${"%.2f".format(Locale.ROOT, maxRoomDelta)} dB")
        table.appendLine("max loudness rise, Room+Warmth vs Warmth alone: ${"%.2f".format(Locale.ROOT, maxRoomWithWarmthDelta)} dB ($worstRoomWithWarmth)")
        val hotRows = rows.filter { it.hot }
        val maxGrStep = hotRows.maxOfOrNull { it.grStep } ?: 0f
        val maxGrStepCase = hotRows.maxByOrNull { it.grStep }
        val maxHotPeak = hotRows.maxOfOrNull { it.peak } ?: 0f
        table.appendLine("hot rows with limiter active: ${hotRows.count { it.grActivePct > 0.0 }}/${hotRows.size}")
        table.appendLine("max limiter gain-reduction step per sample (hot Room+Warmth): ${"%.4f".format(Locale.ROOT, maxGrStep)} (${maxGrStepCase?.case})")
        table.appendLine("max hot output peak: ${"%.4f".format(Locale.ROOT, maxHotPeak)}")
        val maxPeak = rows.maxOf { it.peak }
        table.appendLine("max output peak (all rows): ${"%.4f".format(Locale.ROOT, maxPeak)}")

        val text = table.toString()
        val report = File("build/reports/room-warmth-audit.txt")
        report.parentFile?.mkdirs()
        report.writeText(text)
        println(text)

        // Thresholds: no unstable buffer, no denormals, limiter catches overs
        // smoothly, aliasing controlled, Room loudness rise <= 1 dB.
        for (r in rows) {
            assertEquals("non-finite samples in ${r.case}", 0, r.nonFinite)
            assertEquals("denormals in ${r.case}", 0, r.denormals)
            assertTrue("peak ${r.peak} in ${r.case}", r.peak <= 0.985f + 1e-3f)
            assertTrue("DC ${r.dc} in ${r.case}", r.dc < 0.02)
            if (r.warmth != null) {
                assertTrue("alias ${r.aliasDb} dB in ${r.case}", r.aliasDb != null && r.aliasDb <= MAX_ALIAS_DB)
            }
        }
        val bothRows = rows.filter { it.warmth != null && it.irSeconds != null }
        assertTrue("Hot Room+Warmth must exercise the limiter", hotRows.any { it.grActivePct > 0.0 && it.grDb < -0.1 })
        assertTrue("Hot Room+Warmth must not clip", hotRows.all { it.peak <= 0.985f + 1e-3f })
        for (r in bothRows) {
            assertTrue(
                "limiter gain reduction stepped by ${r.grStep} in ${r.case} (max $MAX_LIMITER_GR_STEP)",
                r.grStep <= MAX_LIMITER_GR_STEP,
            )
        }
        assertTrue(
            "Room alone raised loudness by ${"%.2f".format(Locale.ROOT, maxRoomDelta)} dB",
            maxRoomDelta <= MAX_ROOM_LOUDNESS_DB,
        )
        assertTrue(
            "Room+Warmth raised loudness by ${"%.2f".format(Locale.ROOT, maxRoomWithWarmthDelta)} dB ($worstRoomWithWarmth)",
            maxRoomWithWarmthDelta <= MAX_ROOM_LOUDNESS_DB,
        )
    }
}
