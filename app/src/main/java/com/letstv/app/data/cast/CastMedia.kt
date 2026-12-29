package com.letstv.app.data.cast

import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.letstv.app.data.player.ClearKey

/**
 * Content type the Default Media Receiver accepts when the phone cannot tell what the stream is.
 *
 * The receiver answers a content type it does not know with `INVALID_REQUEST` (status 2001) and
 * plays nothing, so `application/octet-stream` never leaves the phone. HLS is the last-resort
 * value: live IPTV manifests are overwhelmingly HLS, and a wrong guess fails loudly with a
 * `LOAD_FAILED` the viewer can read instead of a silent rejection.
 */
const val DEFAULT_CAST_CONTENT_TYPE = "application/x-mpegURL"

/** Everything the receiver needs to pull one channel, resolved on the phone side first. */
data class CastMediaRequest(
    val url: String,
    val mimeType: String?,
    val title: String,
    val subtitle: String?,
    val live: Boolean,
    /** Headers the manifest request carries, mirroring the local player's manifest bag. */
    val manifestHeaders: Map<String, String> = emptyMap(),
    /** Headers every media request carries, mirroring the local player's stream bag. */
    val segmentHeaders: Map<String, String> = emptyMap(),
    /**
     * The ClearKey pairs the channel declares. The receiver cannot use them; the phone opens the
     * stream with them and republishes it in the clear.
     */
    val clearKeys: List<ClearKey> = emptyList(),
    /** Optional FairPlay/SAMPLE-AES presentation key IV (`kid:key:iv` or 32-byte `key||iv`). */
    val sampleAesKiv: ByteArray? = null,
    /** Optional ClearKey licence server URL when `license_type=clearkey` points at an endpoint. */
    val clearKeyLicenseUrl: String? = null,
    /** Headers sent when querying [clearKeyLicenseUrl]. */
    val licenseHeaders: Map<String, String> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean =
        other is CastMediaRequest && url == other.url && mimeType == other.mimeType &&
            title == other.title && subtitle == other.subtitle && live == other.live &&
            manifestHeaders == other.manifestHeaders && segmentHeaders == other.segmentHeaders &&
            clearKeys == other.clearKeys &&
            (sampleAesKiv?.contentEquals(other.sampleAesKiv) ?: (other.sampleAesKiv == null)) &&
            clearKeyLicenseUrl == other.clearKeyLicenseUrl && licenseHeaders == other.licenseHeaders

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + (mimeType?.hashCode() ?: 0)
        result = 31 * result + title.hashCode()
        result = 31 * result + (subtitle?.hashCode() ?: 0)
        result = 31 * result + live.hashCode()
        result = 31 * result + manifestHeaders.hashCode()
        result = 31 * result + segmentHeaders.hashCode()
        result = 31 * result + clearKeys.hashCode()
        result = 31 * result + (sampleAesKiv?.contentHashCode() ?: 0)
        result = 31 * result + (clearKeyLicenseUrl?.hashCode() ?: 0)
        result = 31 * result + licenseHeaders.hashCode()
        return result
    }
}

/** The casting protocol a chooser entry belongs to. */
enum class CastProtocol { CHROMECAST, DLNA }

/** A compatible Cast or DLNA route as shown in the device chooser. */
data class CastDeviceOption(
    val id: String,
    val name: String,
    val description: String,
    val enabled: Boolean,
    val connecting: Boolean,
    val selected: Boolean,
    val protocol: CastProtocol = CastProtocol.CHROMECAST,
)

/**
 * Snapshot of the cast subsystem for the player chrome. [castActive] covers a started (or
 * resumed) session; [connectingDeviceName] covers the dial/launch window before it starts;
 * [playing] is the receiver's own confirmation that the channel is running on the TV.
 */
data class CastUiState(
    val available: Boolean = false,
    val devices: List<CastDeviceOption> = emptyList(),
    val connectedDeviceName: String? = null,
    val connectingDeviceName: String? = null,
    val playing: Boolean = false,
    val error: String? = null,
    /** Incremented when an upstream single-connection stream asks the phone player to yield early. */
    val releaseLocalStreamToken: Int = 0,
) {
    val castActive: Boolean get() = connectedDeviceName != null
    val busy: Boolean get() = connectingDeviceName != null
}

/**
 * Process-wide latch read by `MainActivity.dispatchKeyEvent`: while a cast session is running the
 * volume keys are swallowed at the activity boundary so the system cannot route them to the
 * receiver (and no local volume change leaks into a remote-volume provider either).
 */
object CastVolumeGuard {
    @Volatile
    var castActive: Boolean = false
}

/**
 * Content type for a Kodi `manifest_type` hint. The playlist's own declaration beats a URL
 * suffix - `/live/12345` carries no extension but the entry still says `hls`.
 */
fun manifestContentType(manifestType: String?): String? = when (manifestType?.trim()?.lowercase()) {
    "hls", "m3u8", "m3u" -> "application/x-mpegURL"
    "mpd", "dash" -> "application/dash+xml"
    "ism", "isml", "smoothstreaming", "ss" -> "application/vnd.ms-sstr+xml"
    else -> null
}

/**
 * Canonical Cast content type for the resolved channel, or null when neither the MIME type nor
 * the URL says what the stream is. The Default Media Receiver expects the streaming formats
 * spelled exactly as below; the phone-side Media3 MIME (for example `application/x-mpegURL`) is
 * already the receiver's dialect, so only the alias spellings and extension fallbacks need
 * normalising.
 */
fun castContentTypeOrNull(mimeType: String?, url: String): String? {
    val mime = mimeType?.trim()?.lowercase().orEmpty()
    when (mime) {
        "application/x-mpegurl",
        "application/vnd.apple.mpegurl",
        "audio/mpegurl",
        "application/mpegurl",
        -> return "application/x-mpegURL"
        "application/dash+xml" -> return "application/dash+xml"
        "application/vnd.ms-sstr+xml" -> return "application/vnd.ms-sstr+xml"
        "application/sdp" -> return "application/sdp"
        "video/mp4",
        "video/x-m4v",
        "audio/mp4",
        "audio/aac",
        "audio/mpeg",
        "video/webm",
        "audio/webm",
        "video/x-matroska",
        "video/mp2t",
        -> return mime
    }
    if (mime.startsWith("video/") || mime.startsWith("audio/")) return mime

    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        path.endsWith(".m3u8") || path.endsWith(".m3u") -> "application/x-mpegURL"
        path.endsWith(".mpd") -> "application/dash+xml"
        path.endsWith(".ism") || path.endsWith(".isml") -> "application/vnd.ms-sstr+xml"
        path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
        path.endsWith(".webm") -> "video/webm"
        path.endsWith(".mkv") -> "video/x-matroska"
        path.endsWith(".ts") || path.endsWith(".m2ts") -> "video/mp2t"
        path.endsWith(".mp3") -> "audio/mpeg"
        path.endsWith(".aac") -> "audio/aac"
        path.endsWith(".sdp") -> "application/sdp"
        else -> null
    }
}

/**
 * Canonical Cast content type for the resolved channel. Falls back to
 * [DEFAULT_CAST_CONTENT_TYPE] instead of a type the receiver would reject outright.
 */
fun castContentType(mimeType: String?, url: String): String =
    castContentTypeOrNull(mimeType, url) ?: DEFAULT_CAST_CONTENT_TYPE

/**
 * Classifies a non-adaptive HTTP stream response when [com.letstv.app.data.player.StreamTypeDetector]
 * did not recognise an adaptive manifest (e.g. extensionless MPEG-TS or MP4 IPTV endpoints).
 */
fun detectProgressiveCastContentType(contentType: String?, prefix: ByteArray): String? {
    val text = prefix.toString(Charsets.UTF_8)
        .trimStart('\uFEFF', '\u0000', ' ', '\t', '\r', '\n')
    if (text.startsWith("#EXTM3U", ignoreCase = true) ||
        text.contains("<MPD", ignoreCase = true) ||
        text.contains("<SmoothStreamingMedia", ignoreCase = true)
    ) {
        return null
    }
    val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    if (mime.isNotEmpty() && mime != "application/octet-stream" && mime != "binary/octet-stream") {
        castContentTypeOrNull(mime, "")
            ?.takeIf { it.startsWith("video/") || it.startsWith("audio/") }
            ?.let { return it }
    }
    if (prefix.size >= 8 &&
        ((prefix[4] == 'f'.code.toByte() &&
            prefix[5] == 't'.code.toByte() &&
            prefix[6] == 'y'.code.toByte() &&
            prefix[7] == 'p'.code.toByte()) ||
            (prefix[4] == 's'.code.toByte() &&
                prefix[5] == 't'.code.toByte() &&
                prefix[6] == 'y'.code.toByte() &&
                prefix[7] == 'p'.code.toByte()) ||
            (prefix[4] == 's'.code.toByte() &&
                prefix[5] == 'i'.code.toByte() &&
                prefix[6] == 'd'.code.toByte() &&
                prefix[7] == 'x'.code.toByte()) ||
            (prefix[4] == 'm'.code.toByte() &&
                prefix[5] == 'o'.code.toByte() &&
                prefix[6] == 'o'.code.toByte() &&
                prefix[7] == 'f'.code.toByte()))
    ) {
        return "video/mp4"
    }
    if (prefix.size >= 4 &&
        prefix[0] == 0x1A.toByte() &&
        prefix[1] == 0x45.toByte() &&
        prefix[2] == 0xDF.toByte() &&
        prefix[3] == 0xA3.toByte()
    ) {
        return "video/webm"
    }
    // ADTS AAC frames (including optional leading ID3v2 header).
    val adtsOffset = com.letstv.app.data.player.SampleAesAdtsDecryptor.skipId3(prefix, 0)
    if (adtsOffset + 1 < prefix.size &&
        (prefix[adtsOffset].toInt() and 0xFF) == 0xFF &&
        (prefix[adtsOffset + 1].toInt() and 0xF6) == 0xF0
    ) {
        return "audio/aac"
    }
    // MPEG-TS packets are 188 bytes starting with sync byte 0x47. Check both aligned byte 0 and
    // a 3-packet sync scan in case the response joined mid-packet or had leading padding.
    if (prefix.isNotEmpty() && prefix[0] == 0x47.toByte()) {
        if (prefix.size < 189 || prefix[188] == 0x47.toByte()) {
            return "video/mp2t"
        }
    }
    if (MpegTsSegmenter.findSyncOffset(prefix) >= 0) {
        return "video/mp2t"
    }
    return null
}

/**
 * Live IPTV transports are live even when EPG has no matching programme. Adaptive manifests
 * (HLS/DASH/SmoothStreaming) are live by convention in this app; progressive MP4 stays VOD unless
 * the guide explicitly marks the channel live now.
 */
fun isLiveCastStream(liveNow: Boolean, mimeType: String?, url: String): Boolean {
    if (liveNow) return true
    val mime = mimeType?.trim()?.lowercase().orEmpty()
    if (mime == "application/x-mpegurl" ||
        mime == "application/vnd.apple.mpegurl" ||
        mime == "audio/mpegurl" ||
        mime == "application/mpegurl" ||
        mime == "application/dash+xml" ||
        mime == "application/vnd.ms-sstr+xml" ||
        mime == "video/mp2t"
    ) {
        return true
    }
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return path.endsWith(".m3u8") ||
        path.endsWith(".m3u") ||
        path.endsWith(".mpd") ||
        path.endsWith(".ism") ||
        path.endsWith(".isml") ||
        path.endsWith(".ts") ||
        path.endsWith(".m2ts")
}

/** Builds the Cast `MediaInfo` JSON payload handed to the receiver's load request. */
fun buildCastMediaInfo(request: CastMediaRequest): MediaInfo {
    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_TV_SHOW).apply {
        putString(MediaMetadata.KEY_TITLE, request.title)
        request.subtitle?.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
    }
    return MediaInfo.Builder(request.url)
        .setContentUrl(request.url)
        .setContentType(castContentType(request.mimeType, request.url))
        .setStreamType(if (request.live) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
        .setMetadata(metadata)
        .build()
}
