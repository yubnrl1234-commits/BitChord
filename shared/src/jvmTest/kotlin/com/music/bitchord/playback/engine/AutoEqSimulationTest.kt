package com.music.bitchord.playback.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEqSimulationTest {

    private fun loudBass(): FloatArray = FloatArray(10).also { it[0] = 8f }

    @Test
    fun `tuning defaults match the documented control contract`() {
        assertEquals(60f, AutoEqTuning.DEFAULT_INTENSITY_PERCENT, 0f)
        assertEquals(3f, AutoEqTuning.DEFAULT_RANGE_DB, 0f)
        assertEquals(6f, AutoEqTuning.MAX_RANGE_DB, 0f)
        assertEquals(0.5f, AutoEqTuning.DEADBAND_DB, 0f)
        assertEquals(2, AutoEqTuning.CONSECUTIVE_WINDOWS)
        assertEquals(10f, AutoEqTuning.EMA_SECONDS, 0f)
        assertEquals(300, AutoEqTuning.SMOOTHING_MS)
        assertEquals(150, AutoEqTuning.COMPARE_SMOOTHING_MS)
    }

    @Test
    fun `default policy reacts after two windows and caps at the range limit`() {
        val policy = AutoEqPolicy()
        assertEquals(60f, policy.strengthPercent, 1e-3f)
        assertEquals(3f, policy.rangeDb(), 0f)
        val first = policy.update(loudBass())
        assertTrue("first window is pending only", first.all { it == 0f })
        assertEquals(1, policy.maxPendingWindows())

        val second = policy.update(loudBass())
        // 8 dB * 60% = 4.8 dB, clamped to the default 3 dB range.
        assertEquals(-3f, second[0], 1e-4f)
        assertEquals(-3f, policy.currentOffsets()[0], 1e-4f)
        assertFalse(policy.withinDeadband())

        policy.setRangeDb(6f)
        repeat(4) { policy.update(loudBass()) }
        assertEquals(-4.8f, policy.currentOffsets()[0], 1e-3f)
        policy.setIntensityPercent(100f)
        repeat(4) { policy.update(loudBass()) }
        assertEquals(-6f, policy.currentOffsets()[0], 1e-3f)
    }

    @Test
    fun `a move inside the deadband does not change the applied offsets`() {
        val policy = AutoEqPolicy(strengthPercent = 100f, maxAdjustmentDb = 6f)
        repeat(3) { policy.update(loudBass()) }
        val applied = policy.currentOffsets()[0]
        assertEquals(-6f, applied, 1e-4f)

        // 7.8 dB -> desired -6.0 plus only 0.2 dB: under the 0.5 dB deadband.
        val small = FloatArray(10).also { it[0] = 7.8f }
        repeat(6) { policy.update(small) }
        assertEquals(applied, policy.currentOffsets()[0], 1e-4f)
        assertTrue("small move must not bank pending windows", policy.pendingWindows().all { it == 0 })
        assertFalse(policy.withinDeadband())
        val quiet = AutoEqPolicy()
        quiet.update(FloatArray(10).also { it[0] = 0.2f })
        quiet.update(FloatArray(10).also { it[0] = 0.2f })
        assertTrue(quiet.withinDeadband())
    }

    @Test
    fun `style resolves genre first then tonal and feature centroids with fallback`() {
        val genre = StyleResolver.resolve("Hip-Hop", null, null, null)
        assertEquals(AutoEqStyle.HIP_HOP_ELECTRONIC, genre.style)
        assertTrue(genre.confidence >= 0.9f)

        val podcast = StyleResolver.resolve("Podcast", null, null, null)
        assertEquals(AutoEqStyle.VOCAL_SPEECH, podcast.style)

        val rockTonal = floatArrayOf(2f, 2f, 1f, 0f, 0.5f, 1f, 2f, 2.5f, 2f, 1f)
        val rock = StyleResolver.resolve(null, rockTonal, 140f, 0.85f, 0.8f, 0.3f)
        assertEquals(AutoEqStyle.ROCK_METAL, rock.style)
        assertTrue(rock.confidence >= AutoEqTuning.MIN_STYLE_CONFIDENCE)

        val unknown = StyleResolver.resolve(null, null, null, null)
        assertEquals(AutoEqStyle.NEUTRAL, unknown.style)
        assertEquals(0f, unknown.confidence, 0f)

        val lowConfidence = StyleResolver.resolve(
            null,
            FloatArray(10) { if (it == 0) 40f else 0f },
            null,
            null,
        )
        assertEquals(AutoEqStyle.NEUTRAL, lowConfidence.style)
        assertTrue(lowConfidence.confidence < AutoEqTuning.MIN_STYLE_CONFIDENCE)
    }

    @Test
    fun `target curves follow target choice and style confidence fallback`() {
        val neutral = AutoEqTargets.targetDb(AutoEqTarget.NEUTRAL, AutoEqStyle.POP, 0.9f)
        assertTrue(neutral.all { it == 0f })

        val warm = AutoEqTargets.targetDb(AutoEqTarget.WARM, AutoEqStyle.NEUTRAL, 0f)
        val bassy = AutoEqTargets.targetDb(AutoEqTarget.BASSY, AutoEqStyle.NEUTRAL, 0f)
        val bright = AutoEqTargets.targetDb(AutoEqTarget.BRIGHT, AutoEqStyle.NEUTRAL, 0f)
        assertTrue(warm[1] > 0f && warm[9] < 0f)
        assertTrue(bassy[1] > warm[1])
        assertTrue(bright[7] > 0f && bright[1] < 0f)

        val byStyle = AutoEqTargets.targetDb(AutoEqTarget.BY_STYLE, AutoEqStyle.HIP_HOP_ELECTRONIC, 0.9f)
        assertEquals(AutoEqStyle.HIP_HOP_ELECTRONIC.label, AutoEqStyle.HIP_HOP_ELECTRONIC.label)
        assertTrue(byStyle[1] > 0f)
        val fallback = AutoEqTargets.targetDb(AutoEqTarget.BY_STYLE, AutoEqStyle.HIP_HOP_ELECTRONIC, 0.1f)
        assertTrue(fallback.all { it == 0f })

        // Copies are isolated from the shared table.
        val curve = AutoEqTargets.styleCurve(AutoEqStyle.POP)
        curve[0] = 99f
        assertTrue(AutoEqTargets.styleCurve(AutoEqStyle.POP)[0] != 99f)
    }

    @Test
    fun `activity exposes a specific reason and readable status for every state`() {
        val reasons = AutoEqReason.entries
        for (reason in reasons) {
            val activity = AutoEqActivity(reason = reason, detail = if (reason == AutoEqReason.ERROR) "boom" else null)
            assertTrue("$reason needs status text", activity.statusText.isNotBlank())
        }
        assertTrue(AutoEqText.describe(AutoEqActivity(reason = AutoEqReason.ERROR, detail = "boom")).contains("boom"))
        assertTrue(AutoEqText.describe(AutoEqActivity(reason = AutoEqReason.BYPASSED_BIT_PERFECT)).contains("bit-perfect", ignoreCase = true))
        assertTrue(AutoEqText.describe(AutoEqActivity(reason = AutoEqReason.BYPASSED_PASSTHROUGH)).contains("passthrough", ignoreCase = true))
        assertTrue(AutoEqText.describe(AutoEqActivity(reason = AutoEqReason.WITHIN_DEADBAND)).contains("Balanced", ignoreCase = true))
        assertTrue(AutoEqText.describe(AutoEqActivity(reason = AutoEqReason.WARMING_UP)).contains("Warming", ignoreCase = true))

        val active = AutoEqActivity(
            reason = AutoEqReason.ACTIVE,
            finalOffsetsDb = listOf(-2f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1.5f, 0f),
            targetChoice = AutoEqTarget.WARM,
            style = AutoEqStyle.POP,
            styleConfidence = 0.7f,
        )
        assertTrue(active.statusText.contains("bass", ignoreCase = true))
        assertTrue(active.statusText.contains("Reducing", ignoreCase = true))
        assertTrue(active.statusText.contains("2", ignoreCase = true))

        val compare = active.copy(compareActive = true)
        assertTrue(compare.statusText.startsWith("Comparing - "))
        assertTrue(compare.compareActive)
    }
}
