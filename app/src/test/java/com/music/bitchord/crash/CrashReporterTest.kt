package com.music.bitchord.crash

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReporterTest {

    @Test
    fun `handler writes full trace with cause, thread, version, device and time and delegates`() {
        val dir = Files.createTempDirectory("bitchord_crash").toFile()
        val thread = Thread.currentThread()
        var delegated: Throwable? = null
        val error = IllegalStateException(
            "Player is accessed on the wrong thread",
            IllegalArgumentException("root cause here"),
        )

        CrashReporter.handleUncaughtException(
            dir = dir,
            appVersion = "2.3.4 (5678)",
            model = "Pixel 7",
            sdkInt = 34,
            threadName = "DefaultDispatcher-worker-3",
            error = error,
            timeMs = 1_700_000_000_000L,
            delegate = { t, e ->
                assertEquals(thread, t)
                delegated = e
            },
            thread = thread,
        )

        val file = File(dir, "last_crash.txt")
        assertTrue("last_crash.txt must exist", file.isFile)
        val text = file.readText()
        assertTrue(text.contains("thread: DefaultDispatcher-worker-3"))
        assertTrue(text.contains("app version: 2.3.4 (5678)"))
        assertTrue(text.contains("device: Pixel 7 (SDK 34)"))
        assertTrue(text.contains("time: 2023-11-14"))
        assertTrue(text.contains("exception: java.lang.IllegalStateException: Player is accessed on the wrong thread"))
        assertTrue("must include the cause", text.contains("Caused by: java.lang.IllegalArgumentException: root cause here"))
        assertTrue(text.contains("at com.music.bitchord.crash.CrashReporterTest"))
        assertEquals(error, delegated)
    }

    @Test
    fun `handler never throws when the directory cannot be written and still delegates`() {
        val notADirectory = Files.createTempFile("bitchord_crash_notdir", ".txt").toFile()
        var delegated = false
        CrashReporter.handleUncaughtException(
            dir = notADirectory,
            appVersion = "1.0",
            model = "Device",
            sdkInt = 30,
            threadName = "main",
            error = RuntimeException("boom"),
            timeMs = 0L,
            delegate = { _, _ -> delegated = true },
            thread = Thread.currentThread(),
        )
        assertTrue("previous handler must still run", delegated)
    }

    @Test
    fun `handler never throws when the error has no message and delegate throws`() {
        val dir = Files.createTempDirectory("bitchord_crash_nomsg").toFile()
        CrashReporter.handleUncaughtException(
            dir = dir,
            appVersion = "1.0",
            model = "Device",
            sdkInt = 26,
            threadName = "main",
            error = NullPointerException(),
            timeMs = 0L,
            delegate = { _, _ -> throw RuntimeException("delegate failed") },
            thread = Thread.currentThread(),
        )
        val text = File(dir, "last_crash.txt").readText()
        assertTrue(text.contains("exception: java.lang.NullPointerException"))
    }

    @Test
    fun `non-fatal notes are appended, bounded and shown in pending report`() {
        val dir = Files.createTempDirectory("bitchord_crash_nonfatal").toFile()
        repeat(20) { index ->
            CrashReporter.appendNonFatal(
                dir,
                feature = "convolver",
                error = IllegalStateException("failure $index"),
                timeMs = 1_700_000_000_000L + index,
            )
        }
        val file = File(dir, "non_fatal.txt")
        assertTrue(file.isFile)
        val text = file.readText()
        assertTrue(text.contains("feature: convolver"))
        assertFalse("old entries must be dropped", text.contains("failure 0\n"))
        assertTrue("newest entry must stay", text.contains("failure 19"))
        val entries = text.split("\n----\n")
        assertTrue("entry count must stay bounded", entries.size <= 12)
    }

    @Test
    fun `pending report is null without files and dismiss deletes them`() {
        val dir = Files.createTempDirectory("bitchord_crash_pending").toFile()
        CrashReporter.installForTest(dir)
        assertNull(CrashReporter.pendingReport())
        CrashReporter.writeCrashFile(
            dir = dir,
            appVersion = "1.0",
            model = "Device",
            sdkInt = 34,
            threadName = "main",
            error = RuntimeException("crash"),
            timeMs = 1_700_000_000_000L,
        )
        val report = CrashReporter.pendingReport()
        assertNotNull(report)
        assertTrue(report!!.crashText!!.contains("RuntimeException: crash"))
        CrashReporter.dismiss()
        assertFalse(File(dir, "last_crash.txt").exists())
        assertNull(CrashReporter.pendingReport())
    }
}
