package code.name.monkey.retromusic.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.getSystemService
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.activities.MainActivity
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.repository.RealSongRepository
import code.name.monkey.retromusic.util.PreferenceUtil
import code.name.monkey.retromusic.util.logD
import code.name.monkey.retromusic.util.logE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Walks the local library and caches loudness for songs that are still missing it.
 * Overnight runs stop at 5 AM so the player is ready for store hours.
 */
class VolumeEqScanService : Service() {
    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(serviceJob + Dispatchers.IO)
    private var scanJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val powerManager = getSystemService<PowerManager>()
        wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Metro:VolumeEqScan"
        )?.apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val force = intent?.action == VolumeEqScanScheduler.ACTION_SCAN_NOW
        if (!PreferenceUtil.volumeEqualization) {
            stopSelfSafely()
            return START_NOT_STICKY
        }
        if (!force && !VolumeEqScanScheduler.isEnabled()) {
            stopSelfSafely()
            return START_NOT_STICKY
        }
        if (!force && !VolumeEqScanScheduler.isWithinOvernightWindow()) {
            VolumeEqScanScheduler.schedule(this)
            stopSelfSafely()
            return START_NOT_STICKY
        }

        startForegroundWith(buildNotification(0, 0, getString(R.string.volume_eq_scan_starting)))
        if (scanJob?.isActive == true) {
            return START_NOT_STICKY
        }
        scanJob = scope.launch {
            val held = try {
                wakeLock?.acquire(6 * 60 * 60 * 1000L)
                true
            } catch (_: Exception) {
                false
            }
            try {
                runScan(force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logE("Volume EQ scan failed: ${e.message}")
            } finally {
                if (held) {
                    try {
                        wakeLock?.release()
                    } catch (_: Exception) {
                    }
                }
                if (!force) {
                    VolumeEqScanScheduler.schedule(this@VolumeEqScanService)
                }
                stopSelfSafely()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scanJob?.cancel()
        scope.cancel()
        try {
            wakeLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private suspend fun runScan(force: Boolean) {
        VolumeEqualizer.ensureCache(this)
        val songs = RealSongRepository(this).songs()
            .filter { it.id > 0 }
        if (songs.isEmpty()) {
            updateNotification(0, 0, getString(R.string.volume_eq_scan_empty))
            delay(1500)
            return
        }

        val pending = songs.filterNot { VolumeEqualizer.isCached(it) }
        if (pending.isEmpty()) {
            val (cached, total) = VolumeEqualizer.coverage(songs)
            updateNotification(
                cached,
                total,
                getString(R.string.volume_eq_scan_complete, cached, total)
            )
            delay(1500)
            return
        }

        var done = songs.size - pending.size
        val total = songs.size
        var measured = 0
        updateNotification(
            done,
            total,
            getString(R.string.volume_eq_scan_progress, done, total)
        )

        for (song in pending) {
            if (!scope.isActive) break
            if (!force && !VolumeEqScanScheduler.isWithinOvernightWindow()) {
                logD("Volume EQ overnight window ended after $measured new measurements")
                break
            }
            // Prefer playback: wait briefly if the store player is already running.
            var waited = 0
            while (MusicPlayerRemote.isPlaying && waited < 30) {
                if (!force && !VolumeEqScanScheduler.isWithinOvernightWindow()) break
                delay(2000)
                waited++
            }
            if (MusicPlayerRemote.isPlaying && !force) {
                logD("Volume EQ scan paused because music is playing")
                break
            }

            val wrote = try {
                VolumeEqualizer.ensureMeasured(this, song)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logE("Volume EQ measure ${song.title}: ${e.message}")
                false
            }
            if (wrote) measured++
            done++
            if (done == total || done % 3 == 0 || wrote) {
                updateNotification(
                    done,
                    total,
                    getString(R.string.volume_eq_scan_progress, done, total)
                )
            }
            // Keep thermal / IO load modest on cheap store tablets.
            delay(150)
        }

        val (cached, libraryTotal) = VolumeEqualizer.coverage(songs)
        updateNotification(
            cached,
            libraryTotal,
            getString(R.string.volume_eq_scan_complete, cached, libraryTotal)
        )
        PreferenceUtil.volumeEqLastScanAt = System.currentTimeMillis()
        PreferenceUtil.volumeEqLastScanMeasured = measured
        delay(2000)
    }

    private fun startForegroundWith(notification: Notification) {
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun stopSelfSafely() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateNotification(done: Int, total: Int, text: String) {
        val manager = getSystemService<NotificationManager>() ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(done, total, text))
    }

    private fun buildNotification(done: Int, total: Int, text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.volume_eq_scan_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (total > 0) {
            builder.setProgress(total, done.coerceAtMost(total), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService<NotificationManager>() ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.volume_eq_scan_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.volume_eq_scan_channel_description)
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "volume_eq_scan"
        private const val NOTIFICATION_ID = 7143
    }
}
