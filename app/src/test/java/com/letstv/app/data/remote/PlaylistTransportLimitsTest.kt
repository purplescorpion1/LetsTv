package com.letstv.app.data.remote

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistTransportLimitsTest {

    @Test
    fun abortsBeforeAnOversizedResponseCanBeMaterialized() {
        val source = ByteArrayInputStream(ByteArray(1_024) { 0x41 })
        val limited = SizeLimitedInputStream(source, 128, "playlist response")

        val error = assertThrows(PlaylistTooLargeException::class.java) {
            limited.read(ByteArray(1_024))
        }

        assertTrue(error.message.orEmpty().contains("safety limit"))
    }

    @Test
    fun appliesTheLimitAfterGzipExpansion() {
        val compressed = ByteArrayOutputStream().use { output ->
            GZIPOutputStream(output).use { gzip ->
                gzip.write(ByteArray(16_384) { 0x42 })
            }
            output.toByteArray()
        }
        val decoded = GzipHelper.wrap(ByteArrayInputStream(compressed))
        val limited = SizeLimitedInputStream(decoded, 1_024, "decoded playlist")

        assertThrows(PlaylistTooLargeException::class.java) {
            limited.read(ByteArray(16_384))
        }
    }
}
