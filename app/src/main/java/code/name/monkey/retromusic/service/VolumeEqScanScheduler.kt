package code.name.monkey.retromusic.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.getSystemService
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.logD
import java.util.Calendar

/**
 * Wakes the device once a night so [VolumeEqScanService] can measure new songs
 * before store hours. Window is 1:00–5:00 local time.
 */
object VolumeEqScanScheduler {
    const val START_HOUR = 1
    const val END_HOUR = 5

    const val ACTION_OVERNIGHT = "code.name.monkey.retromusic.VOLUME_EQ_OVERNIGHT"
    const val ACTION_SCAN_NOW = "code.name.monkey.retromusic.VOLUME_EQ_SCAN_NOW"

    fun isEnabled(): Boolean {
        return PreferenceUtil.volumeEqualization && PreferenceUtil.volumeEqOvernightScan
    }

    fun isWithinOvernightWindow(now: Long = System.currentTimeMillis()): Boolean {
        val calendar = Calendar.getInstance().apply { timeInMillis = now }
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        return hour in START_HOUR until END_HOUR
    }

    fun millisUntilWindowEnd(now: Long = System.currentTimeMillis()): Long {
        val end = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, END_HOUR)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return (end.timeInMillis - now).coerceAtLeast(0L)
    }

    fun nextStartMillis(now: Long = System.currentTimeMillis()): Long {
        val next = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, START_HOUR)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return next.timeInMillis
    }

    fun update(context: Context) {
        if (isEnabled()) {
            schedule(context)
        } else {
            cancel(context)
        }
    }

    fun schedule(context: Context) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService<AlarmManager>() ?: return
        val triggerAt = nextStartMillis()
        val pending = overnightPendingIntent(app, PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                    // Exact wake is important for a store player that must be leveled by morning.
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAt,
                        pending
                    )
                }
                else -> alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
            logD("Volume EQ overnight scan scheduled for $triggerAt")
        } catch (_: SecurityException) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                } else {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
            try {
                alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } catch (_: Exception) {
            }
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService<AlarmManager>() ?: return
        val pending = overnightPendingIntent(app, PendingIntent.FLAG_NO_CREATE) ?: return
        alarmManager.cancel(pending)
        pending.cancel()
    }

    fun startScanNow(context: Context) {
        val intent = Intent(context, VolumeEqScanService::class.java).apply {
            action = ACTION_SCAN_NOW
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun startOvernight(context: Context) {
        if (!isEnabled()) return
        val intent = Intent(context, VolumeEqScanService::class.java).apply {
            action = ACTION_OVERNIGHT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    private fun overnightPendingIntent(context: Context, updateFlags: Int): PendingIntent? {
        val intent = Intent(context, VolumeEqScanReceiver::class.java).apply {
            action = ACTION_OVERNIGHT
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or updateFlags
        return if (updateFlags == PendingIntent.FLAG_NO_CREATE) {
            PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
        } else {
            PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
        }
    }

    private const val REQUEST_CODE = 7142
}
