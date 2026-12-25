package com.letstv.app.data.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Serves the opaque `letstv-sa://resource/<id>` URIs of one [SampleAesSession] to Media3.
 *
 * Media3 only ever sees these synthetic URIs: the playlist text it parses was rewritten by the
 * session and names nothing else, so every manifest, key, init and segment request lands here
 * and is fetched with the channel's headers and decrypted in memory.
 */
@UnstableApi
internal class SampleAesDataSource(
    private val session: SampleAesSession,
) : DataSource {

    private var listener: TransferListener? = null
    private var currentSpec: DataSpec? = null
    private var bytes: ByteArray? = null
    private var position: Int = 0
    private var limit: Int = 0
    private var openUri: android.net.Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listener = transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        if (uri.lastPathSegment.isNullOrBlank()) {
            throw IOException("SAMPLE-AES resource id missing")
        }
        listener?.onTransferInitializing(this, dataSpec, true)
        val generated = session.loadFromUri(uri.toString())
        val total = generated.size.toLong()
        val start = dataSpec.position
        if (start < 0 || start > total) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        val available = total - start
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            available
        } else {
            minOf(dataSpec.length, available)
        }
        bytes = generated
        position = start.toInt()
        limit = (start + length).toInt()
        currentSpec = dataSpec
        openUri = uri
        listener?.onTransferStart(this, dataSpec, true)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val data = bytes ?: return C.RESULT_END_OF_INPUT
        if (length == 0) return 0
        val remaining = limit - position
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val count = minOf(length, remaining)
        System.arraycopy(data, position, buffer, offset, count)
        position += count
        currentSpec?.let { spec -> listener?.onBytesTransferred(this, spec, true, count) }
        return count
    }

    override fun getUri(): android.net.Uri? = openUri

    override fun close() {
        val spec = currentSpec
        if (spec != null) listener?.onTransferEnd(this, spec, true)
        bytes = null
        position = 0
        limit = 0
        openUri = null
        currentSpec = null
    }

    @UnstableApi
    class Factory(private val session: SampleAesSession) : DataSource.Factory {
        override fun createDataSource(): DataSource = SampleAesDataSource(session)
    }
}
