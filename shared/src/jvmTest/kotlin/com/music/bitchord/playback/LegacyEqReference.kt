package com.music.bitchord.playback

/**
 * Test-only reference for the EQ that was removed: the old seven-slider
 * layout, its tone pad shape and its preset tables. Preset fidelity and
 * migration tests compare the new 15-band curves against these.
 */
object LegacyEqReference {
    val MANUAL_HZ = floatArrayOf(60f, 150f, 400f, 1_000f, 2_500f, 6_000f, 14_000f)
    const val MANUAL_Q = 1.0f
    const val MANUAL_RANGE_DB = 12f
    const val TONE_STEPS = 5
    const val TONE_DB_PER_STEP = 1.2f

    val PRESET_GAINS: Map<String, List<Float>> = mapOf(
        "FLAT" to listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f),
        "ACOUSTIC" to listOf(3f, 1.5f, 0f, 1.5f, 2.5f, 2f, 1f),
        "BASS_BOOST" to listOf(6f, 4f, 1.5f, 0f, 0f, 0f, 0f),
        "BASS_CUT" to listOf(-6f, -4f, -1.5f, 0f, 0f, 0f, 0f),
        "VOCAL" to listOf(-3f, -1.5f, 1f, 3.5f, 3f, 1f, -1f),
        "TREBLE_BOOST" to listOf(0f, 0f, 0f, 0f, 1.5f, 3.5f, 5f),
        "TREBLE_CUT" to listOf(0f, 0f, 0f, 0f, -1.5f, -3.5f, -5f),
        "LOUDNESS" to listOf(6f, 3.5f, 0f, -1.5f, -1f, 2f, 5f),
        "SPOKEN_WORD" to listOf(-5f, -2.5f, 1.5f, 4f, 3.5f, 1.5f, -2f),
        "ELECTRONIC" to listOf(5f, 3f, -1f, 0f, 1f, 3f, 4f),
        "ROCK" to listOf(4f, 2.5f, -1f, -1.5f, 1f, 3f, 3.5f),
        "HIP_HOP" to listOf(6f, 4f, 0.5f, -1f, 0.5f, 2f, 2.5f),
        "JAZZ" to listOf(3f, 1.5f, 0f, 1f, 1.5f, 2f, 2.5f),
        "CLASSICAL" to listOf(3f, 2f, 0f, 0f, 1f, 2.5f, 3f),
        "SMALL_SPEAKERS" to listOf(5f, 4f, 2f, 0.5f, 0f, -1f, -2f),
        "LATE_NIGHT" to listOf(3f, 1f, 0f, 1.5f, 1f, -1f, -3f),
    )

    /** The old seven-slider curve: shelves at the ends, Q = 1 bells between. */
    fun manualCurve(bandsDb: List<Float>): List<EqBand> = List(MANUAL_HZ.size) { i ->
        val type = when (i) {
            0 -> EqBandType.LOW_SHELF
            MANUAL_HZ.lastIndex -> EqBandType.HIGH_SHELF
            else -> EqBandType.PEAK
        }
        EqBand(type, MANUAL_HZ[i], bandsDb.getOrElse(i) { 0f }.coerceIn(-MANUAL_RANGE_DB, MANUAL_RANGE_DB), MANUAL_Q)
    }

    /** The old tone pad curve: 250 Hz low shelf, 1 kHz bell, 4 kHz high shelf. */
    fun toneCurve(x: Int, y: Int, focused: Boolean): List<EqBand> {
        val tilt = x.coerceIn(-TONE_STEPS, TONE_STEPS) * TONE_DB_PER_STEP
        val contour = y.coerceIn(-TONE_STEPS, TONE_STEPS) * TONE_DB_PER_STEP
        val shelfQ = if (focused) 0.9f else 0.5f
        val bellQ = if (focused) 2.2f else 0.7f
        return listOf(
            EqBand(EqBandType.LOW_SHELF, 250f, -tilt, shelfQ),
            EqBand(EqBandType.PEAK, 1_000f, contour, bellQ),
            EqBand(EqBandType.HIGH_SHELF, 4_000f, tilt, shelfQ),
        )
    }
}
