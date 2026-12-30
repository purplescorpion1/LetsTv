package com.letstv.app.data.remote

import com.letstv.app.data.model.Program
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Streaming XMLTV parser. Pull-parses so a 100 MB guide never lands fully in memory.
 *
 * Times arrive as `yyyyMMddHHmmss +ZZZZ` (seconds optional) or ISO-8601; both normalise to
 * epoch millis. Programmes without a stop time fall back to a 30 minute slot.
 *
 * Large guides report hundreds of thousands of programmes, so the hot path avoids regex,
 * DateTimeFormatter and per-tag lowercase allocations:
 *  - compact timestamps are decoded with integer arithmetic (ISO-8601 still falls back to java.time)
 *  - tag matching uses length/equals-ignore-case checks instead of allocating lowercase strings
 */
class XmltvParser {

    /**
     * Parses programmes into [onProgram] and reports every `<channel><icon src="…"/>` through
     * [onChannelLogo] (channel id → logo URL). Programme `<icon>` stays on [Program.icon] only;
     * a channel icon is never attached to a programme.
     *
     * When [minStopMs] / [maxStartMs] are provided, programmes that lie outside
     * `[minStopMs, maxStartMs)` are discarded before allocating any programme objects or parsing
     * their child text tags.
     */
    fun parse(
        stream: InputStream,
        epgSourceId: String,
        onChannelLogo: (channelId: String, logoUrl: String) -> Unit = { _, _ -> },
        minStopMs: Long = Long.MIN_VALUE,
        maxStartMs: Long = Long.MAX_VALUE,
        onProgram: (Program) -> Unit,
    ): Int {
        try {
            val parser = android.util.Xml.newPullParser()
            return parseWithParser(
                parser = parser,
                stream = stream,
                epgSourceId = epgSourceId,
                onChannelLogo = onChannelLogo,
                minStopMs = minStopMs,
                maxStartMs = maxStartMs,
                onProgram = onProgram,
            )
        } finally {
            runCatching { stream.close() }
        }
    }

    /** Same parser body with an injected pull parser, used by the JVM unit tests. */
    internal fun parseWithParser(
        parser: XmlPullParser,
        stream: InputStream,
        epgSourceId: String,
        onChannelLogo: (channelId: String, logoUrl: String) -> Unit,
        minStopMs: Long = Long.MIN_VALUE,
        maxStartMs: Long = Long.MAX_VALUE,
        onProgram: (Program) -> Unit,
    ): Int {
        var count = 0
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(stream, null)

        var event = parser.eventType
        var current: MutableProgram? = null
        var currentTag = TAG_NONE
        var channelId: String? = null
        var inChannel = false

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name ?: ""
                    when {
                        name.equals("programme", true) -> {
                            inChannel = false
                            channelId = null
                            currentTag = TAG_NONE
                            val ch = parser.getAttributeValue(null, "channel")
                            val start = if (!ch.isNullOrBlank()) {
                                parseXmltvTime(parser.getAttributeValue(null, "start"))
                            } else {
                                null
                            }
                            val stop = if (start != null && start < maxStartMs) {
                                parseXmltvTime(parser.getAttributeValue(null, "stop"))
                            } else {
                                null
                            }
                            current = if (!ch.isNullOrBlank() && start != null && start < maxStartMs) {
                                val effectiveStop = stop ?: (start + 30 * 60_000L)
                                if (effectiveStop > minStopMs && effectiveStop > start) {
                                    MutableProgram(
                                        channelId = ch,
                                        start = start,
                                        stop = effectiveStop,
                                    )
                                } else {
                                    null
                                }
                            } else {
                                null
                            }
                        }
                        name.equals("channel", true) -> {
                            channelId = parser.getAttributeValue(null, "id")?.trim()
                            inChannel = true
                            current = null
                            currentTag = TAG_NONE
                        }
                        !inChannel && current != null -> when {
                            name.equals("title", true) -> currentTag = TAG_TITLE
                            name.equals("desc", true) -> currentTag = TAG_DESC
                            name.equals("category", true) -> currentTag = TAG_CATEGORY
                            name.equals("icon", true) -> {
                                currentTag = TAG_NONE
                                val src = parser.getAttributeValue(null, "src")?.trim()
                                if (!src.isNullOrBlank()) {
                                    current.icon = src
                                }
                            }
                            else -> currentTag = TAG_NONE
                        }
                        inChannel && name.equals("icon", true) -> {
                            currentTag = TAG_NONE
                            val id = channelId
                            val src = parser.getAttributeValue(null, "src")?.trim()
                            if (!id.isNullOrBlank() && !src.isNullOrBlank()) {
                                onChannelLogo(id, src)
                            }
                        }
                        else -> currentTag = TAG_NONE
                    }
                }

                XmlPullParser.TEXT -> {
                    val prog = current
                    val tag = currentTag
                    if (!inChannel && prog != null && tag != TAG_NONE) {
                        val text = parser.text?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            when (tag) {
                                TAG_TITLE -> if (prog.title.isEmpty()) prog.title = text
                                TAG_DESC -> if (prog.description.isEmpty()) prog.description = text
                                TAG_CATEGORY -> if (prog.category.isEmpty()) prog.category = text
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val name = parser.name ?: ""
                    when {
                        name.equals("programme", true) -> {
                            val prog = current
                            if (prog != null && prog.title.isNotEmpty()) {
                                onProgram(
                                    Program(
                                        channelId = prog.channelId,
                                        epgSourceId = epgSourceId,
                                        title = prog.title,
                                        description = prog.description.ifEmpty { null },
                                        category = prog.category.ifEmpty { null },
                                        start = prog.start,
                                        stop = prog.stop,
                                        icon = prog.icon,
                                    ),
                                )
                                count++
                            }
                            current = null
                            currentTag = TAG_NONE
                        }
                        name.equals("channel", true) -> {
                            inChannel = false
                            channelId = null
                            currentTag = TAG_NONE
                        }
                        currentTag != TAG_NONE &&
                            (name.equals("title", true) ||
                                name.equals("desc", true) ||
                                name.equals("category", true)) -> currentTag = TAG_NONE
                    }
                }
            }
            event = parser.next()
        }
        return count
    }

    private data class MutableProgram(
        val channelId: String,
        val start: Long,
        var stop: Long,
        var title: String = "",
        var description: String = "",
        var category: String = "",
        var icon: String? = null,
    )

    companion object {
        private const val TAG_NONE = 0
        private const val TAG_TITLE = 1
        private const val TAG_DESC = 2
        private const val TAG_CATEGORY = 3
        private const val MILLIS_PER_DAY = 86_400_000L

        fun parseXmltvTime(raw: String?): Long? {
            if (raw.isNullOrBlank()) return null
            val value = raw.trim()

            if (value.indexOf('T') >= 0) {
                return runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
                    .recoverCatching {
                        LocalDateTime.parse(value.removeSuffix("Z"))
                            .toInstant(ZoneOffset.UTC).toEpochMilli()
                    }
                    .getOrNull()
            }

            // "20261211180000 +0000" / "20261211180000+0000" / "202612111800 +0000"
            val length = value.length
            var stampEnd = 0
            while (stampEnd < length && value[stampEnd] in '0'..'9') stampEnd++
            val stampLength = stampEnd
            if (stampLength != 12 && stampLength != 14) return null
            var offsetStart = stampEnd
            while (offsetStart < length && value[offsetStart] == ' ') offsetStart++

            val localMillis = parseCompactStamp(value, 0, stampLength) ?: return null
            return localMillis - parseOffsetSeconds(value, offsetStart, length) * 1000L
        }

        /**
         * Parses `yyyyMMddHHmmss` (or `yyyyMMddHHmm`) without java.time formatter allocation.
         * Returns local epoch millis or null when the fields are not a valid calendar timestamp.
         */
        private fun parseCompactStamp(text: String, start: Int, length: Int): Long? {
            for (i in start until start + length) {
                if (text[i] !in '0'..'9') return null
            }
            val year = digits(text, start, 4)
            val month = digits(text, start + 4, 2)
            val day = digits(text, start + 6, 2)
            val hour = digits(text, start + 8, 2)
            val minute = digits(text, start + 10, 2)
            val second = if (length == 14) digits(text, start + 12, 2) else 0
            if (year < 1 || month !in 1..12) return null
            if (day < 1 || day > daysInMonth(year, month)) return null
            if (hour > 23 || minute > 59 || second > 59) return null
            val days = daysFromCivil(year, month, day)
            return days * MILLIS_PER_DAY +
                (hour * 3600L + minute * 60L + second) * 1000L
        }

        private fun digits(text: String, start: Int, count: Int): Int {
            var value = 0
            for (i in start until start + count) value = value * 10 + (text[i] - '0')
            return value
        }

        private fun isLeapYear(year: Int): Boolean =
            (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

        private fun daysInMonth(year: Int, month: Int): Int = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if (isLeapYear(year)) 29 else 28
            else -> 0
        }

        /** Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's algorithm). */
        private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
            var y = year
            if (month <= 2) y -= 1
            val era = (if (y >= 0) y else y - 399) / 400
            val yoe = y - era * 400
            val doy = (153 * (month + if (month > 2) -3 else 9) + 2) / 5 + day - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era.toLong() * 146_097L + doe - 719_468L
        }

        /** Offset seconds east of UTC; invalid or empty offsets behave like the old parser (UTC). */
        private fun parseOffsetSeconds(text: String, start: Int, end: Int): Int {
            if (start >= end) return 0
            var index = start
            var sign = 1
            if (text[index] == '+') {
                index++
            } else if (text[index] == '-') {
                sign = -1
                index++
            }
            var numeric = 0
            var count = 0
            while (index < end) {
                val c = text[index]
                index++
                if (c == ':') continue
                if (c !in '0'..'9' || count >= 6) return 0
                numeric = numeric * 10 + (c - '0')
                count++
            }
            val hours: Int
            val minutes: Int
            val seconds: Int
            when (count) {
                1 -> {
                    hours = numeric
                    minutes = 0
                    seconds = 0
                }
                2 -> {
                    hours = numeric
                    minutes = 0
                    seconds = 0
                }
                4 -> {
                    hours = numeric / 100
                    minutes = numeric % 100
                    seconds = 0
                }
                6 -> {
                    hours = numeric / 10_000
                    minutes = (numeric / 100) % 100
                    seconds = numeric % 100
                }
                else -> return 0
            }
            if (hours > 18 || minutes > 59 || seconds > 59) return 0
            if (hours == 18 && (minutes > 0 || seconds > 0)) return 0
            return sign * (hours * 3600 + minutes * 60 + seconds)
        }
    }
}
