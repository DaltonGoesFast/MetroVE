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

import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import code.name.monkey.retromusic.util.DiagnosticLog
import java.io.File
import java.io.FileInputStream

/**
 * Hands a verified APK to the system installer.
 *
 * The session always requires user confirmation. [PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED]
 * is never set, so an update cannot install silently even after MetroVE becomes
 * the installer of record. The session result is delivered to [UpdateInstallActivity]
 * with a mutable activity [PendingIntent]. The system brings that activity forward,
 * and it launches the confirmation screen. Starting that screen from a broadcast
 * receiver is blocked on Android 10+ and is unreliable on Samsung and other
 * Android 13 skins.
 *
 * If the session cannot be created, the same APK is opened with ACTION_VIEW
 * through FileProvider, which is the path the Files app already uses.
 */
internal object UpdateInstaller {
    private const val PREFS = "metro_update_installer"
    private const val KEY_APK = "apk_path"
    private const val MIME = "application/vnd.android.package-archive"

    fun canRequestInstall(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    fun unknownAppsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    fun remember(context: Context, apk: File) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APK, apk.absolutePath)
            .apply()
    }

    fun rememberedApk(context: Context): File? {
        val path = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_APK, null)
            ?: return null
        val file = File(path)
        return file.takeIf { it.isFile }
    }

    /**
     * Copies [apk] into a package-install session and commits it.
     * Returns true when the system accepted the session. The confirmation
     * screen arrives through [UpdateInstallActivity].
     */
    fun commitSession(context: Context, apk: File): Boolean {
        val app = context.applicationContext
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setSize(apk.length())
        params.setAppPackageName(app.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            params.setInstallReason(PackageManager.INSTALL_REASON_USER)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        var sessionId = -1
        var committed = false
        try {
            sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            try {
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    FileInputStream(apk).use { input -> input.copyTo(output) }
                    output.flush()
                    session.fsync(output)
                }
                val callback = statusIntent(app, sessionId)
                session.commit(callback.intentSender)
                committed = true
                DiagnosticLog.i(
                    UpdateLog.TAG,
                    "install session $sessionId committed for ${apk.name} (${apk.length()} bytes)",
                )
            } catch (error: Exception) {
                if (!committed) {
                    try {
                        session.abandon()
                    } catch (abandon: Exception) {
                        DiagnosticLog.w(UpdateLog.TAG, "could not abandon session $sessionId: ${abandon.message}")
                    }
                }
                throw error
            } finally {
                try {
                    session.close()
                } catch (close: Exception) {
                    DiagnosticLog.w(UpdateLog.TAG, "could not close session $sessionId: ${close.message}")
                }
            }
        } catch (error: Exception) {
            DiagnosticLog.e(UpdateLog.TAG, "install session failed", error)
            if (sessionId >= 0 && !committed) {
                try {
                    installer.abandonSession(sessionId)
                } catch (_: Exception) {
                }
            }
            return false
        }
        return committed
    }

    fun viewIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName, apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME)
            clipData = ClipData.newRawUri(apk.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        grantToInstallers(context, intent, uri)
        return intent
    }

    private fun grantToInstallers(context: Context, intent: Intent, uri: Uri) {
        val manager = context.packageManager
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            manager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        for (resolve in matches) {
            val packageName = resolve.activityInfo?.packageName ?: continue
            context.grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun statusIntent(context: Context, sessionId: Int): PendingIntent {
        val intent = Intent(context, UpdateInstallActivity::class.java)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // The system writes the status and the confirmation Intent into this PendingIntent.
            flags = flags or PendingIntent.FLAG_MUTABLE
        }
        return PendingIntent.getActivity(context, sessionId, intent, flags)
    }
}
