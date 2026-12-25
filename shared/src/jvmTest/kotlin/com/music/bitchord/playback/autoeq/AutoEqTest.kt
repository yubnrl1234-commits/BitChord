package com.music.bitchord.playback.autoeq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEqTest {

    private val sample = """
        Preamp: -6.1 dB
        Filter 1: ON LSC Fc 105 Hz Gain 6.4 dB Q 0.70
        Filter 2: ON PK Fc 8800 Hz Gain 5.1 dB Q 1.42
        Filter 3: ON PK Fc 118 Hz Gain -3.1 dB Q 0.50
        Filter 4: OFF PK Fc 500 Hz Gain 2.0 dB Q 1.00
    """.trimIndent()

    @Test
    fun `parser reads preamp and PK LSC HSC filters`() {
        val result = AutoEqParser.parse(sample)
        assertEquals(-6.1f, result.preampDb!!, 1e-4f)
        assertEquals(3, result.filters.size)
        assertEquals(com.music.bitchord.playback.EqBandType.LOW_SHELF, result.filters[0].type)
        assertEquals(105f, result.filters[0].freqHz, 0f)
        assertEquals(6.4f, result.filters[0].gainDb, 1e-4f)
        assertEquals(0.70f, result.filters[0].q, 1e-4f)
        assertEquals(com.music.bitchord.playback.EqBandType.PEAK, result.filters[1].type)
        assertTrue(result.unsupportedFilters.isEmpty())
        assertTrue(result.malformedLines.isEmpty())
    }

    @Test
    fun `unsupported filter types are reported, not ignored`() {
        val text = """
            Preamp: -2 dB
            Filter 1: ON HPQ Fc 30 Hz Gain 0 dB Q 0.7
            Filter 2: ON LSC Fc 120 Hz Gain 3 dB Q 0.7
            Filter 3: ON NO Fc 1000 Hz
        """.trimIndent()
        val result = AutoEqParser.parse(text)
        assertEquals(1, result.filters.size)
        assertEquals(2, result.unsupportedFilters.size)
        assertTrue(result.unsupportedFilters[0].contains("HPQ"))
        assertTrue(result.unsupportedFilters[1].contains("NO"))
    }

    @Test
    fun `profile over fifteen filters keeps the fifteen with largest audible effect and reports drops`() {
        val lines = StringBuilder("Preamp: -4 dB\n")
        for (i in 1..17) {
            // Later tiny narrow filters have much smaller audible effect than broad ones.
            val gain = if (i > 15) 0.15f else 4f
            val q = if (i > 15) 8f else 1.0f
            lines.append("Filter $i: ON PK Fc ${100 * i} Hz Gain $gain dB Q $q\n")
        }
        val result = AutoEqParser.parse(lines.toString())
        assertEquals(15, result.filters.size)
        assertEquals(2, result.droppedFilters.size)
        assertTrue(result.droppedFilters.all { it.effectScore > 0f })
        assertTrue(result.droppedFilters.all { it.filterNumber in 16..17 })
        assertTrue(result.droppedFilters.all { it.reason.isNotBlank() })
    }

    @Test
    fun `matcher returns best match, confidence and top alternatives`() {
        val entries = listOf(
            AutoEqIndexEntry("a", "Sony WH-1000XM5", "oratory1990"),
            AutoEqIndexEntry("b", "Sony WH-1000XM4", "oratory1990"),
            AutoEqIndexEntry("c", "Sennheiser HD 650", "oratory1990"),
            AutoEqIndexEntry("d", "Apple AirPods Pro 2", "crinacle"),
            AutoEqIndexEntry("e", "7Hz Salnotes Zero", "crinacle"),
        )
        val exact = AutoEqMatcher.match("Sennheiser HD 650", entries)
        assertEquals("c", exact.best!!.entry.id)
        assertEquals(1f, exact.best!!.confidence, 1e-3f)
        assertTrue(exact.autoApplicable)

        val compact = AutoEqMatcher.match("WH1000XM5", entries)
        assertEquals("a", compact.best!!.entry.id)
        assertTrue(compact.best!!.confidence >= AutoEqMatcher.AUTO_APPLY_THRESHOLD)

        val fuzzy = AutoEqMatcher.match("HD650", entries)
        assertEquals("c", fuzzy.best!!.entry.id)
        assertTrue(fuzzy.alternatives.none { it.entry.id == fuzzy.best!!.entry.id })

        val family = AutoEqMatcher.match("Sony WH1000XM", entries)
        assertTrue(family.best!!.entry.id == "a" || family.best!!.entry.id == "b")
        assertTrue(family.alternatives.isNotEmpty())
        assertTrue(family.alternatives.first().confidence <= family.best!!.confidence)
        assertTrue(family.alternatives.none { it.entry.id == family.best!!.entry.id })

        val unknown = AutoEqMatcher.match("Zyxwv Unknown Model 9000", entries)
        assertFalse(unknown.autoApplicable)
        assertTrue(unknown.best == null || unknown.best!!.confidence < AutoEqMatcher.AUTO_APPLY_THRESHOLD)
    }

    @Test
    fun `parser profile exposes EqBands with the profile preamp`() {
        val profile = AutoEqParser.parseProfile("id", "Name", "src", sample)
        assertNotNull(profile)
        assertEquals(3, profile.bands.size)
        assertEquals(15, com.music.bitchord.playback.ParametricEq.MAX_EQ_BANDS)
        assertEquals(15, com.music.bitchord.playback.ParametricEq.MAX_BANDS)
    }
}
