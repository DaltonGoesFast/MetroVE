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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import code.name.monkey.retromusic.util.DiagnosticLog

/**
 * Logs a completed self-update. Schedule alarms are re-armed by
 * [code.name.monkey.retromusic.appwidgets.BootReceiver], which already receives
 * [Intent.ACTION_MY_PACKAGE_REPLACED] and calls
 * [code.name.monkey.retromusic.service.PlaybackScheduleScheduler.enforce].
 * This receiver does not start playback again.
 */
class UpdateReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        DiagnosticLog.i(
            UpdateLog.TAG,
            "package replaced; now running ${UpdateCoordinator.installedLabel(context)}",
        )
    }
}
