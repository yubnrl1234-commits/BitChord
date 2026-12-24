package com.music.bitchord.crash

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Everything the crash screen can show: the last fatal crash, the system's
 *  exit reason for the previous process, and recorded non-fatal engine errors. */
data class CrashReport(
    val crashText: String?,
    val exitReasonText: String?,
    val nonFatalText: String?,
)

/**
 * Process-wide crash recorder.
 *
 * The uncaught-exception handler installed by [install] writes the crash to
 * `filesDir/crash/last_crash.txt` and then delegates to the previous handler.
 * On the next launch the report screen shows that file, plus the last system
 * exit reason on API 30+ when it was a crash, native crash or ANR, plus any
 * non-fatal notes recorded by the fail-safe engine wrappers.
 *
 * Every entry point is wrapped so reporting can never throw or replace the
 * original crash.
 */
object CrashReporter {
    const val DIRECTORY = "crash"
    const val CRASH_FILE = "last_crash.txt"
    const val EXIT_FILE = "last_exit.txt"
    const val NON_FATAL_FILE = "non_fatal.txt"

    private const val MAX_TRACE_BYTES = 256 * 1024
    private const val MAX_ENTRY_CHARS = 12_000
    private const val MAX_NON_FATAL_ENTRIES = 12

    @Volatile private var crashDir: File? = null
    @Volatile private var appVersion: String = "unknown"
    @Volatile private var installed: Boolean = false
    @Volatile private var exitCapture: CountDownLatch? = null
    private val seenNonFatal = HashSet<String>()

    /** Installs the default uncaught-exception handler. Safe to call once, first thing in Application.onCreate. */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = try {
            context.applicationContext
        } catch (_: Throwable) {
            context
        }
        val dir = try {
            File(app.filesDir, DIRECTORY)
        } catch (_: Throwable) {
            null
        }
        appVersion = try {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            "${info.versionName ?: "?"} (${info.versionCode})"
        } catch (_: Throwable) {
            "unknown"
        }
        crashDir = dir
        val version = appVersion
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                handleUncaughtException(
                    dir = dir,
                    appVersion = version,
                    model = try { Build.MODEL ?: "" } catch (_: Throwable) { "" },
                    sdkInt = try { Build.VERSION.SDK_INT } catch (_: Throwable) { 0 },
                    threadName = try { thread.name ?: "" } catch (_: Throwable) { "" },
                    error = error,
                    timeMs = System.currentTimeMillis(),
                    delegate = { t, e -> previous?.uncaughtException(t, e) },
                    thread = thread,
                )
            } catch (_: Throwable) {
                try {
                    previous?.uncaughtException(thread, error)
                } catch (_: Throwable) {
                    // Nothing more can be done.
                }
            }
        }
    }

    /**
     * Handler body, separated from [install] so a unit test can exercise the
     * file writing without touching the process-wide default handler. Never
     * throws: the file write is wrapped and [delegate] always runs.
     */
    internal fun handleUncaughtException(
        dir: File?,
        appVersion: String,
        model: String,
        sdkInt: Int,
        threadName: String,
        error: Throwable,
        timeMs: Long,
        delegate: ((Thread, Throwable) -> Unit)?,
        thread: Thread? = null,
    ) {
        try {
            if (dir != null) {
                writeCrashFile(dir, appVersion, model, sdkInt, threadName, error, timeMs)
            }
        } catch (_: Throwable) {
            // Reporting must never mask the crash.
        }
        try {
            if (thread != null) delegate?.invoke(thread, error)
        } catch (_: Throwable) {
            // Previous handler failing must not crash the reporter either.
        }
    }

    /** Writes [error] to `<dir>/last_crash.txt` (thread name, version, device, time and full trace). */
    internal fun writeCrashFile(
        dir: File,
        appVersion: String,
        model: String,
        sdkInt: Int,
        threadName: String,
        error: Throwable,
        timeMs: Long,
    ): File {
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, CRASH_FILE)
        val text = buildString {
            append("time: ").append(formatTime(timeMs)).append('\n')
            append("thread: ").append(threadName).append('\n')
            append("app version: ").append(appVersion).append('\n')
            append("device: ").append(model).append(" (SDK ").append(sdkInt).append(")\n")
            append("exception: ").append(error.javaClass.name)
            error.message?.let { append(": ").append(it) }
            append("\n\nstack trace:\n")
            append(stackTraceOf(error))
        }
        writeText(target, text)
        return target
    }

    /** Full trace including causes and suppressed exceptions. */
    internal fun stackTraceOf(error: Throwable): String {
        val writer = StringWriter()
        PrintWriter(writer).use { error.printStackTrace(it) }
        val full = writer.toString()
        return if (full.length > MAX_ENTRY_CHARS) full.take(MAX_ENTRY_CHARS) + "\n…(truncated)" else full
    }

    /** Records a non-fatal failure of an optional engine feature (shown under "Non-fatal errors"). */
    fun nonFatal(feature: String, error: Throwable) {
        try {
            val dir = crashDir ?: return
            val key = feature + "|" + error.javaClass.name + "|" + (error.message ?: "")
            synchronized(seenNonFatal) {
                if (!seenNonFatal.add(key)) return
            }
            appendNonFatal(dir, feature, error, System.currentTimeMillis())
        } catch (_: Throwable) {
            // Diagnostics must never take the audio path down.
        }
    }

    /** Appends one non-fatal note to `<dir>/non_fatal.txt`, keeping the newest entries. */
    internal fun appendNonFatal(dir: File, feature: String, error: Throwable, timeMs: Long) {
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, NON_FATAL_FILE)
        val entry = buildString {
            append("time: ").append(formatTime(timeMs)).append('\n')
            append("feature: ").append(feature).append('\n')
            append(stackTraceOf(error)).append('\n')
        }
        val existing = readText(target).orEmpty().trim()
        val entries = if (existing.isEmpty()) ArrayList() else ArrayList(existing.split(SEPARATOR).toMutableList())
        entries.add(entry)
        while (entries.size > MAX_NON_FATAL_ENTRIES) entries.removeAt(0)
        writeText(target, entries.joinToString(SEPARATOR))
    }

    /**
     * Reads the previous process's exit reason on API 30+. Writes
     * `<dir>/last_exit.txt` when the latest exit was a crash, native crash or
     * ANR, including its description and trace.
     */
    fun captureExitReasons(context: Context) {
        try {
            val dir = crashDir ?: return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            val app = context.applicationContext
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val reasons = manager.getHistoricalProcessExitReasons(app.packageName, 0, 8) ?: return
            val latest = reasons
                .filter {
                    it.reason == ApplicationExitInfo.REASON_CRASH ||
                        it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        it.reason == ApplicationExitInfo.REASON_ANR
                }
                .maxByOrNull { it.timestamp } ?: return
            val target = File(dir, EXIT_FILE)
            val stamp = "timestamp: ${latest.timestamp}"
            if (readText(target)?.contains(stamp) == true) return
            val trace = readExitTrace(latest)
            val text = buildString {
                append(stamp).append('\n')
                append("time: ").append(formatTime(latest.timestamp)).append('\n')
                append("reason: ").append(reasonLabel(latest.reason)).append('\n')
                append("description: ").append(latest.description ?: "none").append('\n')
                if (trace.isNotBlank()) {
                    append("\ntrace:\n").append(trace)
                }
            }
            writeText(target, text)
        } catch (_: Throwable) {
            // Exit-reason capture is best effort.
        }
    }

    /** Starts [captureExitReasons] on a background thread; [pendingReport] waits briefly for it. */
    fun captureExitReasonsAsync(context: Context) {
        val app = try { context.applicationContext } catch (_: Throwable) { context }
        val latch = CountDownLatch(1)
        exitCapture = latch
        try {
            Thread({
                try {
                    captureExitReasons(app)
                } finally {
                    latch.countDown()
                }
            }, "crash-exit-reasons").apply { isDaemon = true }.start()
        } catch (_: Throwable) {
            latch.countDown()
        }
    }

    /** The report to show now, or null when there is nothing to report. */
    fun pendingReport(awaitExitMs: Long = 0L): CrashReport? {
        try {
            val dir = crashDir ?: return null
            if (awaitExitMs > 0L) {
                try {
                    exitCapture?.await(awaitExitMs, TimeUnit.MILLISECONDS)
                } catch (_: Throwable) {
                    // Proceed with whatever is on disk.
                }
            }
            val crash = readText(File(dir, CRASH_FILE))
            val exit = readText(File(dir, EXIT_FILE))
            val nonFatal = readText(File(dir, NON_FATAL_FILE))
            if (crash == null && exit == null && nonFatal == null) return null
            return CrashReport(crash, exit, nonFatal)
        } catch (_: Throwable) {
            return null
        }
    }

    /** Test hook: points the reader at a temporary directory. */
    internal fun installForTest(dir: File) {
        crashDir = dir
    }

    /** Deletes the report files after the user dismisses the screen. */
    fun dismiss() {
        try {
            val dir = crashDir ?: return
            File(dir, CRASH_FILE).delete()
            File(dir, EXIT_FILE).delete()
            File(dir, NON_FATAL_FILE).delete()
            synchronized(seenNonFatal) { seenNonFatal.clear() }
        } catch (_: Throwable) {
            // Best effort.
        }
    }

    private const val SEPARATOR = "\n----\n"

    internal fun formatTime(timeMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(timeMs))

    private fun readExitTrace(info: ApplicationExitInfo): String {
        return try {
            info.traceInputStream?.use { input ->
                // Read in a loop: InputStream.readNBytes is not available on
                // API 30-32, where this code also runs.
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                while (out.size() < MAX_TRACE_BYTES) {
                    val wanted = minOf(buffer.size, MAX_TRACE_BYTES - out.size())
                    val read = input.read(buffer, 0, wanted)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }.orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun reasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        else -> "reason $reason"
    }

    private fun readText(file: File): String? {
        return try {
            if (!file.isFile) null else file.readText().takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeText(file: File, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
        }
    }
}
