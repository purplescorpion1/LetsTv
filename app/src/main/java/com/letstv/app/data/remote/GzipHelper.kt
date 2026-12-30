package com.letstv.app.data.remote

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

/**
 * EPG files are shipped either plain or gz-compressed behind a URL that gives nothing away
 * (`.xml`, `.xml.gz`, or `/epg.php`). The magic bytes decide, never the extension.
 */
object GzipHelper {

    private const val MAGIC_1 = 0x1f
    private const val MAGIC_2 = 0x8b
    private const val STREAM_BUFFER_BYTES = 65_536

    fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && (bytes[0].toInt() and 0xff) == MAGIC_1 && (bytes[1].toInt() and 0xff) == MAGIC_2

    /** Wraps [input] in a GZIP stream when the first two bytes are the gzip magic. */
    fun wrap(input: InputStream): InputStream {
        val pushback = PushbackInputStream(BufferedInputStream(input, STREAM_BUFFER_BYTES), 2)
        val probe = ByteArray(2)
        val read = pushback.read(probe, 0, 2)
        if (read > 0) pushback.unread(probe, 0, read)
        return if (read == 2 && isGzip(probe)) {
            BufferedInputStream(GZIPInputStream(pushback, STREAM_BUFFER_BYTES), STREAM_BUFFER_BYTES)
        } else {
            pushback
        }
    }
}
