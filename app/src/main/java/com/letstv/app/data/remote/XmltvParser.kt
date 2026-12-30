package com.letstv.app.data.remote

import com.letstv.app.data.model.Program
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Streaming XMLTV parser. Pull-parses so a 100 MB guide never lands fully in memory.
 *
 * Times arrive as `yyyyMMddHHmmss +ZZZZ` (seconds optional) or ISO-8601; both normalise to
 * epoch millis. Programmes without a stop time fall back to a 30 minute slot.
 */
class XmltvParser {

    /**
     * Parses programmes into [onProgram] and reports every `<channel><icon src="…"/>` through
     * [onChannelLogo] (channel id → logo URL). Programme `<icon>` stays on [Program.icon] only;
     * a channel icon is never attached to a programme.
     */
    fun parse(
        stream: InputStream,
        epgSourceId: String,
        onChannelLogo: (channelId: String, logoUrl: String) -> Unit = { _, _ -> },
        onProgram: (Program) -> Unit,
    ): Int {
        var count = 0
        try {
            val parser = android.util.Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(stream, null)

            var event = parser.eventType
            var current: MutableProgram? = null
            var currentTag: String? = null
            var channelId: String? = null
            var inChannel = false

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name.lowercase()) {
                            "channel" -> {
                                channelId = parser.getAttributeValue(null, "id")?.trim()
                                inChannel = true
                                current = null
                                currentTag = null
                            }
                            "programme" -> {
                                inChannel = false
                                channelId = null
                                val ch = parser.getAttributeValue(null, "channel") ?: ""
                                val start = parseXmltvTime(parser.getAttributeValue(null, "start"))
                                val stop = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                                if (ch.isNotBlank() && start != null) {
                                    current = MutableProgram(
                                        channelId = ch,
                                        start = start,
                                        stop = stop ?: (start + 30 * 60_000L),
                                    )
                                } else {
                                    current = null
                                }
                            }
                            "title", "desc", "category", "icon" -> {
                                currentTag = parser.name.lowercase()
                                if (currentTag == "icon") {
                                    val src = parser.getAttributeValue(null, "src")?.trim()
                                    if (inChannel) {
                                        val id = channelId
                                        if (!id.isNullOrBlank() && !src.isNullOrBlank()) {
                                            onChannelLogo(id, src)
                                        }
                                    } else if (!src.isNullOrBlank()) {
                                        current?.icon = src
                                    }
                                }
                            }
                            else -> currentTag = null
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val text = parser.text?.trim().orEmpty()
                        val prog = current
                        if (!inChannel && prog != null && text.isNotEmpty()) {
                            when (currentTag) {
                                "title" -> if (prog.title.isEmpty()) prog.title = text
                                "desc" -> if (prog.description.isEmpty()) prog.description = text
                                "category" -> if (prog.category.isEmpty()) prog.category = text
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        when (parser.name.lowercase()) {
                            "channel" -> {
                                inChannel = false
                                channelId = null
                                currentTag = null
                            }
                            "programme" -> {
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
                            }
                            "title", "desc", "category", "icon" -> currentTag = null
                        }
                    }
                }
                event = parser.next()
            }
        } finally {
            runCatching { stream.close() }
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
        private val COMPACT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
        private val COMPACT_NO_SECONDS = DateTimeFormatter.ofPattern("yyyyMMddHHmm")

        fun parseXmltvTime(raw: String?): Long? {
            if (raw.isNullOrBlank()) return null
            val value = raw.trim()

            if (value.contains('T')) {
                return runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
                    .recoverCatching {
                        LocalDateTime.parse(value.removeSuffix("Z"))
                            .toInstant(ZoneOffset.UTC).toEpochMilli()
                    }
                    .getOrNull()
            }

            // "20261211180000 +0000" / "20261211180000+0000" / "202612111800 +0000"
            val split = value.indexOf(' ')
            val stamp: String
            val offset: String
            if (split > 0) {
                stamp = value.substring(0, split)
                offset = value.substring(split + 1).trim()
            } else {
                stamp = value.take(14)
                offset = value.drop(14).trim()
            }

            val zone = parseOffset(offset) ?: ZoneOffset.UTC
            return try {
                val local = if (stamp.length >= 14) {
                    LocalDateTime.parse(stamp.take(14), COMPACT)
                } else {
                    LocalDateTime.parse(stamp.take(12), COMPACT_NO_SECONDS)
                }
                local.toInstant(zone).toEpochMilli()
            } catch (e: DateTimeParseException) {
                null
            }
        }

        private fun parseOffset(raw: String): ZoneOffset? {
            if (raw.isEmpty()) return null
            val normalised = when {
                raw.startsWith("+") || raw.startsWith("-") -> raw
                else -> "+$raw"
            }
            return runCatching { ZoneOffset.of(normalised) }.getOrNull()
        }
    }
}
