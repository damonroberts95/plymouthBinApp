package com.plymouthbins.app.work

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import com.plymouthbins.app.data.AppLog

/**
 * Where Android reports on an update committed by [com.plymouthbins.app.data.Updater].
 * In the manifest because the answer can arrive after the screen that asked has gone.
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                AppLog.i("Update: waiting for install confirmation")
                runCatching { context.startActivity(confirm!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { AppLog.e("Update: could not show install prompt", it) }
            }
            PackageInstaller.STATUS_SUCCESS -> AppLog.i("Update: installed")
            // Dismissing the prompt is a choice, not a failure.
            PackageInstaller.STATUS_FAILURE_ABORTED -> AppLog.i("Update: cancelled")
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                AppLog.e("Update: install failed ($status) $message")
                Toast.makeText(
                    context, "The update did not install: ${message ?: status}", Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    companion object {
        /** Mutable because Android writes the status into it; explicit so only this receiver gets it. */
        fun sender(context: Context, sessionId: Int): IntentSender {
            val intent = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            return PendingIntent.getBroadcast(context, sessionId, intent, flags).intentSender
        }
    }
}
