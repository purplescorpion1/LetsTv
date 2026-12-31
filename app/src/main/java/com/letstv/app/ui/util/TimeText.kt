package com.letstv.app.ui.util

import androidx.annotation.StringRes
import com.letstv.app.R
import com.letstv.app.di.AppModule
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val clockFmt12: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
private val clockFmt24: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
private val shortClockFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm", Locale.getDefault())
private val shortHourFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("h", Locale.getDefault())
private val shortHour24Fmt: DateTimeFormatter = DateTimeFormatter.ofPattern("H", Locale.getDefault())
private val minuteFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("mm", Locale.getDefault())
private val periodFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("a", Locale.getDefault())
private val hourFmt12: DateTimeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())
private val hourFmt24: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
private val dayFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault())
private val refreshDateTimeFmt12: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a", Locale.getDefault())
private val refreshDateTimeFmt24: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm", Locale.getDefault())

private fun zone(): ZoneId = ZoneId.systemDefault()

/**
 * True when the device is set to a 24-hour clock. Uses the Android user setting; on the plain JVM
 * (unit tests) or before AppModule init it falls back to 12-hour labels.
 */
private fun is24HourClock(): Boolean = runCatching {
    android.text.format.DateFormat.is24HourFormat(AppModule.context())
}.getOrDefault(false)

/**
 * Shared wording resolved from string resources so translations can be added without touching
 * call sites. Falls back to the English literal when no Android context exists (unit tests).
 */
private fun sharedString(@StringRes id: Int, fallback: String, vararg args: Any): String = runCatching {
    AppModule.context().getString(id, *args)
}.getOrElse {
    if (args.isEmpty()) fallback else String.format(Locale.getDefault(), fallback, *args)
}

fun formatClock(epochMillis: Long, hour24: Boolean = is24HourClock()): String =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).format(if (hour24) clockFmt24 else clockFmt12)

fun formatHourLabel(epochMillis: Long, hour24: Boolean = is24HourClock()): String =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).format(if (hour24) hourFmt24 else hourFmt12)

fun formatDay(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).format(dayFmt)

/** TV guide ruler header: time at the far left, then the day header (`Fri, Jan 1`). */
fun formatRulerHeader(epochMillis: Long, hour24: Boolean = is24HourClock()): String =
    "${formatClock(epochMillis, hour24)} · ${formatDay(epochMillis)}"

fun formatRange(start: Long, stop: Long, hour24: Boolean = is24HourClock()): String =
    "${formatClock(start, hour24)} – ${formatClock(stop, hour24)}"

/**
 * `7:00 – 8:00 PM` when both ends share a period, `11:30 AM – 1:00 PM` when they do not. List rows
 * have one line for the time and one for the title, so the repeated meridiem is dead weight.
 * On a 24-hour clock both ends are plain `HH:mm`.
 */
fun formatRangeCompact(start: Long, stop: Long, hour24: Boolean = is24HourClock()): String {
    val startTime = Instant.ofEpochMilli(start).atZone(zone())
    val stopTime = Instant.ofEpochMilli(stop).atZone(zone())
    if (hour24) {
        return "${startTime.format(clockFmt24)} – ${stopTime.format(clockFmt24)}"
    }
    val startPeriod = startTime.format(periodFmt)
    val stopPeriod = stopTime.format(periodFmt)
    return if (startPeriod == stopPeriod) {
        "${startTime.format(shortClockFmt)} – ${stopTime.format(shortClockFmt)} $stopPeriod"
    } else {
        "${startTime.format(shortClockFmt)} $startPeriod – ${stopTime.format(shortClockFmt)} $stopPeriod"
    }
}

/** Terse range for dense channel rows: the title keeps the space, not repeated clock text. */
fun formatRangeTerse(start: Long, stop: Long, hour24: Boolean = is24HourClock()): String {
    val startTime = Instant.ofEpochMilli(start).atZone(zone())
    val stopTime = Instant.ofEpochMilli(stop).atZone(zone())
    if (hour24) {
        val startMinute = startTime.format(minuteFmt)
        val stopMinute = stopTime.format(minuteFmt)
        return if (startMinute == "00" && stopMinute == "00") {
            "${startTime.format(shortHour24Fmt)}–${stopTime.format(shortHour24Fmt)}"
        } else {
            "${startTime.format(clockFmt24)}–${stopTime.format(clockFmt24)}"
        }
    }
    val startHour = startTime.format(shortHourFmt)
    val stopHour = stopTime.format(shortHourFmt)
    val startMinute = startTime.format(minuteFmt)
    val stopMinute = stopTime.format(minuteFmt)
    val startPeriod = startTime.format(periodFmt)
    val stopPeriod = stopTime.format(periodFmt)

    return if (startPeriod == stopPeriod) {
        if (startMinute == "00" && stopMinute == "00") {
            "$startHour–$stopHour $stopPeriod"
        } else {
            "$startHour:$startMinute–$stopHour:$stopMinute${stopPeriod.take(1).lowercase()}"
        }
    } else {
        "$startHour:$startMinute${startPeriod.take(1).lowercase()}–$stopHour:$stopMinute${stopPeriod.take(1).lowercase()}"
    }
}

fun formatDuration(minutes: Int): String = when {
    minutes <= 0 -> ""
    minutes < 60 -> sharedString(R.string.duration_minutes, "%d min", minutes)
    else -> {
        val h = minutes / 60
        val m = minutes % 60
        if (m == 0) {
            sharedString(R.string.duration_hours, "%d hr", h)
        } else {
            sharedString(R.string.duration_hours_minutes, "%d hr %d min", h, m)
        }
    }
}

fun formatAgo(epochMillis: Long): String {
    if (epochMillis <= 0L) return sharedString(R.string.time_never, "never")
    val delta = System.currentTimeMillis() - epochMillis
    val minutes = delta / 60_000L
    return when {
        minutes < 1 -> sharedString(R.string.time_just_now, "just now")
        minutes < 60 -> sharedString(R.string.time_minutes_ago, "%d min ago", minutes)
        minutes < 60 * 24 -> sharedString(R.string.time_hours_ago, "%d h ago", minutes / 60)
        else -> sharedString(R.string.time_days_ago, "%d d ago", minutes / (60 * 24))
    }
}

fun formatRefreshTime(
    epochMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    hour24: Boolean = is24HourClock(),
): String {
    if (epochMillis <= 0L) return sharedString(R.string.time_never_refreshed, "Never")
    val instant = Instant.ofEpochMilli(epochMillis).atZone(zone())
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone()).toLocalDate()
    return if (instant.toLocalDate() == today) {
        sharedString(
            R.string.time_today_at,
            "Today, %s",
            instant.format(if (hour24) clockFmt24 else clockFmt12),
        )
    } else {
        instant.format(if (hour24) refreshDateTimeFmt24 else refreshDateTimeFmt12)
    }
}

/** Milliseconds elapsed since the top of the hour containing [epochMillis]. */
fun millisIntoHour(epochMillis: Long): Long {
    val zoned = Instant.ofEpochMilli(epochMillis).atZone(zone())
    return (zoned.minute * 60 + zoned.second) * 1000L + zoned.nano / 1_000_000
}

fun startOfHour(epochMillis: Long): Long =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).withMinute(0).withSecond(0).withNano(0)
        .toInstant().toEpochMilli()

fun startOfDay(epochMillis: Long): Long =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).toLocalDate()
        .atStartOfDay(zone()).toInstant().toEpochMilli()
