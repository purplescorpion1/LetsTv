package com.letstv.app.data.remote

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * Counts bytes as they pass through and aborts before the caller can materialize an oversized
 * response. The check is on the decompressed side too, so a small gzip body cannot expand into a
 * multi-gigabyte playlist and exhaust the Android heap.
 */
internal class SizeLimitedInputStream(
    delegate: InputStream,
    private val limitBytes: Long,
    private val description: String,
) : FilterInputStream(delegate) {

    var bytesRead: Long = 0
        private set

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) count(1)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = super.read(buffer, offset, length)
        if (count > 0) count(count.toLong())
        return count
    }

    private fun count(amount: Long) {
        bytesRead += amount
        if (bytesRead > limitBytes) {
            throw PlaylistTooLargeException(description, limitBytes, bytesRead)
        }
    }
}

/** A playlist response exceeded the configured transfer or decoded-size ceiling. */
class PlaylistTooLargeException(
    description: String,
    val limitBytes: Long,
    val bytesRead: Long,
) : IOException(
    "The $description exceeded the ${formatBytes(limitBytes)} safety limit " +
        "(${formatBytes(bytesRead)} read). The server may be returning an HLS segment list, " +
        "an unbounded response, or a channel-list URL that points at the wrong Flask route.",
)

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576L -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1_048_576.0)
    bytes >= 1_024L -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1_024.0)
    else -> "$bytes bytes"
}
