/*
 * Copyright (c) 2020 Hemanth Savarla.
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
 *
 */
package code.name.monkey.retromusic.fragments.settings

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.media.audiofx.AudioEffect
import android.os.Bundle
import android.text.format.DateFormat
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.preference.Preference
import code.name.monkey.appthemehelper.util.VersionUtils
import code.name.monkey.retromusic.BLUETOOTH_PLAYBACK
import code.name.monkey.retromusic.EQUALIZER
import code.name.monkey.retromusic.PLAYBACK_SCHEDULE
import code.name.monkey.retromusic.PLAYBACK_SCHEDULE_HEALTH
import code.name.monkey.retromusic.PLAYBACK_SCHEDULE_REQUIRE_JACK
import code.name.monkey.retromusic.PLAYBACK_SCHEDULE_SHUFFLE_LIBRARY
import code.name.monkey.retromusic.PLAYBACK_SCHEDULE_VOLUME
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.VOLUME_EQUALIZATION
import code.name.monkey.retromusic.VOLUME_EQ_OVERNIGHT_SCAN
import code.name.monkey.retromusic.VOLUME_EQ_SCAN_NOW
import code.name.monkey.retromusic.activities.base.AbsBaseActivity.Companion.BLUETOOTH_PERMISSION_REQUEST
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.service.PlaybackSchedule
import code.name.monkey.retromusic.service.PlaybackScheduleScheduler
import code.name.monkey.retromusic.service.VolumeEqScanScheduler
import code.name.monkey.retromusic.util.NavigationUtil
import code.name.monkey.retromusic.service.PlaybackSchedule.DayWindow
import code.name.monkey.retromusic.util.PreferenceUtil
import java.text.DateFormat as JavaDateFormat
import java.util.Date

/**
 * @author Hemanth S (h4h13).
 */

class AudioSettings : AbsSettingsFragment() {
    override fun invalidateSettings() {
        val eqPreference: Preference? = findPreference(EQUALIZER)
        if (!hasEqualizer()) {
            eqPreference?.isEnabled = false
            eqPreference?.summary = resources.getString(R.string.no_equalizer)
        } else {
            eqPreference?.isEnabled = true
        }
        eqPreference?.setOnPreferenceClickListener {
            NavigationUtil.openEqualizer(requireActivity())
            true
        }
        val bluetoothPreference: Preference? = findPreference(BLUETOOTH_PLAYBACK)
        if (VersionUtils.hasS()) {
            bluetoothPreference?.setOnPreferenceChangeListener { _, newValue ->
                if (newValue as Boolean) {
                    if (ActivityCompat.checkSelfPermission(
                            requireContext(),
                            BLUETOOTH_CONNECT
                        ) != PERMISSION_GRANTED
                    ) {
                        ActivityCompat.requestPermissions(
                            requireActivity(), arrayOf(
                                BLUETOOTH_CONNECT
                            ), BLUETOOTH_PERMISSION_REQUEST
                        )
                    }
                }
                return@setOnPreferenceChangeListener true
            }
        }

        findPreference<Preference>(VOLUME_EQUALIZATION)?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue as Boolean) {
                VolumeEqScanScheduler.update(requireContext())
            } else {
                VolumeEqScanScheduler.cancel(requireContext())
            }
            true
        }
        findPreference<Preference>(VOLUME_EQ_OVERNIGHT_SCAN)?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue as Boolean && PreferenceUtil.volumeEqualization) {
                VolumeEqScanScheduler.schedule(requireContext())
            } else {
                VolumeEqScanScheduler.cancel(requireContext())
            }
            true
        }
        val scanNow: Preference? = findPreference(VOLUME_EQ_SCAN_NOW)
        updateScanNowSummary(scanNow)
        scanNow?.setOnPreferenceClickListener {
            VolumeEqScanScheduler.startScanNow(requireContext())
            requireContext().showToast(R.string.volume_eq_scan_started)
            true
        }

        findPreference<Preference>(PLAYBACK_SCHEDULE)?.setOnPreferenceChangeListener { _, newValue ->
            listView.post {
                if (!isAdded) return@post
                val enabled = newValue as Boolean
                if (enabled) {
                    PlaybackScheduleScheduler.promptReliability(requireActivity())
                }
                PlaybackScheduleScheduler.enforce(
                    requireContext(),
                    applyNow = enabled,
                    reason = if (enabled) "schedule toggled on" else "schedule toggled off",
                )
                refreshPlaybackSchedule()
            }
            true
        }
        PlaybackSchedule.DAY_ORDER.forEach { day ->
            findPreference<Preference>(PlaybackSchedule.dayPreferenceKey(day))
                ?.setOnPreferenceClickListener {
                    showDayScheduleDialog(day)
                    true
                }
        }
        findPreference<Preference>(PLAYBACK_SCHEDULE_VOLUME)?.setOnPreferenceChangeListener { _, _ ->
            listView.post {
                if (!isAdded) return@post
                refreshPlaybackSchedule()
            }
            true
        }
        findPreference<Preference>(PLAYBACK_SCHEDULE_SHUFFLE_LIBRARY)?.setOnPreferenceChangeListener { _, _ ->
            listView.post {
                if (!isAdded) return@post
                refreshPlaybackSchedule()
            }
            true
        }
        findPreference<Preference>(PLAYBACK_SCHEDULE_REQUIRE_JACK)?.setOnPreferenceChangeListener { _, _ ->
            listView.post {
                if (!isAdded) return@post
                refreshPlaybackSchedule()
                if (PlaybackSchedule.shouldBePlaying() && PreferenceUtil.playbackScheduleResume) {
                    PlaybackScheduleScheduler.enforce(
                        requireContext(),
                        applyNow = false,
                        reason = "jack requirement changed",
                    )
                }
            }
            true
        }
        refreshPlaybackSchedule()
    }

    private fun enforceScheduleAfterEdit(wasOpen: Boolean) {
        val nowOpen = PlaybackSchedule.shouldBePlaying()
        PlaybackScheduleScheduler.enforce(
            requireContext(),
            applyNow = wasOpen != nowOpen,
            reason = "schedule hours changed",
        )
        refreshPlaybackSchedule()
    }

    private fun refreshPlaybackSchedule() {
        val context = requireContext()
        findPreference<Preference>(PLAYBACK_SCHEDULE)?.summary =
            PlaybackSchedule.statusSummary(context)
        PlaybackSchedule.DAY_ORDER.forEach { day ->
            findPreference<Preference>(PlaybackSchedule.dayPreferenceKey(day))?.apply {
                title = PlaybackSchedule.dayName(day)
                summary = PlaybackSchedule.daySummary(context, day)
            }
        }
        findPreference<Preference>(PLAYBACK_SCHEDULE_HEALTH)?.summary =
            PlaybackSchedule.healthSummary(context)
    }

    private fun showDayScheduleDialog(dayOfWeek: Int) {
        val labels = arrayOf(
            getString(R.string.playback_schedule_set_hours),
            getString(R.string.playback_schedule_closed),
            getString(R.string.playback_schedule_all_day),
        )
        val current = PlaybackSchedule.windowFor(dayOfWeek)
        val selected = when {
            current == null -> 1
            current.startMinutes == current.stopMinutes -> 2
            else -> 0
        }
        AlertDialog.Builder(requireContext())
            .setTitle(PlaybackSchedule.dayName(dayOfWeek))
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> pickDayHours(dayOfWeek)
                    1 -> saveDayWindow(dayOfWeek, null)
                    2 -> saveDayWindow(dayOfWeek, DayWindow(0, 0))
                }
            }
            .show()
    }

    private fun pickDayHours(dayOfWeek: Int) {
        val current = PlaybackSchedule.windowFor(dayOfWeek)
        val startSeed: Int
        val stopSeed: Int
        if (current != null && current.startMinutes != current.stopMinutes) {
            startSeed = current.startMinutes
            stopSeed = current.stopMinutes
        } else {
            startSeed = 10 * 60
            stopSeed = 18 * 60
        }
        showScheduleTimePicker(R.string.pref_title_playback_schedule_start, startSeed) { start ->
            showScheduleTimePicker(R.string.pref_title_playback_schedule_stop, stopSeed) { stop ->
                saveDayWindow(dayOfWeek, DayWindow(start, stop))
            }
        }
    }

    private fun saveDayWindow(dayOfWeek: Int, window: DayWindow?) {
        val wasOpen = PlaybackSchedule.shouldBePlaying()
        PlaybackSchedule.setWindow(dayOfWeek, window)
        enforceScheduleAfterEdit(wasOpen)
    }

    private fun showScheduleTimePicker(titleRes: Int, currentMinutes: Int, onPicked: (Int) -> Unit) {
        TimePickerDialog(
            requireContext(),
            { _, hour, minute -> onPicked(hour * 60 + minute) },
            currentMinutes / 60,
            currentMinutes % 60,
            DateFormat.is24HourFormat(requireContext())
        ).apply {
            setOnShowListener { setTitle(titleRes) }
        }.show()
    }

    private fun updateScanNowSummary(preference: Preference?) {
        if (preference == null) return
        val lastAt = PreferenceUtil.volumeEqLastScanAt
        preference.summary = if (lastAt <= 0L) {
            getString(R.string.volume_eq_scan_never)
        } else {
            val whenText = JavaDateFormat.getDateTimeInstance(JavaDateFormat.MEDIUM, JavaDateFormat.SHORT)
                .format(Date(lastAt))
            getString(
                R.string.volume_eq_scan_last,
                whenText,
                PreferenceUtil.volumeEqLastScanMeasured
            )
        }
    }

    private fun hasEqualizer(): Boolean {
        val effects = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)

        val pm = requireActivity().packageManager
        val ri = pm.resolveActivity(effects, 0)
        return ri != null
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_audio)
    }
}
