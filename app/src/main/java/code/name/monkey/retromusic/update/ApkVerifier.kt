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
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import code.name.monkey.retromusic.util.DiagnosticLog
import java.io.File
import java.security.MessageDigest
import java.util.Locale

internal sealed class ApkCheck {
    data class Accepted(
        val packageName: String,
        val versionCode: Long,
        val versionName: String,
    ) : ApkCheck()

    data class Rejected(val reason: String) : ApkCheck()
}

/**
 * Refuses an APK unless it is this app, a higher versionCode, and signed with
 * the same certificate as the install that is running.
 */
internal object ApkVerifier {
    fun verify(context: Context, apk: File): ApkCheck {
        if (!apk.isFile || apk.length() < 4L) {
            return reject("The download is not a complete APK.")
        }
        if (!looksLikeZip(apk)) {
            return reject("The download is not an APK.")
        }
        val flags = signingFlags()
        val archive = readArchive(context.packageManager, apk, flags)
            ?: return reject("The download could not be read as an APK.")
        val installed = readInstalled(context.packageManager, context.packageName, flags)
            ?: return reject("The installed app could not be read.")

        val archivePackage = archive.packageName
        if (archivePackage != context.packageName) {
            return reject(
                "The download is for $archivePackage, not ${context.packageName}.",
            )
        }
        val archiveCode = versionCode(archive)
        val installedCode = versionCode(installed)
        if (archiveCode <= installedCode) {
            return reject(
                "The download versionCode $archiveCode is not higher than $installedCode.",
            )
        }
        val archiveCerts = certificateDigests(archive)
        val installedCerts = certificateDigests(installed)
        if (archiveCerts.isEmpty() || installedCerts.isEmpty()) {
            return reject("The signing certificate could not be read.")
        }
        if (archiveCerts != installedCerts) {
            DiagnosticLog.w(
                UpdateLog.TAG,
                "verify refused: certificate mismatch apk=$archiveCerts installed=$installedCerts",
            )
            return ApkCheck.Rejected(
                "The download is not signed with this app's certificate.",
            )
        }
        val versionName = archive.versionName ?: archiveCode.toString()
        DiagnosticLog.i(
            UpdateLog.TAG,
            "verify ok package=$archivePackage versionCode=$archiveCode " +
                "versionName=$versionName cert=${archiveCerts.first()}",
        )
        return ApkCheck.Accepted(archivePackage, archiveCode, versionName)
    }

    private fun reject(reason: String): ApkCheck.Rejected {
        DiagnosticLog.w(UpdateLog.TAG, "verify refused: $reason")
        return ApkCheck.Rejected(reason)
    }

    private fun signingFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or legacySignatureFlag()
        } else {
            legacySignatureFlag()
        }
    }

    @Suppress("DEPRECATION")
    private fun legacySignatureFlag(): Int = PackageManager.GET_SIGNATURES

    private fun readArchive(manager: PackageManager, apk: File, flags: Int): PackageInfo? {
        val path = apk.absolutePath
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageArchiveInfo(path, flags)
        } ?: return null
        info.applicationInfo?.apply {
            sourceDir = path
            publicSourceDir = path
        }
        return info
    }

    private fun readInstalled(manager: PackageManager, packageName: String, flags: Int): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                manager.getPackageInfo(packageName, flags)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun versionCode(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun certificateDigests(info: PackageInfo): Set<String> {
        return certificateBytes(info).map { sha256(it) }.toSet()
    }

    private fun certificateBytes(info: PackageInfo): List<ByteArray> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = info.signingInfo
            if (signing != null) {
                val current = if (signing.hasMultipleSigners()) {
                    signing.apkContentsSigners
                } else {
                    val contents = signing.apkContentsSigners
                    if (!contents.isNullOrEmpty()) {
                        contents
                    } else {
                        val history = signing.signingCertificateHistory
                        if (history.isNullOrEmpty()) null else arrayOf(history.last())
                    }
                }
                if (!current.isNullOrEmpty()) {
                    return current.map { it.toByteArray() }
                }
            }
        }
        return legacySignatures(info).map { it.toByteArray() }
    }

    @Suppress("DEPRECATION")
    private fun legacySignatures(info: PackageInfo): Array<Signature> {
        return info.signatures ?: emptyArray()
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            builder.append(String.format(Locale.US, "%02x", byte))
        }
        return builder.toString()
    }

    private fun looksLikeZip(file: File): Boolean {
        return try {
            file.inputStream().use { input ->
                val magic = ByteArray(4)
                input.read(magic) == 4 &&
                    magic[0] == 0x50.toByte() &&
                    magic[1] == 0x4B.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }
}
