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
package code.name.monkey.retromusic.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.preference.PreferenceManager
import code.name.monkey.retromusic.DIAGNOSTICS_ENABLED
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * On-device diagnostic log for an unattended player. Writes are queued off the main
 * thread. Two files share about 1.5 MB; the older file is deleted when the current
 * one fills. Nothing is uploaded.
 */
object DiagnosticLog {
    private const val DIRECTORY = "diagnostics"
    private const val CURRENT = "log.txt"
    private const val PREVIOUS = "log.1.txt"
    private const val EXPORT = "metro-diagnostics.txt"
    private const val MAX_FILE_BYTES = 768 * 1024
    private const val MAX_STACK_LINES = 80

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "diagnostic-log").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timestamp = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat {
            return SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        }
    }

    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        val app = context.applicationContext
        appContext = app
        executor.execute {
            synchronized(lock) {
                try {
                    ensureHeader(app)
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Records crashes, then forwards to the handler that was already installed
     * (custom activity on crash). Does not replace that handler.
     */
    fun chainUncaughtHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is CrashBridge) return
        Thread.setDefaultUncaughtExceptionHandler(CrashBridge(previous))
    }

    fun i(tag: String, message: String, force: Boolean = false) {
        enqueue("I", tag, message, null, force)
    }

    fun w(tag: String, message: String) {
        enqueue("W", tag, message, null, force = false)
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        enqueue("E", tag, message, error, force = false)
    }

    fun exportCombined(context: Context, callback: (File?) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val file = try {
                synchronized(lock) { writeCombined(app) }
            } catch (_: Exception) {
                null
            }
            mainHandler.post { callback(file) }
        }
    }

    fun clear(context: Context, callback: () -> Unit = {}) {
        val app = context.applicationContext
        executor.execute {
            synchronized(lock) {
                try {
                    val dir = directory(app)
                    dir.listFiles()?.forEach { file -> file.delete() }
                    ensureHeader(app)
                    append(
                        app,
                        formatLine("I", "Diagnostics", "log cleared", null),
                        sync = true,
                    )
                } catch (_: Exception) {
                }
            }
            mainHandler.post(callback)
        }
    }

    private fun enqueue(
        level: String,
        tag: String,
        message: String,
        error: Throwable?,
        force: Boolean,
    ) {
        val context = appContext ?: return
        if (!force && !isEnabled(context)) return
        val line = formatLine(level, tag, message, error)
        executor.execute {
            synchronized(lock) {
                try {
                    append(context, line, sync = false)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun recordUncaught(thread: Thread, error: Throwable) {
        val context = appContext ?: return
        val allow = try {
            isEnabled(context)
        } catch (_: Exception) {
            true
        }
        if (!allow) return
        synchronized(lock) {
            try {
                append(
                    context,
                    formatLine(
                        "E",
                        "Crash",
                        "uncaught on ${thread.name}: ${error.javaClass.name}: ${error.message}",
                        error,
                    ),
                    sync = true,
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun isEnabled(context: Context): Boolean {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(DIAGNOSTICS_ENABLED, true)
    }

    private fun ensureHeader(context: Context) {
        val current = File(directory(context), CURRENT)
        if (current.exists() && current.length() > 0L) return
        current.parentFile?.mkdirs()
        current.writeText(header(context))
    }

    private fun append(context: Context, line: String, sync: Boolean) {
        val dir = directory(context)
        if (!dir.exists()) dir.mkdirs()
        val current = File(dir, CURRENT)
        if (!current.exists() || current.length() == 0L) {
            current.writeText(header(context))
        }
        val payload = line.toByteArray(Charsets.UTF_8)
        if (current.length() > 0L &&
            payload.size < MAX_FILE_BYTES &&
            current.length() + payload.size > MAX_FILE_BYTES
        ) {
            val previous = File(dir, PREVIOUS)
            if (previous.exists()) previous.delete()
            if (!current.renameTo(previous)) {
                previous.writeBytes(current.readBytes())
                current.delete()
            }
            current.writeText(header(context))
        }
        FileOutputStream(current, true).use { out ->
            out.write(payload)
            out.flush()
            if (sync) {
                try {
                    out.fd.sync()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun writeCombined(context: Context): File {
        val dir = directory(context)
        val export = File(dir, EXPORT)
        val previous = File(dir, PREVIOUS)
        val current = File(dir, CURRENT)
        export.parentFile?.mkdirs()
        export.bufferedWriter().use { out ->
            if (previous.exists()) previous.bufferedReader().use { it.copyTo(out) }
            if (current.exists()) current.bufferedReader().use { it.copyTo(out) }
            if (!previous.exists() && !current.exists()) {
                out.write(header(context))
                out.write("(no events recorded)\n")
            }
        }
        return export
    }

    private fun directory(context: Context): File {
        return File(context.filesDir, DIRECTORY)
    }

    private fun header(context: Context): String {
        val version = try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName} ($code)"
        } catch (_: Exception) {
            "unknown"
        }
        return buildString {
            appendLine("==== MetroVE diagnostic log ====")
            appendLine("App: $version")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("====")
        }
    }

    private fun formatLine(
        level: String,
        tag: String,
        message: String,
        error: Throwable?,
    ): String {
        val stamp = timestamp.get()!!.format(Date())
        val text = message.replace('\n', ' ').replace('\r', ' ')
        val builder = StringBuilder()
        builder.append(stamp).append(' ').append(level).append(' ').append(tag)
            .append(' ').append(text).append('\n')
        if (error != null) {
            val writer = StringWriter()
            error.printStackTrace(PrintWriter(writer))
            writer.toString().lineSequence().take(MAX_STACK_LINES).forEach { stackLine ->
                builder.append(stamp).append(' ').append(level).append(' ').append(tag)
                    .append(" | ").append(stackLine).append('\n')
            }
        }
        return builder.toString()
    }

    private class CrashBridge(
        private val next: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            recordUncaught(thread, throwable)
            if (next != null) {
                next.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }
}
