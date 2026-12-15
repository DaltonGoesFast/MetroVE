package code.name.monkey.retromusic.service

import android.content.Context
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.util.PreferenceUtil
import java.text.DateFormat
import java.text.DateFormatSymbols
import java.util.Calendar

/**
 * Daily play window for an unattended player.
 * Stop earlier than start means playback continues past midnight.
 * Equal times mean the selected days play all day.
 */
object PlaybackSchedule {
    const val ALL_DAYS = 127

    const val PROBLEM_UNPLAYABLE = "unplayable"
    const val PROBLEM_STALLED = "stalled"
    const val PROBLEM_GAVE_UP = "gave_up"
    const val PROBLEM_WAITING_JACK = "waiting_jack"

    val isEnabled: Boolean
        get() = PreferenceUtil.playbackSchedule

    val startMinutes: Int
        get() = PreferenceUtil.playbackScheduleStartMinutes

    val stopMinutes: Int
        get() = PreferenceUtil.playbackScheduleStopMinutes

    val volumePercent: Int
        get() = PreferenceUtil.playbackScheduleVolumePercent

    val requireJack: Boolean
        get() = PreferenceUtil.playbackScheduleRequireJack

    val shuffleLibrary: Boolean
        get() = PreferenceUtil.playbackScheduleShuffleLibrary

    private val daysMask: Int
        get() = PreferenceUtil.playbackScheduleDays

    fun recordStart(now: Long = System.currentTimeMillis()) {
        PreferenceUtil.playbackScheduleLastStart = now
    }

    fun recordStop(now: Long = System.currentTimeMillis()) {
        PreferenceUtil.playbackScheduleLastStop = now
    }

    fun recordProblem(code: String, now: Long = System.currentTimeMillis()) {
        PreferenceUtil.playbackScheduleLastProblem = code
        PreferenceUtil.playbackScheduleLastProblemAt = now
    }

    fun shouldBePlaying(now: Long = System.currentTimeMillis()): Boolean {
        return isEnabled && isOpenAt(now)
    }

    fun isDayEnabled(dayOfWeek: Int, mask: Int = daysMask): Boolean {
        val bit = dayOfWeek - Calendar.SUNDAY
        if (bit !in 0..6) return false
        return mask and (1 shl bit) != 0
    }

    fun isOpenAt(now: Long): Boolean {
        val calendar = Calendar.getInstance().apply { timeInMillis = now }
        val day = calendar.get(Calendar.DAY_OF_WEEK)
        val minutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val start = startMinutes
        val stop = stopMinutes
        if (start == stop) {
            return isDayEnabled(day)
        }
        if (start < stop) {
            return isDayEnabled(day) && minutes >= start && minutes < stop
        }
        val yesterday = if (day == Calendar.SUNDAY) Calendar.SATURDAY else day - 1
        val late = minutes >= start && isDayEnabled(day)
        val early = minutes < stop && isDayEnabled(yesterday)
        return late || early
    }

    /**
     * Next time the window opens ([wantOpen] true) or closes (false), strictly after [now].
     */
    fun nextTransition(now: Long = System.currentTimeMillis(), wantOpen: Boolean): Long? {
        val points = intArrayOf(0, startMinutes, stopMinutes)
        var best: Long? = null
        for (offset in 0..8) {
            for (minutes in points) {
                val day = Calendar.getInstance().apply {
                    timeInMillis = now
                    add(Calendar.DAY_OF_YEAR, offset)
                    set(Calendar.HOUR_OF_DAY, minutes / 60)
                    set(Calendar.MINUTE, minutes % 60)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val at = day.timeInMillis
                if (at <= now) continue
                val open = isOpenAt(at)
                val before = isOpenAt(at - 1000L)
                val hit = if (wantOpen) open && !before else !open && before
                val current = best
                if (hit && (current == null || at < current)) {
                    best = at
                }
            }
        }
        return best
    }

    fun formatMinutes(minutes: Int): String {
        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, minutes / 60)
            set(Calendar.MINUTE, minutes % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return DateFormat.getTimeInstance(DateFormat.SHORT).format(calendar.time)
    }

    fun formatWhen(millis: Long): String {
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = millis }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        return if (sameDay) {
            DateFormat.getTimeInstance(DateFormat.SHORT).format(then.time)
        } else {
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(then.time)
        }
    }

    fun daysSummary(context: Context): String {
        val mask = daysMask
        if (mask == ALL_DAYS) {
            return context.getString(R.string.playback_schedule_every_day)
        }
        val symbols = DateFormatSymbols.getInstance().shortWeekdays
        val names = (Calendar.SUNDAY..Calendar.SATURDAY)
            .filter { isDayEnabled(it, mask) }
            .map { symbols[it] }
        if (names.isEmpty()) {
            return context.getString(R.string.playback_schedule_no_days)
        }
        return names.joinToString(", ")
    }

    fun stopSummary(context: Context): String {
        val start = startMinutes
        val stop = stopMinutes
        val time = formatMinutes(stop)
        return when {
            start == stop -> context.getString(R.string.pref_summary_playback_schedule_all_day)
            stop < start -> context.getString(R.string.pref_summary_playback_schedule_overnight, time)
            else -> time
        }
    }

    fun statusSummary(context: Context): String {
        val detailRes = when {
            shuffleLibrary && requireJack -> R.string.pref_summary_playback_schedule_shuffle
            shuffleLibrary -> R.string.pref_summary_playback_schedule_shuffle_any_output
            requireJack -> R.string.pref_summary_playback_schedule
            else -> R.string.pref_summary_playback_schedule_any_output
        }
        val detail = context.getString(detailRes, volumePercent)
        if (!isEnabled) return detail
        val now = System.currentTimeMillis()
        val headline = if (shouldBePlaying(now)) {
            val stop = nextTransition(now, wantOpen = false)
            if (stop == null) {
                context.getString(R.string.playback_schedule_status_always)
            } else {
                context.getString(R.string.playback_schedule_status_until, formatWhen(stop))
            }
        } else {
            val start = nextTransition(now, wantOpen = true)
            if (start == null) {
                context.getString(R.string.playback_schedule_status_no_upcoming)
            } else {
                context.getString(R.string.playback_schedule_status_next, formatWhen(start))
            }
        }
        return headline + "\n" + detail
    }

    fun healthSummary(context: Context): String {
        val startAt = PreferenceUtil.playbackScheduleLastStart
        val stopAt = PreferenceUtil.playbackScheduleLastStop
        val problem = PreferenceUtil.playbackScheduleLastProblem
        val problemAt = PreferenceUtil.playbackScheduleLastProblemAt
        if (startAt <= 0L && stopAt <= 0L && problem.isEmpty()) {
            return context.getString(R.string.playback_schedule_health_empty)
        }
        val lines = ArrayList<String>(3)
        if (startAt > 0L) {
            lines.add(
                context.getString(
                    R.string.playback_schedule_health_start,
                    formatWhen(startAt)
                )
            )
        }
        if (stopAt > 0L) {
            lines.add(
                context.getString(
                    R.string.playback_schedule_health_stop,
                    formatWhen(stopAt)
                )
            )
        }
        if (problem.isNotEmpty() && problemAt > 0L) {
            val label = when (problem) {
                PROBLEM_UNPLAYABLE ->
                    context.getString(R.string.playback_schedule_problem_unplayable)
                PROBLEM_STALLED ->
                    context.getString(R.string.playback_schedule_problem_stalled)
                PROBLEM_GAVE_UP ->
                    context.getString(R.string.playback_schedule_problem_gave_up)
                PROBLEM_WAITING_JACK ->
                    context.getString(R.string.playback_schedule_problem_waiting_jack)
                else -> problem
            }
            lines.add(
                context.getString(
                    R.string.playback_schedule_health_problem,
                    label,
                    formatWhen(problemAt)
                )
            )
        }
        return lines.joinToString("\n")
    }
}
