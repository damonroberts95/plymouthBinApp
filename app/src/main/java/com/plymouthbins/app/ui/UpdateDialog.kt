package com.plymouthbins.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.plymouthbins.app.data.AppLog
import com.plymouthbins.app.data.UpdateRejected
import com.plymouthbins.app.data.Updater
import kotlinx.coroutines.CancellationException

private sealed interface UpdateStep {
    data object NeedsPermission : UpdateStep
    data class Downloading(val read: Long = 0, val total: Long = 0) : UpdateStep
    data class Failed(val message: String) : UpdateStep
}

fun openInBrowser(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        .onFailure { AppLog.e("Could not open browser", it) }
}

/** Downloads [update] with progress, then hands it to Android to install. Cancelling stops the download. */
@Composable
fun UpdateDialog(update: Updater.Update, onClose: () -> Unit) {
    val ctx = LocalContext.current
    fun firstStep(): UpdateStep =
        if (ctx.packageManager.canRequestPackageInstalls()) UpdateStep.Downloading()
        else UpdateStep.NeedsPermission
    var step by remember { mutableStateOf(firstStep()) }
    // The grant lives in Settings; carry on by itself when the user comes back with it on.
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        step = firstStep()
    }

    val downloading = step is UpdateStep.Downloading
    LaunchedEffect(downloading) {
        if (!downloading) return@LaunchedEffect
        try {
            AppLog.i("Update: downloading v${update.tag}")
            val apk = Updater.download(ctx, update) { read, total -> step = UpdateStep.Downloading(read, total) }
            AppLog.i("Update: installing v${update.tag}")
            Updater.install(ctx, apk)
            onClose()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("Update failed", e)
            step = UpdateStep.Failed(
                (e as? UpdateRejected)?.message
                    ?: "The update could not be downloaded. Check your connection, or get it from the release page.",
            )
        }
    }

    AlertDialog(
        // Only the buttons close it, so a stray tap cannot abandon a download.
        onDismissRequest = { if (!downloading) onClose() },
        title = { Text("Update to v${update.tag}") },
        text = {
            when (val s = step) {
                UpdateStep.NeedsPermission -> Text(
                    "Android needs your permission before this app can update itself. " +
                        "Allow Plymouth Bins to install apps, then come back.",
                )
                is UpdateStep.Failed -> Text(s.message)
                is UpdateStep.Downloading -> Column {
                    if (s.total > 0) {
                        LinearProgressIndicator(
                            progress = s.read.toFloat() / s.total,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (s.total > 0 && s.read >= s.total) "Installing…"
                        else "Downloading… ${Formatter.formatShortFileSize(ctx, s.read)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            when (step) {
                UpdateStep.NeedsPermission -> TextButton(onClick = {
                    settings.launch(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${ctx.packageName}"),
                        ),
                    )
                }) { Text("Open settings") }
                is UpdateStep.Failed -> TextButton(onClick = {
                    openInBrowser(ctx, update.htmlUrl)
                    onClose()
                }) { Text("Open release page") }
                is UpdateStep.Downloading -> Unit
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}
