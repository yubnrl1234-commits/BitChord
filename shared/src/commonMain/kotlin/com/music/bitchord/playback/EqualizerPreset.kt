package com.music.bitchord.playback

/**
 * The preset list, one gain per centre on the standard fifteen-band grid
 * [EqGrid15.CENTERS_HZ].
 *
 * Each curve was re-authored from the old seven-slider preset: the old
 * response was fitted onto the 15-band grid within 0.5 dB at the old band
 * centres, then rounded to 0.5 dB. Preset ids and names are unchanged so a
 * saved selection still resolves. [CUSTOM] carries no gains; it is what the
 * screen reports once a band has been moved, so the preset row stops naming a
 * curve the bands no longer match.
 */
enum class EqualizerPreset(vararg val bandsDb: Float) {
    FLAT(
        0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
    ),
    ACOUSTIC(
        2.5f, 2.5f, 1f, 0f, 1f, 0.5f, 0f, 0.5f, 1.5f, 1.5f, 2.5f, 1.5f, 2f, 0.5f, 1f,
    ),
    BASS_BOOST(
        5.5f, 5f, 2f, 1f, 3f, 1.5f, 1.5f, 0.5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
    ),
    BASS_CUT(
        -5.5f, -5f, -2f, -1f, -3f, -1.5f, -1.5f, -0.5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
    ),
    VOCAL(
        -2.5f, -2.5f, -1f, 0f, -1f, 0f, 1f, 1.5f, 3.5f, 2f, 3f, 1.5f, 1f, 0.5f, -0.5f,
    ),
    TREBLE_BOOST(
        0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0.5f, 1.5f, 1.5f, 2.5f, 0.5f, 4f,
    ),
    TREBLE_CUT(
        0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, -0.5f, -1.5f, -1.5f, -2.5f, -0.5f, -4f,
    ),
    LOUDNESS(
        5.5f, 5f, 1.5f, 0.5f, 2.5f, 1f, 0f, -0.5f, -1.5f, -1f, -1f, 0.5f, 1f, 0f, 4f,
    ),
    SPOKEN_WORD(
        -4.5f, -4f, -1.5f, 0f, -1.5f, 0f, 1.5f, 2f, 4f, 2.5f, 3.5f, 2f, 1.5f, 0.5f, -1.5f,
    ),
    ELECTRONIC(
        4.5f, 4f, 1.5f, 0.5f, 2f, 0.5f, -0.5f, -0.5f, 0f, 0.5f, 1f, 1.5f, 2.5f, 0.5f, 3.5f,
    ),
    ROCK(
        3.5f, 3.5f, 1f, 0.5f, 2f, 0f, -1f, -0.5f, -1.5f, 0f, 1f, 1.5f, 2.5f, 0.5f, 3f,
    ),
    HIP_HOP(
        5.5f, 5f, 2f, 0.5f, 3f, 1f, 0.5f, 0f, -1f, 0f, 0.5f, 1f, 1.5f, 0.5f, 2f,
    ),
    JAZZ(
        2.5f, 2.5f, 1f, 0f, 1f, 0.5f, 0f, 0.5f, 1f, 1f, 1.5f, 1f, 1.5f, 0.5f, 2f,
    ),
    CLASSICAL(
        2.5f, 2.5f, 1f, 0.5f, 1.5f, 0.5f, 0f, 0f, 0f, 0.5f, 1f, 1f, 2f, 0.5f, 2.5f,
    ),
    SMALL_SPEAKERS(
        4.5f, 4f, 1.5f, 1f, 3.5f, 1.5f, 2f, 1f, 0.5f, 0f, 0f, -0.5f, -0.5f, 0f, -1.5f,
    ),
    LATE_NIGHT(
        2.5f, 2.5f, 1f, 0f, 0.5f, 0f, 0f, 0.5f, 1.5f, 1f, 1f, 0f, -0.5f, 0f, -2.5f,
    ),
    CUSTOM,
    ;

    val bands: List<Float> get() = bandsDb.toList()

    companion object {
        /**
         * The preset whose curve these fifteen bands are, or [CUSTOM] if they
         * are nobody's. Lets a restored backup name what it restored, and lets
         * a slider dragged back to where it started stop saying "Custom".
         */
        fun matching(bandsDb: List<Float>): EqualizerPreset = entries.firstOrNull { preset ->
            preset != CUSTOM && preset.bandsDb.size == bandsDb.size &&
                preset.bandsDb.indices.all { kotlin.math.abs(preset.bandsDb[it] - bandsDb[it]) < 0.05f }
        } ?: CUSTOM
    }
}
