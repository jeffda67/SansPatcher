package com.sans.patchloader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

/**
 * Receives the PackageInstaller session result for the patched APK install.
 * The session commit shows the system's install confirmation UI; this
 * receiver just reports the outcome so a failure is not silent.
 */
class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val text = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "Installed — launch the game."
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The system hands us the confirmation UI intent — launch it.
                val confirm = intent.getParcelableExtra<Intent>(
                    Intent.EXTRA_INTENT
                ) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(confirm)
                return
            }
            else -> "Install failed: ${msg ?: "status $status"}"
        }
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }
}
