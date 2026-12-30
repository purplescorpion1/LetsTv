package com.letstv.app.data.remote

import java.io.Reader

/**
 * Incremental reader for bulk Stalker `get_epg_info` responses.
 *
 * A portal guide for a large playlist is tens of megabytes of JSON. Materialising that into a
 * String and then an `org.json` tree costs two full copies plus one object per node and is what
 * pushes a TV box past its heap limit. This parser walks the character stream once with a 16 KB
 * buffer and hands each programme to [onProgramme] as soon as its object closes, so peak memory
 * stays flat regardless of response size.
 *
 * Supported shapes (same as [StalkerPortal.parseEpgMap]):
 *  - `{"js":{"data":{"<channelId>":[programme, ...], ...}}}`
 *  - `{"js":{"<channelId>":[programme, ...], ...}}`
 *  - `{"js":{"data":[{"ch_id":"<channelId>", ...}, ...]}}`
 *  - `{"js":[{...}]}` and other root keys are skipped.
 *
 * Only fields the app stores are captured (`name`/`title`, `time`/`start_timestamp`/`t_time`/
 * `start`, `time_to`/`stop_timestamp`/`t_time_to`/`stop`, `descr`/`description`, `category`,
 * `icon`/`pic`, `ch_id`); every other value is skipped without allocating.
 *
 * Pure JVM: no Android APIs, so the exact production path is exercised by unit tests.
 */
internal class StalkerEpgStreamParser(
    private val onProgramme: (channelId: String, programme: StalkerProgramme) -> Unit,
    private val checkCancelled: () -> Unit = {},
) {

    private var source: CharSource? = null
    private var emitted = 0

    /**
     * Parses [reader] and returns the number of programmes emitted. Returns 0 when the body is
     * not a JSON object (for example an HTML error page) or when it carries no usable programme,
     * matching the old lenient parse; a malformed body after usable rows have been emitted throws
     * [StalkerParseException] so a truncated stream is never stored as a complete guide.
     */
    fun parse(reader: Reader): Int {
        val src = CharSource(reader)
        source = src
        emitted = 0
        try {
            val first = peekNonWs()
            if (first < 0 || first != '{'.code) return 0
            parseRootObject()
            return emitted
        } catch (_: MalformedJson) {
            if (emitted == 0) return 0
            throw StalkerParseException("The portal returned an unreadable guide response.")
        } finally {
            source = null
        }
    }

    // --------------------------------------------------------------- structure

    private fun parseRootObject() {
        val src = source!!
        expect('{')
        skipWs()
        if (consumeIf('}')) return
        while (true) {
            val key = readString()
            expect(':')
            if (key == "js") parseJsValue() else skipValue(1)
            if (consumeIf(',')) continue
            expect('}')
            break
        }
        // Anything after the root object is ignored, like JSONObject(String) does.
        src.peek()
    }

    private fun parseJsValue() {
        val src = source!!
        skipWs()
        when (src.peek().toChar()) {
            '{' -> parseJsObject()
            '[' -> parseFlatProgrammeArray()
            else -> skipValue(1)
        }
    }

    private fun parseJsObject() {
        val src = source!!
        expect('{')
        skipWs()
        if (consumeIf('}')) return
        while (true) {
            val key = readString()
            expect(':')
            skipWs()
            when {
                key == "data" -> parseDataValue()
                src.peek() == '['.code -> parseProgrammeArray(key)
                else -> skipValue(1)
            }
            if (consumeIf(',')) continue
            expect('}')
            break
        }
    }

    private fun parseDataValue() {
        val src = source!!
        skipWs()
        when (src.peek().toChar()) {
            '{' -> parseChannelMap()
            '[' -> parseFlatProgrammeArray()
            else -> skipValue(1)
        }
    }

    /** `data` object keyed by portal channel id; each value is an array of programme objects. */
    private fun parseChannelMap() {
        val src = source!!
        expect('{')
        skipWs()
        if (consumeIf('}')) return
        while (true) {
            val channelId = readString()
            expect(':')
            skipWs()
            if (src.peek() == '['.code) {
                parseProgrammeArray(channelId)
            } else {
                skipValue(1)
            }
            if (consumeIf(',')) continue
            expect('}')
            break
        }
    }

    private fun parseProgrammeArray(channelId: String) {
        val src = source!!
        expect('[')
        skipWs()
        if (consumeIf(']')) return
        while (true) {
            skipWs()
            if (src.peek() == '{'.code) {
                parseProgrammeObject(channelId)
            } else {
                skipValue(1)
            }
            if (consumeIf(',')) continue
            expect(']')
            break
        }
    }

    private fun parseFlatProgrammeArray() {
        val src = source!!
        expect('[')
        skipWs()
        if (consumeIf(']')) return
        while (true) {
            skipWs()
            if (src.peek() == '{'.code) {
                parseProgrammeObject(null)
            } else {
                skipValue(1)
            }
            if (consumeIf(',')) continue
            expect(']')
            break
        }
    }

    // ---------------------------------------------------------------- programme

    private fun parseProgrammeObject(mapChannelId: String?) {
        expect('{')
        var name: String? = null
        var title: String? = null
        var time: String? = null
        var startTimestamp: String? = null
        var tTime: String? = null
        var start: String? = null
        var timeTo: String? = null
        var stopTimestamp: String? = null
        var tTimeTo: String? = null
        var stop: String? = null
        var descr: String? = null
        var description: String? = null
        var category: String? = null
        var icon: String? = null
        var pic: String? = null
        var chId: String? = null

        skipWs()
        if (!consumeIf('}')) {
            while (true) {
                val key = readString()
                expect(':')
                when (key) {
                    "name" -> name = readScalarText()
                    "title" -> title = readScalarText()
                    "time" -> time = readScalarText()
                    "start_timestamp" -> startTimestamp = readScalarText()
                    "t_time" -> tTime = readScalarText()
                    "start" -> start = readScalarText()
                    "time_to" -> timeTo = readScalarText()
                    "stop_timestamp" -> stopTimestamp = readScalarText()
                    "t_time_to" -> tTimeTo = readScalarText()
                    "stop" -> stop = readScalarText()
                    "descr" -> descr = readScalarText()
                    "description" -> description = readScalarText()
                    "category" -> category = readScalarText()
                    "icon" -> icon = readScalarText()
                    "pic" -> pic = readScalarText()
                    "ch_id" -> chId = readScalarText()
                    else -> skipValue(1)
                }
                if (consumeIf(',')) continue
                expect('}')
                break
            }
        }

        val programmeTitle = clean(name) ?: clean(title) ?: return
        val programmeStart = timeOf(time, startTimestamp, tTime, start) ?: return
        val programmeStop = timeOf(timeTo, stopTimestamp, tTimeTo, stop)
            ?: (programmeStart + 30 * 60_000L)
        if (programmeStop <= programmeStart) return
        val channelId = clean(mapChannelId) ?: clean(chId) ?: return

        emitted++
        if (emitted and 0xFF == 0) checkCancelled()
        onProgramme(
            channelId,
            StalkerProgramme(
                title = programmeTitle,
                description = clean(descr) ?: clean(description),
                category = clean(category),
                start = programmeStart,
                stop = programmeStop,
                icon = clean(icon) ?: clean(pic),
            ),
        )
    }

    private fun clean(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }

    private fun timeOf(vararg values: String?): Long? {
        for (raw in values) {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty() || text == "null") continue
            text.toLongOrNull()?.let { return StalkerPortal.epochMillis(it) }
            text.toDoubleOrNull()?.let { return StalkerPortal.epochMillis(it.toLong()) }
            StalkerPortal.parsePortalDateTime(text)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------- primitives

    private fun skipWs() {
        val src = source!!
        while (true) {
            val c = src.peek()
            if (c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code || c == 0xFEFF) {
                src.read()
            } else {
                break
            }
        }
    }

    private fun peekNonWs(): Int {
        skipWs()
        return source!!.peek()
    }

    private fun consumeIf(ch: Char): Boolean {
        skipWs()
        if (source!!.peek() == ch.code) {
            source!!.read()
            return true
        }
        return false
    }

    private fun expect(ch: Char) {
        skipWs()
        if (source!!.read() != ch.code) throw MalformedJson()
    }

    private fun readString(): String {
        skipWs()
        val src = source!!
        if (src.read() != '"'.code) throw MalformedJson()
        val out = StringBuilder(24)
        while (true) {
            val c = src.read()
            if (c < 0) throw MalformedJson()
            when (c) {
                '"'.code -> return out.toString()
                '\\'.code -> when (val esc = src.read()) {
                    -1 -> throw MalformedJson()
                    '"'.code -> out.append('"')
                    '\\'.code -> out.append('\\')
                    '/'.code -> out.append('/')
                    'b'.code -> out.append('\b')
                    'f'.code -> out.append('\u000C')
                    'n'.code -> out.append('\n')
                    'r'.code -> out.append('\r')
                    't'.code -> out.append('\t')
                    'u'.code -> out.append(readHex4().toChar())
                    else -> throw MalformedJson()
                }
                else -> {
                    if (c < 0x20) throw MalformedJson()
                    out.append(c.toChar())
                }
            }
        }
    }

    /** Skips a string value without allocating it. */
    private fun skipString() {
        val src = source!!
        if (src.read() != '"'.code) throw MalformedJson()
        while (true) {
            val c = src.read()
            if (c < 0) throw MalformedJson()
            if (c == '"'.code) return
            if (c == '\\'.code) {
                when (src.read()) {
                    -1 -> throw MalformedJson()
                    'u'.code -> readHex4()
                    else -> Unit
                }
            } else if (c < 0x20) {
                throw MalformedJson()
            }
        }
    }

    private fun readHex4(): Int {
        val src = source!!
        var value = 0
        repeat(4) {
            val c = src.read()
            val digit = when (c) {
                in '0'.code..'9'.code -> c - '0'.code
                in 'a'.code..'f'.code -> c - 'a'.code + 10
                in 'A'.code..'F'.code -> c - 'A'.code + 10
                else -> throw MalformedJson()
            }
            value = (value shl 4) or digit
        }
        return value
    }

    /** Reads a scalar value text: strings unescaped, numbers/literals verbatim; nested values skipped. */
    private fun readScalarText(): String? {
        skipWs()
        val src = source!!
        return when (val c = src.peek()) {
            '"'.code -> readString()
            '{'.code, '['.code -> {
                skipValue(1)
                null
            }
            -1 -> throw MalformedJson()
            else -> readLiteralToken().takeIf { it != "null" && c >= 0 }
        }
    }

    private fun readLiteralToken(): String {
        skipWs()
        val src = source!!
        val out = StringBuilder(16)
        while (true) {
            val c = src.peek()
            if (c < 0 || isTokenBreak(c)) break
            out.append(src.read().toChar())
        }
        if (out.isEmpty()) throw MalformedJson()
        return out.toString()
    }

    private fun isTokenBreak(c: Int): Boolean =
        c == ' '.code || c == '\t'.code || c == '\n'.code || c == '\r'.code ||
            c == ','.code || c == '}'.code || c == ']'.code || c == ':'.code

    private fun skipValue(depth: Int) {
        if (depth > MAX_DEPTH) throw MalformedJson()
        skipWs()
        val src = source!!
        when (val c = src.peek()) {
            -1 -> throw MalformedJson()
            '"'.code -> skipString()
            '{'.code -> {
                src.read()
                skipWs()
                if (consumeIf('}')) return
                while (true) {
                    skipWs()
                    skipString()
                    expect(':')
                    skipValue(depth + 1)
                    if (consumeIf(',')) continue
                    expect('}')
                    break
                }
            }
            '['.code -> {
                src.read()
                skipWs()
                if (consumeIf(']')) return
                while (true) {
                    skipValue(depth + 1)
                    if (consumeIf(',')) continue
                    expect(']')
                    break
                }
            }
            else -> readLiteralToken()
        }
    }

    private class MalformedJson : RuntimeException(null, null, false, false)

    private class CharSource(private val reader: Reader) {
        private val buffer = CharArray(16 * 1024)
        private var pos = 0
        private var limit = 0
        private var eof = false

        fun peek(): Int {
            if (pos >= limit) {
                if (eof) return -1
                val read = reader.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    eof = true
                    return -1
                }
                pos = 0
                limit = read
            }
            return buffer[pos].code
        }

        fun read(): Int {
            val c = peek()
            if (c >= 0) pos++
            return c
        }
    }

    private companion object {
        const val MAX_DEPTH = 64
    }
}
