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

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import code.name.monkey.retromusic.util.DiagnosticLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Executors

internal data class InstalledBuild(val versionName: String, val versionCode: Long) {
    fun label(): String = "$versionName ($versionCode)"
}

internal sealed class UpdateCheck {
    data class Available(val installed: InstalledBuild, val release: GithubRelease) : UpdateCheck()
    data class Current(val installed: InstalledBuild, val latest: String) : UpdateCheck()
    data class Failed(val reason: String) : UpdateCheck()
}

internal sealed class UpdateInstall {
    object HandedOff : UpdateInstall()
    data class OpenInstaller(val intent: Intent) : UpdateInstall()
    data class NeedsPermission(val intent: Intent) : UpdateInstall()
    data class Failed(val reason: String) : UpdateInstall()
}

/**
 * Manual update: ask GitHub what the latest release is, and when the user asks,
 * download it, verify it, and hand it to the system installer.
 */
internal object UpdateCoordinator {
    const val PREF_CHECK = "update_check_now"

    private const val MAX_BYTES = 200L * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "metro-update").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val gate = Any()

    fun installedBuild(context: Context): InstalledBuild {
        val info = packageInfo(context)
        val name = info?.versionName?.ifBlank { null } ?: "unknown"
        val code = if (info == null) {
            0L
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return InstalledBuild(name, code)
    }

    fun installedLabel(context: Context): String = installedBuild(context).label()

    fun checkAsync(context: Context, callback: (UpdateCheck) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val result = check(app)
            main.post { callback(result) }
        }
    }

    fun installAsync(context: Context, release: GithubRelease, callback: (UpdateInstall) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val result = downloadAndInstall(app, release)
            main.post { callback(result) }
        }
    }

    fun check(context: Context): UpdateCheck {
        if (!begin()) {
            return UpdateCheck.Failed("An update check is already running.")
        }
        try {
            val installed = installedBuild(context)
            DiagnosticLog.i(UpdateLog.TAG, "check started; installed ${installed.label()}")
            return when (val fetch = GithubReleaseClient.fetchLatest(context)) {
                is ReleaseFetch.Unavailable -> UpdateCheck.Failed(fetch.reason)
                is ReleaseFetch.Found -> {
                    val release = fetch.release
                    DiagnosticLog.i(
                        UpdateLog.TAG,
                        "found ${release.tag} asset ${release.assetName} " +
                            "(${release.size} bytes); installed ${installed.versionName}",
                    )
                    val compared = VersionNames.compare(installed.versionName, release.version)
                    if (compared == null) {
                        DiagnosticLog.w(
                            UpdateLog.TAG,
                            "could not compare ${installed.versionName} with ${release.version}",
                        )
                        UpdateCheck.Failed("Couldn't compare version names.")
                    } else if (compared > 0) {
                        DiagnosticLog.i(
                            UpdateLog.TAG,
                            "update available: ${release.version} is newer than ${installed.versionName}",
                        )
                        UpdateCheck.Available(installed, release)
                    } else {
                        DiagnosticLog.i(
                            UpdateLog.TAG,
                            "no newer release (${release.version} vs ${installed.versionName})",
                        )
                        UpdateCheck.Current(installed, release.version)
                    }
                }
            }
        } finally {
            end()
        }
    }

    fun downloadAndInstall(context: Context, release: GithubRelease): UpdateInstall {
        if (!UpdateInstaller.canRequestInstall(context)) {
            DiagnosticLog.w(UpdateLog.TAG, "install blocked: unknown-apps permission is off")
            return UpdateInstall.NeedsPermission(UpdateInstaller.unknownAppsIntent(context))
        }
        if (!begin()) {
            return UpdateInstall.Failed("An update is already in progress.")
        }
        try {
            DiagnosticLog.i(
                UpdateLog.TAG,
                "download ${release.assetName} from ${release.downloadUrl}",
            )
            val apk = prepareDestination(context, release.assetName)
            val downloaded = download(context, release.downloadUrl, apk)
            if (downloaded != null) {
                apk.delete()
                return UpdateInstall.Failed(downloaded)
            }
            DiagnosticLog.i(UpdateLog.TAG, "download finished ${apk.name} (${apk.length()} bytes)")
            when (val verified = ApkVerifier.verify(context, apk)) {
                is ApkCheck.Rejected -> {
                    apk.delete()
                    return UpdateInstall.Failed(verified.reason)
                }
                is ApkCheck.Accepted -> {
                    DiagnosticLog.i(
                        UpdateLog.TAG,
                        "installing ${verified.versionName} (${verified.versionCode})",
                    )
                }
            }
            UpdateInstaller.remember(context, apk)
            if (UpdateInstaller.commitSession(context, apk)) {
                return UpdateInstall.HandedOff
            }
            DiagnosticLog.w(UpdateLog.TAG, "session failed; falling back to the system installer")
            return try {
                UpdateInstall.OpenInstaller(UpdateInstaller.viewIntent(context, apk))
            } catch (error: Exception) {
                DiagnosticLog.e(UpdateLog.TAG, "could not build installer intent", error)
                UpdateInstall.Failed("Couldn't open the system installer.")
            }
        } finally {
            end()
        }
    }

    private fun begin(): Boolean {
        synchronized(gate) {
            if (busy) return false
            busy = true
            return true
        }
    }

    private fun end() {
        synchronized(gate) {
            busy = false
        }
    }

    @Volatile
    private var busy = false

    private fun prepareDestination(context: Context, assetName: String): File {
        val dir = File(context.cacheDir, "updates")
        dir.mkdirs()
        val name = safeFileName(assetName)
        dir.listFiles()?.forEach { file ->
            if (file.name != name && !file.delete()) {
                DiagnosticLog.w(UpdateLog.TAG, "could not delete old file ${file.name}")
            }
        }
        return File(dir, name)
    }

    private fun safeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val safe = base.matches(Regex("MetroVE-[A-Za-z0-9._-]+\\.apk"))
        return if (safe) base else "MetroVE-update.apk"
    }

    private fun download(context: Context, url: String, dest: File): String? {
        val partial = File(dest.parentFile, dest.name + ".part")
        if (partial.exists() && !partial.delete()) {
            DiagnosticLog.w(UpdateLog.TAG, "could not delete partial download")
        }
        val connection = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("User-Agent", GithubReleaseClient.userAgent(context))
            }
        } catch (error: IOException) {
            DiagnosticLog.e(UpdateLog.TAG, "download failed", error)
            return "Couldn't download the update."
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                DiagnosticLog.w(UpdateLog.TAG, "download failed: HTTP $code")
                return "Couldn't download the update (HTTP $code)."
            }
            val advertised = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connection.contentLengthLong
            } else {
                @Suppress("DEPRECATION")
                connection.contentLength.toLong()
            }
            if (advertised > MAX_BYTES) {
                DiagnosticLog.w(UpdateLog.TAG, "download refused: $advertised bytes")
                return "The update file is too large."
            }
            connection.inputStream.use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_BYTES) {
                            DiagnosticLog.w(UpdateLog.TAG, "download refused after $total bytes")
                            partial.delete()
                            return "The update file is too large."
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            if (partial.length() < 4L) {
                partial.delete()
                DiagnosticLog.w(UpdateLog.TAG, "download was empty")
                return "The download was empty."
            }
            if (dest.exists() && !dest.delete()) {
                DiagnosticLog.w(UpdateLog.TAG, "could not replace ${dest.name}")
            }
            if (!partial.renameTo(dest)) {
                partial.copyTo(dest, overwrite = true)
                partial.delete()
            }
            return null
        } catch (error: UnknownHostException) {
            partial.delete()
            DiagnosticLog.w(UpdateLog.TAG, "download failed: offline")
            return "No network connection."
        } catch (error: SocketTimeoutException) {
            partial.delete()
            DiagnosticLog.w(UpdateLog.TAG, "download timed out")
            return "The download timed out."
        } catch (error: IOException) {
            partial.delete()
            DiagnosticLog.e(UpdateLog.TAG, "download failed", error)
            return "Couldn't download the update."
        } finally {
            connection.disconnect()
        }
    }

    private fun packageInfo(context: Context): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        } catch (_: Exception) {
            null
        }
    }
}
