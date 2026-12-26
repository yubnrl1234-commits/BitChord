package com.music.bitchord.ui.sound

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeps user-facing text in SoundScreen in string resources, not in Kotlin literals. */
class SoundScreenStringsTest {

    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "app/src/main/java/com/music/bitchord/ui/sound/SoundScreen.kt").isFile }

    private val screen = File(root, "app/src/main/java/com/music/bitchord/ui/sound/SoundScreen.kt").readText()
    private val strings = File(root, "app/src/main/res/values/strings.xml").readText()

    @Test
    fun `sound screen has no hard coded user facing literals`() {
        assertFalse("literal text in a Text()", screen.contains("text = \""))
        assertFalse("String.format with a literal format", screen.contains("String.format("))
        assertFalse("Build string with a unit suffix", screen.contains("} dB\""))
        assertFalse("Build percent string in Kotlin", screen.contains("roundToInt()}%"))
        assertFalse("raw enum label shown to the user", screen.contains("target.label"))
    }

    @Test
    fun `sound screen format strings exist in resources`() {
        for (key in listOf(
            "sound_auto_offsets_status",
            "sound_auto_offsets_since",
            "sound_auto_range_value",
            "sound_auto_target_neutral",
            "sound_auto_target_warm",
            "sound_auto_target_bright",
            "sound_auto_target_bassy",
            "sound_auto_target_by_style",
            "sound_value_percent",
            "sound_value_percent_plus",
            "sound_value_db",
            "sound_value_seconds",
        )) {
            assertTrue("strings.xml is missing $key", strings.contains("name=\"$key\""))
        }
    }
}
