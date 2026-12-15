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
package code.name.monkey.retromusic.fragments.settings

import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.preference.Preference
import code.name.monkey.retromusic.DIAGNOSTICS_CLEAR
import code.name.monkey.retromusic.DIAGNOSTICS_ENABLED
import code.name.monkey.retromusic.DIAGNOSTICS_SHARE
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.util.DiagnosticLog
import java.io.File

class DiagnosticsSettingsFragment : AbsSettingsFragment() {
    override fun invalidateSettings() {
        findPreference<Preference>(DIAGNOSTICS_ENABLED)?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            DiagnosticLog.i(
                "Diagnostics",
                if (enabled) "logging enabled" else "logging disabled",
                force = true,
            )
            true
        }
        findPreference<Preference>(DIAGNOSTICS_SHARE)?.setOnPreferenceClickListener {
            val host = requireContext()
            DiagnosticLog.exportCombined(host) { file ->
                if (!isAdded) return@exportCombined
                if (file == null) {
                    host.showToast(R.string.diagnostics_share_failed)
                } else {
                    share(file)
                }
            }
            true
        }
        findPreference<Preference>(DIAGNOSTICS_CLEAR)?.setOnPreferenceClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.diagnostics_clear_title)
                .setMessage(R.string.diagnostics_clear_message)
                .setPositiveButton(R.string.action_delete) { _, _ ->
                    val host = requireContext()
                    DiagnosticLog.clear(host) {
                        if (isAdded) host.showToast(R.string.diagnostics_cleared)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_diagnostics)
    }

    private fun share(file: File) {
        val context = requireContext()
        val uri = FileProvider.getUriForFile(context, context.packageName, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.diagnostics_share_subject))
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, getString(R.string.pref_title_diagnostics_share)))
    }
}
