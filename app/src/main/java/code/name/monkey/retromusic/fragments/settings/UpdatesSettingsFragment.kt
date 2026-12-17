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

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.update.UpdateCheck
import code.name.monkey.retromusic.update.UpdateCoordinator
import code.name.monkey.retromusic.update.UpdateInstall
import code.name.monkey.retromusic.update.UpdateInstaller
import code.name.monkey.retromusic.update.UpdateLog
import code.name.monkey.retromusic.util.DiagnosticLog

class UpdatesSettingsFragment : AbsSettingsFragment() {
    private var busy = false

    override fun invalidateSettings() {
        val check = findPreference<Preference>(UpdateCoordinator.PREF_CHECK) ?: return
        if (!busy) {
            check.summary = installedSummary()
        }
        check.setOnPreferenceClickListener {
            onCheckClicked(check)
            true
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_updates)
    }

    private fun onCheckClicked(preference: Preference) {
        if (busy || !isAdded) return
        setBusy(preference, true, getString(R.string.update_checking))
        val host = requireContext()
        UpdateCoordinator.checkAsync(host) { result ->
            if (!isAdded) return@checkAsync
            when (result) {
                is UpdateCheck.Failed -> {
                    setBusy(preference, false, installedSummary())
                    showMessage(R.string.update_failed_title, result.reason)
                }

                is UpdateCheck.Current -> {
                    val summary = getString(
                        R.string.pref_summary_update_versions,
                        result.installed.label(),
                        result.latest,
                    )
                    setBusy(preference, false, summary)
                    showMessage(
                        R.string.update_up_to_date_title,
                        getString(
                            R.string.update_up_to_date_message,
                            result.installed.label(),
                            result.latest,
                        ),
                    )
                }

                is UpdateCheck.Available -> {
                    val summary = getString(
                        R.string.pref_summary_update_versions,
                        result.installed.label(),
                        result.release.version,
                    )
                    setBusy(preference, false, summary)
                    confirmInstall(preference, result)
                }
            }
        }
    }

    private fun confirmInstall(preference: Preference, available: UpdateCheck.Available) {
        if (!isAdded) return
        val release = available.release
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.update_available_title)
            .setMessage(
                getString(
                    R.string.update_available_message,
                    available.installed.label(),
                    release.version,
                ),
            )
            .setPositiveButton(R.string.update_download_install) { _, _ ->
                if (isAdded) startInstall(preference, available)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startInstall(preference: Preference, available: UpdateCheck.Available) {
        if (!isAdded || busy) return
        val host = requireContext()
        if (!UpdateInstaller.canRequestInstall(host)) {
            DiagnosticLog.w(UpdateLog.TAG, "install blocked: unknown-apps permission is off")
            showPermissionDialog(UpdateInstaller.unknownAppsIntent(host))
            return
        }
        setBusy(
            preference,
            true,
            getString(R.string.update_downloading, available.release.version),
        )
        UpdateCoordinator.installAsync(host, available.release) { outcome ->
            if (!isAdded) return@installAsync
            when (outcome) {
                UpdateInstall.HandedOff -> {
                    setBusy(preference, false, getString(R.string.update_confirm_summary))
                    host.showToast(R.string.update_confirm_summary)
                }

                is UpdateInstall.OpenInstaller -> {
                    setBusy(preference, false, getString(R.string.update_confirm_summary))
                    try {
                        startActivity(outcome.intent)
                        DiagnosticLog.i(UpdateLog.TAG, "opened system installer")
                    } catch (error: Exception) {
                        DiagnosticLog.e(UpdateLog.TAG, "could not open system installer", error)
                        showMessage(
                            R.string.update_install_failed_title,
                            getString(R.string.update_install_failed_message),
                        )
                    }
                }

                is UpdateInstall.NeedsPermission -> {
                    setBusy(preference, false, installedSummary())
                    showPermissionDialog(outcome.intent)
                }

                is UpdateInstall.Failed -> {
                    setBusy(preference, false, installedSummary())
                    showMessage(R.string.update_install_failed_title, outcome.reason)
                }
            }
        }
    }

    private fun showPermissionDialog(settings: Intent) {
        if (!isAdded) return
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.update_permission_title)
            .setMessage(R.string.update_permission_message)
            .setPositiveButton(R.string.update_open_settings) { _, _ ->
                if (!isAdded) return@setPositiveButton
                try {
                    startActivity(settings)
                    DiagnosticLog.i(UpdateLog.TAG, "opened install-unknown-apps settings")
                } catch (error: Exception) {
                    DiagnosticLog.e(UpdateLog.TAG, "could not open install-unknown-apps settings", error)
                    requireContext().showToast(R.string.update_permission_failed)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showMessage(title: Int, message: String) {
        if (!isAdded) return
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun installedSummary(): String {
        return getString(
            R.string.pref_summary_update_installed,
            UpdateCoordinator.installedLabel(requireContext()),
        )
    }

    private fun setBusy(preference: Preference, running: Boolean, summary: String) {
        busy = running
        preference.isEnabled = !running
        preference.summary = summary
    }
}
