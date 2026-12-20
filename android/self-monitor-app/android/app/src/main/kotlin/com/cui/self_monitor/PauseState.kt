// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.content.Context
import android.content.SharedPreferences
import java.util.Calendar

/** Persistent privacy / sharing pause state shared by service, tile, widget and UI. */
object PauseState {
    const val PREFS = "monitor_prefs"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun pausedUntil(context: Context): Long = prefs(context).getLong("paused_until", 0L)

    fun isManuallyPaused(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = pausedUntil(context)
        return until > 0L && nowMs < until
    }

    fun setPausedUntil(context: Context, untilMs: Long) {
        prefs(context).edit().putLong("paused_until", untilMs).apply()
    }

    fun pauseForever(context: Context) {
        setPausedUntil(context, Long.MAX_VALUE)
    }

    fun pauseForMinutes(context: Context, minutes: Int) {
        if (minutes <= 0) {
            pauseForever(context)
        } else {
            setPausedUntil(context, System.currentTimeMillis() + minutes * 60_000L)
        }
    }

    fun resume(context: Context) {
        setPausedUntil(context, 0L)
    }

    fun togglePause(context: Context) {
        if (isManuallyPaused(context)) resume(context) else pauseForever(context)
    }

    /** Sharing schedule: outside [start, end) the device is paused (supports overnight windows). */
    fun isInScheduleWindow(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        if (!p.getBoolean("schedule_enabled", false)) return true
        val start = p.getInt("schedule_start_min", 7 * 60)
        val end = p.getInt("schedule_end_min", 23 * 60)
        if (start == end) return true
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (start < end) minute in start until end else (minute >= start || minute < end)
    }

    fun isPaused(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        return isManuallyPaused(context, nowMs) || !isInScheduleWindow(context, nowMs)
    }

    fun isLocationOnly(context: Context): Boolean = prefs(context).getBoolean("location_only", false)

    fun pauseRemainingSec(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val until = pausedUntil(context)
        if (until <= 0L || nowMs >= until) return 0L
        if (until == Long.MAX_VALUE) return -1L
        return ((until - nowMs) / 1000L).coerceAtLeast(1L)
    }

    fun pauseLabel(context: Context): String {
        val now = System.currentTimeMillis()
        if (!isPaused(context, now)) return "正在共享"
        if (isManuallyPaused(context, now)) {
            val remain = pauseRemainingSec(context, now)
            return if (remain < 0) "已暂停共享（手动）" else "已暂停共享（剩余 ${remain / 60} 分 ${remain % 60} 秒）"
        }
        return "已暂停共享（不在共享时段）"
    }
}
