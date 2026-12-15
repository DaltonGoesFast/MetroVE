package code.name.monkey.retromusic.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import code.name.monkey.retromusic.util.PreferenceUtil

/**
 * Alarm entry point for the daily play window. Reschedules the next boundary
 * after each fire so each weekday keeps its own hours.
 */
class PlaybackScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!PlaybackSchedule.isEnabled) {
            PlaybackScheduleScheduler.cancel(context)
            return
        }
        when (intent?.action) {
            PlaybackScheduleScheduler.ACTION_PLAY -> {
                PlaybackScheduleScheduler.schedule(context)
                if (PlaybackSchedule.shouldBePlaying()) {
                    PreferenceUtil.playbackScheduleResume = true
                    PlaybackScheduleScheduler.startPlayback(
                        context,
                        freshSession = true,
                        reason = "alarm",
                    )
                }
            }

            PlaybackScheduleScheduler.ACTION_PAUSE -> {
                PlaybackScheduleScheduler.schedule(context)
                if (!PlaybackSchedule.shouldBePlaying()) {
                    PreferenceUtil.playbackScheduleResume = false
                    PlaybackScheduleScheduler.pausePlayback(context, reason = "alarm")
                }
            }
        }
    }
}
