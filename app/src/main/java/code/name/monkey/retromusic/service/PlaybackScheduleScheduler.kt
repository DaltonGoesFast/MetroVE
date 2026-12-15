package code.name.monkey.retromusic.service

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import code.name.monkey.retromusic.util.DiagnosticLog
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.logD
import code.name.monkey.retromusic.util.logE

/**
 * Exact alarms for the daily play window. Each alarm is one-shot and is
 * replaced with the following day's boundary after it fires.
 */
object PlaybackScheduleScheduler {
    const val ACTION_PLAY = "code.name.monkey.retromusic.PLAYBACK_SCHEDULE_PLAY"
    const val ACTION_PAUSE = "code.name.monkey.retromusic.PLAYBACK_SCHEDULE_PAUSE"

    fun update(context: Context) {
        enforce(context, applyNow = false, reason = "restore after process start")
    }

    /**
     * @param applyNow when true, start immediately if the window is open and
     * pause if it is closed. Used for the settings switch, boot, and clock changes.
     * When false, only resume playback that was already supposed to be running.
     */
    fun enforce(context: Context, applyNow: Boolean, reason: String = "schedule") {
        if (!PlaybackSchedule.isEnabled) {
            val resume = PreferenceUtil.playbackScheduleResume
            cancel(context)
            PreferenceUtil.playbackScheduleResume = false
            if (applyNow || resume || reason.contains("toggled") || reason.contains("hours")) {
                DiagnosticLog.i("Schedule", "schedule off ($reason); alarms cancelled")
            }
            return
        }
        schedule(context)
        if (PlaybackSchedule.shouldBePlaying()) {
            if (applyNow || PreferenceUtil.playbackScheduleResume) {
                // A window that was already running keeps its queue. Opening the
                // window (or enabling the schedule while it is open) is a new session.
                val freshSession = applyNow && !PreferenceUtil.playbackScheduleResume
                PreferenceUtil.playbackScheduleResume = true
                startPlayback(context, freshSession, reason)
            }
        } else if (applyNow || PreferenceUtil.playbackScheduleResume) {
            pausePlayback(context, reason)
            PreferenceUtil.playbackScheduleResume = false
        }
    }

    fun schedule(context: Context) {
        val now = System.currentTimeMillis()
        scheduleOne(
            context,
            ACTION_PLAY,
            REQUEST_PLAY,
            PlaybackSchedule.nextTransition(now, wantOpen = true)
        )
        scheduleOne(
            context,
            ACTION_PAUSE,
            REQUEST_PAUSE,
            PlaybackSchedule.nextTransition(now, wantOpen = false)
        )
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService<AlarmManager>() ?: return
        cancelOne(alarmManager, app, ACTION_PLAY, REQUEST_PLAY)
        cancelOne(alarmManager, app, ACTION_PAUSE, REQUEST_PAUSE)
    }

    fun startPlayback(
        context: Context,
        freshSession: Boolean = false,
        reason: String = "schedule",
    ) {
        val app = context.applicationContext
        try {
            val handoff = app.getSystemService<PowerManager>()
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "metrove:playback_schedule")
            handoff?.setReferenceCounted(false)
            handoff?.acquire(60_000L)
            handoffLock = handoff
        } catch (e: Exception) {
            logE(e)
        }
        val intent = Intent(app, MusicService::class.java).apply {
            action = MusicService.ACTION_SCHEDULE_PLAY
            putExtra(MusicService.EXTRA_SCHEDULE_FRESH_SESSION, freshSession)
            putExtra(MusicService.EXTRA_SCHEDULE_REASON, reason)
        }
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: Exception) {
            DiagnosticLog.e("Schedule", "could not start playback service ($reason)", e)
            logE(e)
        }
    }

    fun pausePlayback(context: Context, reason: String = "schedule window ended") {
        DiagnosticLog.i("Schedule", "session stop ($reason)")
        val app = context.applicationContext
        app.sendBroadcast(
            Intent(MusicService.ACTION_SCHEDULE_PAUSE)
                .setPackage(app.packageName)
                .putExtra(MusicService.EXTRA_SCHEDULE_REASON, reason)
        )
    }

    fun promptReliability(activity: Activity) {
        val powerManager = activity.getSystemService<PowerManager>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            powerManager != null &&
            !powerManager.isIgnoringBatteryOptimizations(activity.packageName)
        ) {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                )
                return
            } catch (e: Exception) {
                logE(e)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = activity.getSystemService<AlarmManager>() ?: return
            if (!alarmManager.canScheduleExactAlarms()) {
                try {
                    activity.startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.parse("package:${activity.packageName}")
                        }
                    )
                } catch (e: Exception) {
                    logE(e)
                }
            }
        }
    }

    private fun scheduleOne(context: Context, action: String, requestCode: Int, triggerAt: Long?) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService<AlarmManager>() ?: return
        val pending = pendingIntent(app, action, requestCode, PendingIntent.FLAG_UPDATE_CURRENT)
            ?: return
        if (triggerAt == null) {
            alarmManager.cancel(pending)
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
            logD("Playback schedule $action at $triggerAt")
        } catch (_: SecurityException) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                } else {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }
            } catch (e: Exception) {
                logE(e)
            }
        } catch (e: Exception) {
            logE(e)
        }
    }

    private fun cancelOne(
        alarmManager: AlarmManager,
        context: Context,
        action: String,
        requestCode: Int,
    ) {
        val pending = pendingIntent(context, action, requestCode, PendingIntent.FLAG_NO_CREATE)
            ?: return
        alarmManager.cancel(pending)
        pending.cancel()
    }

    private fun pendingIntent(
        context: Context,
        action: String,
        requestCode: Int,
        updateFlags: Int,
    ): PendingIntent? {
        val intent = Intent(context, PlaybackScheduleReceiver::class.java).apply {
            this.action = action
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or updateFlags
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    private const val REQUEST_PLAY = 8140
    private const val REQUEST_PAUSE = 8141

    private var handoffLock: PowerManager.WakeLock? = null
}
