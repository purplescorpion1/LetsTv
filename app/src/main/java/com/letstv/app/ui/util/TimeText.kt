package com.letstv.app.ui.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val clockFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
private val shortClockFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm", Locale.getDefault())
private val shortHourFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("h", Locale.getDefault())
private val minuteFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("mm", Locale.getDefault())
private val periodFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("a", Locale.getDefault())
private val hourFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())
private val dayFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault())
private val refreshDateTimeFmt: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a", Locale.getDefault())

private fun zone(): ZoneId = ZoneId.systemDefault()

fun formatClock(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).format(clockFmt)

fun formatHourLabel(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).format(hourFmt)

fun formatDay(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(zone()).format(dayFmt)

fun formatRange(start: Long, stop: Long): String = "${formatClock(start)} – ${formatClock(stop)}"

/**
 * `7:00 – 8:00 PM` when both ends share a period, `11:30 AM – 1:00 PM` when they do not. List rows
 * have one line for the time and one for the title, so the repeated meridiem is dead weight.
 */
fun formatRangeCompact(start: Long, stop: Long): String {
    val startTime = Instant.ofEpochMilli(start).atZone(zone())
    val stopTime = Instant.ofEpochMilli(stop).atZone(zone())
    val startPeriod = startTime.format(periodFmt)
    val stopPeriod = stopTime.format(periodFmt)
    return if (startPeriod == stopPeriod) {
        "${startTime.format(shortClockFmt)} – ${stopTime.format(shortClockFmt)} $stopPeriod"
    } else {
        "${startTime.format(shortClockFmt)} $startPeriod – ${stopTime.format(shortClockFmt)} $stopPeriod"
    }
}

/** Terse range for dense channel rows: the title keeps the space, not repeated clock text. */
fun formatRangeTerse(start: Long, stop: Long): String {
    val startTime = Instant.ofEpochMilli(start).atZone(zone())
    val stopTime = Instant.ofEpochMilli(stop).atZone(zone())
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
    minutes < 60 -> "$minutes min"
    else -> {
        val h = minutes / 60
        val m = minutes % 60
        if (m == 0) "${h} hr" else "${h} hr ${m} min"
    }
}

fun formatAgo(epochMillis: Long): String {
    if (epochMillis <= 0L) return "never"
    val delta = System.currentTimeMillis() - epochMillis
    val minutes = delta / 60_000L
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 60 * 24 -> "${minutes / 60} h ago"
        else -> "${minutes / (60 * 24)} d ago"
    }
}

fun formatRefreshTime(epochMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
    if (epochMillis <= 0L) return "Never"
    val instant = Instant.ofEpochMilli(epochMillis).atZone(zone())
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone()).toLocalDate()
    return if (instant.toLocalDate() == today) {
        "Today, ${instant.format(clockFmt)}"
    } else {
        instant.format(refreshDateTimeFmt)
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
