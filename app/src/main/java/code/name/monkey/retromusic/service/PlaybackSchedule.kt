package code.name.monkey.retromusic.service

import android.content.Context
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.util.PreferenceUtil
import java.text.DateFormat
import java.text.DateFormatSymbols
import java.util.Calendar

/**
 * Per-day play windows for an unattended player.
 * A missing day is closed. Equal start and stop means that day plays all day.
 * Stop earlier than start means playback continues past midnight.
 */
object PlaybackSchedule {
    const val PROBLEM_UNPLAYABLE = "unplayable"
    const val PROBLEM_STALLED = "stalled"
    const val PROBLEM_GAVE_UP = "gave_up"
    const val PROBLEM_WAITING_JACK = "waiting_jack"

    private const val LAST_MINUTE = 24 * 60 - 1

    /** Monday through Sunday, matching the settings rows. Index 0 in storage is Sunday. */
    val DAY_ORDER = intArrayOf(
        Calendar.MONDAY,
        Calendar.TUESDAY,
        Calendar.WEDNESDAY,
        Calendar.THURSDAY,
        Calendar.FRIDAY,
        Calendar.SATURDAY,
        Calendar.SUNDAY,
    )

    data class DayWindow(val startMinutes: Int, val stopMinutes: Int)

    val isEnabled: Boolean
        get() = PreferenceUtil.playbackSchedule

    val volumePercent: Int
        get() = PreferenceUtil.playbackScheduleVolumePercent

    val requireJack: Boolean
        get() = PreferenceUtil.playbackScheduleRequireJack

    val shuffleLibrary: Boolean
        get() = PreferenceUtil.playbackScheduleShuffleLibrary

    fun dayPreferenceKey(dayOfWeek: Int): String {
        return "playback_schedule_day_${dayOfWeek - Calendar.SUNDAY}"
    }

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

    fun windowFor(dayOfWeek: Int): DayWindow? = windowFor(dayOfWeek, windows())

    fun setWindow(dayOfWeek: Int, window: DayWindow?) {
        val index = dayOfWeek - Calendar.SUNDAY
        if (index !in 0..6) return
        val next = windows().toMutableList()
        next[index] = window
        PreferenceUtil.playbackScheduleHours = encode(next)
    }

    fun isOpenAt(now: Long): Boolean = isOpenAt(now, windows())

    /**
     * Next time the window opens ([wantOpen] true) or closes (false), strictly after [now].
     */
    fun nextTransition(now: Long = System.currentTimeMillis(), wantOpen: Boolean): Long? {
        return nextTransition(now, wantOpen, windows())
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

    fun dayName(dayOfWeek: Int): String {
        return DateFormatSymbols.getInstance().weekdays[dayOfWeek]
    }

    fun daySummary(context: Context, dayOfWeek: Int): String {
        val window = windowFor(dayOfWeek)
            ?: return context.getString(R.string.playback_schedule_closed)
        if (window.startMinutes == window.stopMinutes) {
            return context.getString(R.string.playback_schedule_all_day)
        }
        val range = context.getString(
            R.string.playback_schedule_hours_range,
            formatMinutes(window.startMinutes),
            formatMinutes(window.stopMinutes)
        )
        return if (window.stopMinutes < window.startMinutes) {
            context.getString(R.string.pref_summary_playback_schedule_overnight, range)
        } else {
            range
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

    private fun windows(): List<DayWindow?> = decode(PreferenceUtil.playbackScheduleHours)

    private fun windowFor(dayOfWeek: Int, windows: List<DayWindow?>): DayWindow? {
        val index = dayOfWeek - Calendar.SUNDAY
        if (index !in windows.indices) return null
        return windows[index]
    }

    private fun isOpenAt(now: Long, windows: List<DayWindow?>): Boolean {
        val calendar = Calendar.getInstance().apply { timeInMillis = now }
        val day = calendar.get(Calendar.DAY_OF_WEEK)
        val minutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val today = windowFor(day, windows)
        if (today != null && isInsideDay(today, minutes)) return true
        val yesterday = if (day == Calendar.SUNDAY) Calendar.SATURDAY else day - 1
        val previous = windowFor(yesterday, windows) ?: return false
        return previous.startMinutes > previous.stopMinutes && minutes < previous.stopMinutes
    }

    private fun isInsideDay(window: DayWindow, minutes: Int): Boolean {
        val start = window.startMinutes
        val stop = window.stopMinutes
        if (start == stop) return true
        if (start < stop) return minutes >= start && minutes < stop
        return minutes >= start
    }

    private fun nextTransition(now: Long, wantOpen: Boolean, windows: List<DayWindow?>): Long? {
        var best: Long? = null
        for (offset in 0..8) {
            val midnight = Calendar.getInstance().apply {
                timeInMillis = now
                add(Calendar.DAY_OF_YEAR, offset)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val day = midnight.get(Calendar.DAY_OF_WEEK)
            val yesterday = if (day == Calendar.SUNDAY) Calendar.SATURDAY else day - 1
            val points = HashSet<Int>(4)
            points.add(0)
            windowFor(day, windows)?.let {
                points.add(it.startMinutes)
                points.add(it.stopMinutes)
            }
            windowFor(yesterday, windows)?.let { previous ->
                if (previous.startMinutes > previous.stopMinutes) {
                    points.add(previous.stopMinutes)
                }
            }
            for (minutes in points) {
                val at = Calendar.getInstance().apply {
                    timeInMillis = midnight.timeInMillis
                    set(Calendar.HOUR_OF_DAY, minutes / 60)
                    set(Calendar.MINUTE, minutes % 60)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                if (at <= now) continue
                val open = isOpenAt(at, windows)
                val before = isOpenAt(at - 1000L, windows)
                val hit = if (wantOpen) open && !before else !open && before
                val current = best
                if (hit && (current == null || at < current)) {
                    best = at
                }
            }
        }
        return best
    }

    private fun decode(raw: String): List<DayWindow?> {
        val parts = raw.split(',')
        return List(7) { index -> decodeSlot(parts.getOrNull(index)?.trim().orEmpty()) }
    }

    private fun decodeSlot(token: String): DayWindow? {
        if (token.isEmpty() || token == "-1") return null
        val divider = token.indexOf('-')
        if (divider <= 0 || divider == token.lastIndex) return null
        val start = token.substring(0, divider).toIntOrNull() ?: return null
        val stop = token.substring(divider + 1).toIntOrNull() ?: return null
        if (start !in 0..LAST_MINUTE || stop !in 0..LAST_MINUTE) return null
        return DayWindow(start, stop)
    }

    private fun encode(windows: List<DayWindow?>): String {
        return windows.joinToString(",") { window ->
            if (window == null) "-1" else "${window.startMinutes}-${window.stopMinutes}"
        }
    }
}
