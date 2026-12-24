package com.music.bitchord.crash

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.music.bitchord.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shows the crash report, the previous process's system exit reason and any
 * non-fatal engine errors as soon as the app starts, in debug and release.
 */
@Composable
fun CrashReportGate() {
    var report by remember { mutableStateOf<CrashReport?>(null) }
    LaunchedEffect(Unit) {
        report = withContext(Dispatchers.IO) { CrashReporter.pendingReport(awaitExitMs = 400L) }
    }
    val current = report ?: return
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        CrashReportScreen(
            report = current,
            onDismiss = {
                CrashReporter.dismiss()
                report = null
            },
        )
    }
}

/** Full-screen crash report with Copy, Share and Dismiss. */
@Composable
fun CrashReportScreen(report: CrashReport, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val combined = buildString {
        report.crashText?.let { append("=== Last crash ===\n").append(it).append("\n\n") }
        report.exitReasonText?.let { append("=== System exit reason ===\n").append(it).append("\n\n") }
        report.nonFatalText?.let { append("=== Non-fatal errors ===\n").append(it) }
    }.trim()
    var copied by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
        ) {
            Text(
                text = stringResource(R.string.crash_report_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                report.crashText?.let { text ->
                    Text(
                        text = stringResource(R.string.crash_report_section_crash),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SelectionContainer {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
                report.exitReasonText?.let { text ->
                    Text(
                        text = stringResource(R.string.crash_report_section_exit),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SelectionContainer {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
                report.nonFatalText?.let { text ->
                    Text(
                        text = stringResource(R.string.crash_report_section_non_fatal),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    SelectionContainer {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (copied) {
                Text(
                    text = stringResource(R.string.crash_report_copied),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = {
                    clipboard.setText(AnnotatedString(combined))
                    copied = true
                }) {
                    Text(stringResource(R.string.crash_report_copy))
                }
                OutlinedButton(onClick = {
                    runCatching {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.crash_report_title))
                            putExtra(Intent.EXTRA_TEXT, combined)
                        }
                        context.startActivity(Intent.createChooser(send, null))
                    }
                }) {
                    Text(stringResource(R.string.crash_report_share))
                }
                OutlinedButton(onClick = onDismiss) {
                    Text(stringResource(R.string.crash_report_dismiss))
                }
            }
        }
    }
}
