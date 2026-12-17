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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import code.name.monkey.retromusic.util.DiagnosticLog
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

internal data class GithubRelease(
    val tag: String,
    val version: String,
    val assetName: String,
    val downloadUrl: String,
    val size: Long,
)

internal sealed class ReleaseFetch {
    data class Found(val release: GithubRelease) : ReleaseFetch()
    data class Unavailable(val reason: String) : ReleaseFetch()
}

/**
 * Unauthenticated read of the latest GitHub release. Failures (offline, rate
 * limit, unexpected payload) become a reason string and a diagnostics line.
 */
internal object GithubReleaseClient {
    const val LATEST_URL =
        "https://api.github.com/repos/DaltonGoesFast/MetroVE/releases/latest"

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 20_000

    fun fetchLatest(context: Context): ReleaseFetch {
        if (!isOnline(context)) {
            DiagnosticLog.w(UpdateLog.TAG, "check skipped: no network")
            return ReleaseFetch.Unavailable("No network connection.")
        }
        val connection = open(LATEST_URL, context) ?: run {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: could not open GitHub")
            return ReleaseFetch.Unavailable("Couldn't reach GitHub.")
        }
        return try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                parseLatest(body)
            } else {
                ReleaseFetch.Unavailable(httpFailure(connection, code, errorSnippet(connection)))
            }
        } catch (error: UnknownHostException) {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: offline (${error.message})")
            ReleaseFetch.Unavailable("No network connection.")
        } catch (error: SocketTimeoutException) {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: timed out")
            ReleaseFetch.Unavailable("GitHub took too long to answer.")
        } catch (error: IOException) {
            DiagnosticLog.e(UpdateLog.TAG, "check failed", error)
            ReleaseFetch.Unavailable("Couldn't reach GitHub.")
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseLatest(body: String): ReleaseFetch {
        val json = try {
            JSONObject(body)
        } catch (error: Exception) {
            DiagnosticLog.e(UpdateLog.TAG, "check failed: release JSON", error)
            return ReleaseFetch.Unavailable("Couldn't read the GitHub release.")
        }
        val tag = json.optString("tag_name").trim()
        val version = VersionNames.core(tag)
        if (tag.isEmpty() || version == null) {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: tag '$tag' is not a version")
            return ReleaseFetch.Unavailable("The latest release tag is not a version.")
        }
        val assets = json.optJSONArray("assets")
        if (assets == null) {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: release $tag has no assets")
            return ReleaseFetch.Unavailable("The latest release has no MetroVE APK.")
        }
        var exactName: String? = null
        var exactUrl: String? = null
        var exactSize = -1L
        var fallbackName: String? = null
        var fallbackUrl: String? = null
        var fallbackSize = -1L
        val wanted = "MetroVE-$version.apk"
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (name.isEmpty() || url.isEmpty()) continue
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (!name.startsWith("MetroVE-")) continue
            val size = asset.optLong("size", -1L)
            if (name == wanted && exactUrl == null) {
                exactName = name
                exactUrl = url
                exactSize = size
            } else if (fallbackUrl == null) {
                fallbackName = name
                fallbackUrl = url
                fallbackSize = size
            }
        }
        val name = exactName ?: fallbackName
        val url = exactUrl ?: fallbackUrl
        val size = if (exactUrl != null) exactSize else fallbackSize
        if (name == null || url == null) {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: release $tag has no MetroVE-*.apk")
            return ReleaseFetch.Unavailable("The latest release has no MetroVE APK.")
        }
        if (exactUrl == null) {
            DiagnosticLog.i(UpdateLog.TAG, "release $tag using asset $name")
        }
        if (!url.startsWith("https://")) {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: asset URL is not https")
            return ReleaseFetch.Unavailable("The release APK link is not secure.")
        }
        return ReleaseFetch.Found(
            GithubRelease(
                tag = tag,
                version = version,
                assetName = name,
                downloadUrl = url,
                size = size,
            )
        )
    }

    private fun httpFailure(connection: HttpURLConnection, code: Int, snippet: String): String {
        val remaining = connection.getHeaderField("X-RateLimit-Remaining")
        val reset = connection.getHeaderField("X-RateLimit-Reset")
        val retryAfter = connection.getHeaderField("Retry-After")
        val limited = code == 403 || code == 429
        val mentionsLimit = snippet.contains("rate limit", ignoreCase = true)
        if (limited && (mentionsLimit || remaining == "0" || !retryAfter.isNullOrEmpty())) {
            DiagnosticLog.w(
                UpdateLog.TAG,
                "check rate limited HTTP $code remaining=${remaining ?: "?"} " +
                    "reset=${reset ?: "?"} retry=${retryAfter ?: "-"} $snippet",
            )
            return "GitHub rate limit reached. Try again later."
        }
        if (code == HttpURLConnection.HTTP_NOT_FOUND) {
            DiagnosticLog.w(UpdateLog.TAG, "check failed: no release (HTTP 404)")
            return "No GitHub release was found."
        }
        DiagnosticLog.w(UpdateLog.TAG, "check failed: HTTP $code $snippet")
        return "GitHub returned HTTP $code."
    }

    private fun errorSnippet(connection: HttpURLConnection): String {
        return try {
            connection.errorStream?.bufferedReader()?.use { it.readText() }
                ?.replace('\n', ' ')
                ?.replace('\r', ' ')
                ?.take(180)
                ?.trim()
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun open(url: String, context: Context): HttpURLConnection? {
        return try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", userAgent(context))
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
        } catch (error: IOException) {
            DiagnosticLog.e(UpdateLog.TAG, "check failed", error)
            null
        }
    }

    fun userAgent(context: Context): String {
        val version = VersionNames.core(installedVersionName(context)) ?: "unknown"
        return "MetroVE/$version"
    }

    private fun installedVersionName(context: Context): String? {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName
        } catch (_: Exception) {
            null
        }
    }

    private fun isOnline(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        @Suppress("DEPRECATION")
        return manager.activeNetworkInfo?.isConnected == true
    }
}
