package com.music.bitchord.playback.audio

import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.audio.convolver.ImpulseConvolverRenderer
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class AppConvolverSettingsTest {

    @Test
    fun `app convolver settings allow impulse responses up to 2 seconds`() {
        val settings = AppSettings.dspSettings(false, false)
        assertTrue("app settings must enable long IRs", settings.convolver.allowLongIr)

        assumeTrue("Host native convolver not built", ImpulseConvolverRenderer.available)
        val rate = 48_000
        val ir2s = AudioAuditFixtures.irFile(rate, 2.0)
        val processor = ImpulseConvolverProcessor()
        processor.configure(rate, 2)
        processor.applySettings(
            settings.convolver.copy(enabled = true, irPath = ir2s.absolutePath, mixPercent = 100f),
        )
        assertTrue(processor.isActive)
        val frames = processor.irFrames
        assertTrue("IR truncated to $frames frames", frames in 2 * rate - 1024..2 * rate + 256)
    }
}
