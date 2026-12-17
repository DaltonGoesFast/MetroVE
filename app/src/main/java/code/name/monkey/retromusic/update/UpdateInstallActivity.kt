/*
 * Copyright (c) 2026 MetroVE contributors.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */
package code.name.monkey.retromusic.update

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import code.name.monkey.retromusic.util.DiagnosticLog

/**
 * Receives the package-install session result. The system starts this activity,
 * which is allowed to open the confirmation screen. A broadcast receiver is not.
 */
class UpdateInstallActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        handle(intent)
        finish()
    }

    private fun handle(intent: Intent?) {
        if (intent == null) {
            DiagnosticLog.e(UpdateLog.TAG, "install result missing")
            openApkFallback()
            return
        }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        DiagnosticLog.i(
            UpdateLog.TAG,
            "install result ${statusName(status)} ${message.trim()}",
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = confirmationIntent(intent)
                if (confirm == null) {
                    DiagnosticLog.e(UpdateLog.TAG, "install confirmation intent missing")
                    openApkFallback()
                    return
                }
                try {
                    val launch = Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                    DiagnosticLog.i(UpdateLog.TAG, "opened system install confirmation")
                } catch (error: Exception) {
                    DiagnosticLog.e(UpdateLog.TAG, "could not open system install confirmation", error)
                    openApkFallback()
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                DiagnosticLog.i(UpdateLog.TAG, "install succeeded")
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                DiagnosticLog.w(UpdateLog.TAG, "install aborted ${message.trim()}")
            }

            else -> {
                DiagnosticLog.e(
                    UpdateLog.TAG,
                    "install failed ${statusName(status)} ${message.trim()}",
                )
            }
        }
    }

    private fun openApkFallback() {
        val apk = UpdateInstaller.rememberedApk(this)
        if (apk == null) {
            DiagnosticLog.e(UpdateLog.TAG, "no downloaded apk for installer fallback")
            return
        }
        try {
            startActivity(UpdateInstaller.viewIntent(this, apk))
            DiagnosticLog.i(UpdateLog.TAG, "opened system installer for ${apk.name}")
        } catch (error: Exception) {
            DiagnosticLog.e(UpdateLog.TAG, "could not open system installer", error)
        }
    }

    private fun confirmationIntent(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
    }

    private fun statusName(status: Int): String {
        return when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "PENDING_USER_ACTION"
            PackageInstaller.STATUS_SUCCESS -> "SUCCESS"
            PackageInstaller.STATUS_FAILURE -> "FAILURE"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "FAILURE_ABORTED"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "FAILURE_BLOCKED"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "FAILURE_CONFLICT"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "FAILURE_INCOMPATIBLE"
            PackageInstaller.STATUS_FAILURE_INVALID -> "FAILURE_INVALID"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "FAILURE_STORAGE"
            else -> status.toString()
        }
    }
}
