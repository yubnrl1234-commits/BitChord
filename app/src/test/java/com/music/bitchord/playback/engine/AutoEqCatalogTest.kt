package com.music.bitchord.playback.engine

import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEqCatalogTest {

    @Test
    fun `bundled asset is under 6 MB compressed and parses into a searchable catalog`() {
        val asset = File("src/main/assets/autoeq/autoeq_profiles.txt.gz")
        assertTrue("bundled AutoEQ asset exists", asset.isFile)
        assertTrue("asset must stay under 6 MB compressed", asset.length() < 6L * 1024 * 1024)

        val catalog = GZIPInputStream(FileInputStream(asset)).use { gz ->
            InputStreamReader(gz, Charsets.UTF_8).use { reader ->
                AutoEqCatalog.parseBundle(reader)
            }
        }
        assertTrue("catalog should hold many profiles, got ${catalog.entries.size}", catalog.entries.size > 1_000)
        val match = catalog.match("Sennheiser HD 650")
        assertTrue(match.autoApplicable)
        assertTrue(match.best!!.entry.name.lowercase().contains("hd 650"))
        val profile = catalog.profile(match.best!!.entry.id)
        assertTrue("matched profile parses", profile != null && profile.filters.isNotEmpty())
        assertTrue("matched profile keeps at most 15 bands", profile!!.filters.size <= 15)
    }

    @Test
    fun `parseBundle splits profiles on header lines`() {
        val bundle = """
            #!PROFILE	p1	Sennheiser HD 650	oratory1990/over-ear
            Preamp: -6.0 dB
            Filter 1: ON PK Fc 1000 Hz Gain 3.0 dB Q 1.0
            #!PROFILE	p2	FiiO FT1	oratory1990/over-ear
            Preamp: -2.0 dB
            Filter 1: ON LSC Fc 100 Hz Gain 4.0 dB Q 0.7
            Filter 2: ON HSC Fc 9000 Hz Gain -2.0 dB Q 0.7
        """.trimIndent()
        val catalog = AutoEqCatalog.parseBundle(bundle.reader())
        assertEquals(2, catalog.entries.size)
        assertEquals(1, catalog.profile("p1")!!.filters.size)
        assertEquals(2, catalog.profile("p2")!!.filters.size)
        assertEquals(-2.0f, catalog.profile("p2")!!.preampDb, 1e-4f)
        assertEquals("p1", catalog.match("HD 650").best!!.entry.id)
        assertEquals(2, catalog.summaries().size)
    }
}
