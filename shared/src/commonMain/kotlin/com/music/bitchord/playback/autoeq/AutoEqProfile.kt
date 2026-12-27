package com.music.bitchord.playback.autoeq

import com.music.bitchord.playback.EqBand
import com.music.bitchord.playback.EqBandType
import com.music.bitchord.playback.ParametricEq
import kotlin.math.pow

/** One supported EQ filter parsed from an Equalizer APO profile. */
data class AutoEqFilter(
    val type: EqBandType,
    val freqHz: Float,
    val gainDb: Float,
    val q: Float,
)

/** A filter dropped because the profile asked for more than fifteen bands. */
data class DroppedAutoEqFilter(
    val filterNumber: Int,
    val type: String,
    val freqHz: Float,
    val gainDb: Float,
    val q: Float,
    val effectScore: Float,
    val reason: String,
)

/** Result of parsing one Equalizer APO text block. */
data class AutoEqParseResult(
    val preampDb: Float?,
    val filters: List<AutoEqFilter>,
    /** Filter lines whose filter type is not PK / LSC / HSC, reported not ignored. */
    val unsupportedFilters: List<String>,
    /** Lines that looked like filters but were missing required fields. */
    val malformedLines: List<String>,
    /** Filters beyond the fifteen-band limit, with what was kept and why. */
    val droppedFilters: List<DroppedAutoEqFilter>,
)

/**
 * A bundled AutoEQ profile: pre-amp plus at most ten parametric bands, with
 * the source path it came from.
 */
data class AutoEqProfile(
    val id: String,
    val name: String,
    val source: String,
    val preampDb: Float,
    val filters: List<AutoEqFilter>,
    val droppedFilters: List<DroppedAutoEqFilter> = emptyList(),
    val unsupportedFilters: List<String> = emptyList(),
) {
    val bands: List<EqBand>
        get() = filters.map { EqBand(it.type, it.freqHz, it.gainDb, it.q) }
}

/** Lightweight index row for matching, without holding the filter text. */
data class AutoEqIndexEntry(
    val id: String,
    val name: String,
    val source: String,
)

/**
 * Parser for AutoEQ's Equalizer APO parametric text.
 *
 * Supported lines:
 * - `Preamp: X dB`
 * - `Filter N: ON PK Fi Hz Gain Gi dB Q Qi`
 * - `Filter N: ON LSC ...` / `HSC ...`
 *
 * Other filter types (LPQ, HSQ, LSQ, HPQ, NO, ...) are collected into
 * [AutoEqParseResult.unsupportedFilters] instead of being silently ignored.
 * Filters beyond [ParametricEq.MAX_EQ_BANDS] are reduced to the 15 with the
 * largest audible effect and listed in [AutoEqParseResult.droppedFilters].
 */
object AutoEqParser {

    private val preampRegex = Regex(
        """^Preamp\s*:\s*([-+]?\d+(?:\.\d+)?)\s*dB\b""",
        RegexOption.IGNORE_CASE,
    )
    private val filterLineRegex = Regex(
        """^Filter\s+(\d+)\s*:\s*(ON|OFF)\s+([A-Za-z0-9_]+)(.*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val fcRegex = Regex("""Fc\s+([-+]?\d+(?:\.\d+)?)\s*Hz""", RegexOption.IGNORE_CASE)
    private val gainRegex = Regex("""Gain\s+([-+]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
    private val qRegex = Regex("""Q\s+([-+]?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

    fun parse(text: String): AutoEqParseResult {
        var preamp: Float? = null
        val filters = ArrayList<AutoEqFilter>()
        val numbered = ArrayList<Pair<Int, AutoEqFilter>>()
        val unsupported = ArrayList<String>()
        val malformed = ArrayList<String>()

        val lines = text.lineSequence()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            val preampMatch = preampRegex.find(line)
            if (preampMatch != null) {
                preamp = preampMatch.groupValues[1].toFloatOrNull() ?: preamp
                continue
            }
            val filterMatch = filterLineRegex.find(line)
            if (filterMatch == null) {
                if (line.startsWith("Filter", ignoreCase = true)) malformed.add(line)
                continue
            }
            val number = filterMatch.groupValues[1].toIntOrNull() ?: 0
            val enabled = filterMatch.groupValues[2].equals("ON", ignoreCase = true)
            val code = filterMatch.groupValues[3].uppercase()
            val rest = filterMatch.groupValues[4]
            if (!enabled) continue
            val type = when (code) {
                "PK" -> EqBandType.PEAK
                "LSC" -> EqBandType.LOW_SHELF
                "HSC" -> EqBandType.HIGH_SHELF
                else -> {
                    unsupported.add("Filter $number: unsupported filter type $code ($line)")
                    continue
                }
            }
            val freq = fcRegex.find(rest)?.groupValues?.get(1)?.toFloatOrNull()
            val gain = gainRegex.find(rest)?.groupValues?.get(1)?.toFloatOrNull()
            val q = qRegex.find(rest)?.groupValues?.get(1)?.toFloatOrNull()
            if (freq == null || gain == null || q == null || freq <= 0f || q <= 0f) {
                malformed.add(line)
                continue
            }
            val filter = AutoEqFilter(type, freq, gain, q)
            numbered.add(number to filter)
            filters.add(filter)
        }

        val (kept, dropped) = if (numbered.size > ParametricEq.MAX_EQ_BANDS) {
            val scored = numbered.map { (number, filter) ->
                Triple(number, filter, effectScore(filter))
            }
            val keep = scored.sortedByDescending { it.third }.take(ParametricEq.MAX_EQ_BANDS)
            val keepNumbers = keep.map { it.first }.toSet()
            val droppedList = scored
                .filter { it.first !in keepNumbers }
                .map { (number, filter, score) ->
                    DroppedAutoEqFilter(
                        filterNumber = number,
                        type = filter.type.apoCode,
                        freqHz = filter.freqHz,
                        gainDb = filter.gainDb,
                        q = filter.q,
                        effectScore = score,
                        reason = "over 15-band limit; kept the filters with larger audible effect",
                    )
                }
            filters.clear()
            filters.addAll(numbered.filter { it.first in keepNumbers }.map { it.second })
            filters to droppedList
        } else {
            filters to emptyList()
        }

        return AutoEqParseResult(
            preampDb = preamp,
            filters = kept,
            unsupportedFilters = unsupported,
            malformedLines = malformed,
            droppedFilters = dropped,
        )
    }

    fun parseProfile(
        id: String,
        name: String,
        source: String,
        text: String,
    ): AutoEqProfile {
        val result = parse(text)
        return AutoEqProfile(
            id = id,
            name = name,
            source = source,
            preampDb = result.preampDb ?: 0f,
            filters = result.filters,
            droppedFilters = result.droppedFilters,
            unsupportedFilters = result.unsupportedFilters,
        )
    }

    /**
     * Audible effect estimate: mean absolute magnitude of this filter's
     * response over 20 Hz-20 kHz on a log grid, in dB. Broad shelves score
     * higher than narrow bells of the same gain, which is what matters when
     * choosing fifteen filters to keep.
     */
    fun effectScore(filter: AutoEqFilter): Float {
        var sum = 0f
        for (point in 0 until SCORE_POINTS) {
            val fraction = point.toDouble() / (SCORE_POINTS - 1).toDouble()
            val hz = (20.0 * (1_000.0).pow(fraction)).toFloat()
            sum += kotlin.math.abs(
                ParametricEq.bandGainDb(filter.type, filter.freqHz, filter.gainDb, filter.q, hz),
            )
        }
        return sum / SCORE_POINTS
    }

    private const val SCORE_POINTS = 128
}
