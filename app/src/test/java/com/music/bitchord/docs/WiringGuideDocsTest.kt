package com.music.bitchord.docs

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keeps docs/dsp-ui-wiring-guide.md and docs/audio-engine-ui-wiring-guide.md
 * true to the code. Every documented settings row (flow name, preference key,
 * setter, range, default) is checked against AppSettings.kt and
 * DspSettings.kt, and every public engine-state field and UI intent is checked
 * against the guide.
 */
class WiringGuideDocsTest {

    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "docs/dsp-ui-wiring-guide.md").isFile }

    private fun read(relative: String): String = File(root, relative).readText()

    private val dspGuide = read("docs/dsp-ui-wiring-guide.md")
    private val engineGuide = read("docs/audio-engine-ui-wiring-guide.md")
    private val appSettings = read("app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt")
    private val dspSettings = read("shared/src/commonMain/kotlin/com/music/bitchord/playback/dsp/DspSettings.kt")
    private val dspStatus = read("shared/src/commonMain/kotlin/com/music/bitchord/playback/dsp/DspStatus.kt")
    private val engineState = read("shared/src/commonMain/kotlin/com/music/bitchord/playback/engine/AudioEngineState.kt")
    private val engineRuntime = read("app/src/main/java/com/music/bitchord/playback/engine/EngineRuntime.kt")
    private val engineBus = read("app/src/main/java/com/music/bitchord/playback/engine/AudioEngineBus.kt")
    private val autoEqControl = read("shared/src/commonMain/kotlin/com/music/bitchord/playback/engine/AutoEqControl.kt")

    private val constants: Map<String, String> = buildMap {
        val pattern = Regex("""const val (\w+)\s*=\s*([-+0-9.fF]+)""")
        for (source in listOf(dspSettings, appSettings, autoEqControl)) {
            for (match in pattern.findAll(source)) {
                put(match.groupValues[1], match.groupValues[2])
            }
        }
    }

    private fun resolve(token: String): String {
        val clean = token.trim().removeSurrounding("`").trim()
        val bare = clean.substringAfterLast('.').trim()
        return constants[bare] ?: clean
    }

    private fun numeric(token: String): Float =
        resolve(token).trimEnd('f', 'F').toFloat()

    private data class Row(
        val flow: String,
        val key: String,
        val kind: String,
        val range: String,
        val default: String,
        val setter: String,
    )

    private val rows: List<Row> = dspGuide.lineSequence().mapNotNull { line ->
        val match = Regex(
            """^\|\s*`(\w+)`\s*\|\s*`(dsp_[\w]+)`\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*[^|]*?\|\s*`(set\w+)\(.*"""
        ).find(line.trim()) ?: return@mapNotNull null
        val groups = match.groupValues
        val typeCell = groups[3]
        val kind = when {
            typeCell.contains("Boolean") -> "Boolean"
            typeCell.contains("Float") -> "Float"
            typeCell.contains("String") -> "String"
            else -> "Enum"
        }
        Row(
            flow = groups[1],
            key = groups[2],
            kind = kind,
            range = groups[4].replace("`", "").replace('−', '-').trim(),
            default = groups[5].replace("`", "").trim(),
            setter = groups[6],
        )
    }.toList()

    @Test
    fun `every documented DSP setting row matches AppSettings and DspSettings`() {
        assertTrue("no DSP settings rows parsed from the guide", rows.size >= 20)
        assertEquals("crossfeedPreset row must be parsed", true, rows.any { it.flow == "crossfeedPreset" })
        for (row in rows) {
            val label = "${row.flow} (${row.key})"
            assertTrue(
                "$label: preference key \"${row.key}\" is not in AppSettings.kt",
                appSettings.contains("\"${row.key}\""),
            )
            assertTrue(
                "$label: flow ${row.flow} is not a MutableStateFlow in AppSettings.kt",
                Regex("""val ${row.flow}\s*(:[^=]+)?=\s*MutableStateFlow""").containsMatchIn(appSettings),
            )
            assertTrue(
                "$label: setter ${row.setter} is not defined in AppSettings.kt",
                appSettings.contains("fun ${row.setter}("),
            )
            val keyConst = Regex("""const val (\w+)\s*=\s*"${Regex.escape(row.key)}"""").find(appSettings)
                ?.groupValues?.get(1)
            assertTrue("$label: no KEY_* constant for the preference key", keyConst != null)
            val loader = Regex(
                """get(?:Boolean|Float|String|Int)\(${Regex.escape(keyConst!!)},\s*([^)\n]+)\)"""
            ).find(appSettings)
            assertTrue("$label: no default read for ${keyConst}", loader != null)
            var codeDefault = loader!!.groupValues[1].trim()
            if (codeDefault == "null") {
                val lineEnd = appSettings.indexOf('\n', loader.range.last).let { if (it < 0) appSettings.length else it }
                val line = appSettings.substring(loader.range.first, lineEnd)
                val elvis = Regex("""\?:\s*([\w.]+)""").find(line)?.groupValues?.get(1)
                assertTrue("$label: no default after a null preference read", elvis != null)
                codeDefault = elvis!!
            }
            when (row.kind) {
                "Float" -> assertEquals(
                    "$label: documented default ${row.default}",
                    numeric(row.default),
                    numeric(codeDefault),
                    1e-4f,
                )
                "Boolean" -> assertEquals(
                    "$label: documented default ${row.default}",
                    row.default.lowercase(),
                    resolve(codeDefault).lowercase(),
                )
                "String" -> assertEquals(
                    "$label: documented default ${row.default}",
                    row.default,
                    resolve(codeDefault),
                )
                else -> assertEquals(
                    "$label: documented default ${row.default}",
                    row.default,
                    resolve(codeDefault.substringBefore(".name")).substringAfterLast('.'),
                )
            }
            val rangeMatch = Regex("""(-?[0-9.]+)\.\.(-?[0-9.]+)""").find(row.range)
            if (rangeMatch != null && row.kind == "Float") {
                val setterBody = Regex("""fun ${row.setter}\([^)]*\)\s*\{(.*?)\n    \}""", RegexOption.DOT_MATCHES_ALL)
                    .find(appSettings)?.groupValues?.get(1)
                assertTrue("$label: setter body not found", setterBody != null)
                val coerce = Regex("""coerceIn\(([^,]+),\s*([^)]+)\)""").find(setterBody!!)
                assertTrue("$label: setter has no coerceIn range", coerce != null)
                assertEquals(
                    "$label: documented minimum",
                    rangeMatch.groupValues[1].toFloat(),
                    numeric(coerce!!.groupValues[1]),
                    1e-4f,
                )
                assertEquals(
                    "$label: documented maximum",
                    rangeMatch.groupValues[2].toFloat(),
                    numeric(coerce.groupValues[2]),
                    1e-4f,
                )
            }
        }
    }

    @Test
    fun `every DspStatus field is documented in the DSP guide`() {
        val body = Regex("""data class DspStatus\((.*?)\n\)""", RegexOption.DOT_MATCHES_ALL)
            .find(dspStatus)?.groupValues?.get(1)
        assertTrue("DspStatus declaration not found", body != null)
        val fields = Regex("""val (\w+):""").findAll(body!!).map { it.groupValues[1] }.toList()
        assertTrue("no DspStatus fields found", fields.isNotEmpty())
        for (field in fields) {
            assertTrue("DspStatus.$field is missing from the DSP guide", dspGuide.contains("`$field"))
        }
        assertTrue("DspStatus.stage(id) is not documented", dspGuide.contains("`stage(id)`"))
    }

    @Test
    fun `every AudioEngineState field is documented in the engine guide`() {
        val body = Regex("""data class AudioEngineState\((.*?)\n\)\s*\{""", RegexOption.DOT_MATCHES_ALL)
            .find(engineState)?.groupValues?.get(1)
        assertTrue("AudioEngineState declaration not found", body != null)
        val fields = Regex("""val (\w+):""").findAll(body!!).map { it.groupValues[1] }.toList()
        assertTrue("no AudioEngineState fields found", fields.isNotEmpty())
        for (field in fields) {
            assertTrue("AudioEngineState.$field is missing from the engine guide", engineGuide.contains("`$field"))
        }
        assertTrue("isBypassed is missing from the engine guide", engineGuide.contains("`isBypassed`"))
    }

    @Test
    fun `every engine UI intent and persisted key is documented`() {
        val busBody = Regex("""object AudioEngineBus\s*\{(.*)""", RegexOption.DOT_MATCHES_ALL)
            .find(engineBus)?.groupValues?.get(1) ?: error("AudioEngineBus not found")
        val intents = Regex("""fun (\w+)\(""").findAll(busBody).map { it.groupValues[1] }.toList()
            .filterNot { it == "attach" || it == "detach" || it == "withController" }
        assertTrue("no AudioEngineBus intents found", intents.isNotEmpty())
        for (intent in intents) {
            assertTrue("AudioEngineBus.$intent is missing from the engine guide", engineGuide.contains("`$intent("))
        }
        val keys = Regex("""(?:getBoolean|getFloat|getString|putBoolean|putFloat|putString|contains)\("([a-z_]+)"""").findAll(engineRuntime)
            .map { it.groupValues[1] }
            .filterNot { it == "audio_engine" }
            .toSet()
        assertTrue("no persisted engine keys found", keys.isNotEmpty())
        for (key in keys) {
            assertTrue("persisted key $key is missing from the engine guide", engineGuide.contains(key))
        }
    }

    @Test
    fun `documented AutoEqTuning constants match the code`() {
        val expected = mapOf(
            "DEFAULT_INTENSITY_PERCENT" to "60f",
            "DEFAULT_RANGE_DB" to "3f",
            "MIN_RANGE_DB" to "1f",
            "MAX_RANGE_DB" to "6f",
            "DEADBAND_DB" to "0.5f",
            "CONSECUTIVE_WINDOWS" to "2",
            "EMA_SECONDS" to "10f",
            "WINDOW_SECONDS" to "2f",
            "SMOOTHING_MS" to "300",
            "COMPARE_SMOOTHING_MS" to "150",
            "MIN_STYLE_CONFIDENCE" to "0.35f",
        )
        for ((name, value) in expected) {
            assertTrue(
                "AutoEqTuning.$name is not $value in the code",
                Regex("""const val $name\s*=\s*${Regex.escape(value)}""").containsMatchIn(autoEqControl),
            )
            assertTrue(
                "AutoEqTuning.$name = $value is not in the engine guide",
                engineGuide.contains("$name = $value"),
            )
        }
        assertTrue(
            "the engine guide must not claim the persisted Auto-EQ default is true",
            !engineGuide.contains("| `autoEqEnabled` | `Boolean` | `true` |"),
        )
    }
}
