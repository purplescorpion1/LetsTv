package com.letstv.app.data.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.util.Base64
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.mp4.PsshAtomUtil
import com.letstv.app.data.model.Channel
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * An ExoPlayer plus the DRM session manager it was built with. Both must outlive the surface but
 * not the screen, and [DrmSessionManager.release] is not always driven by the player when the
 * manager comes from a custom provider — so the pair is released together, explicitly.
 */
class ChannelPlayback internal constructor(
    val player: ExoPlayer,
    private val drmSessionManager: DrmSessionManager?,
    val sourceUrl: String,
    val playbackUrl: String,
    val mimeType: String?,
    val castMimeType: String? = mimeType,
) {
    fun release() {
        player.release()
        drmSessionManager?.release()
    }
}

/**
 * Builds a ready-to-play ExoPlayer from a parsed M3U channel, honouring the Kodi
 * `inputstream.adaptive` contract:
 *
 *  - `manifest_headers` go on manifest requests only, `stream_headers` on every request, and
 *    `http-referrer` / `http-origin` / `http-user-agent` on everything.
 *  - `manifest_type` forces the MIME so extension-less `/live/12345` URLs route correctly.
 *  - `license_type` + `license_key` build a real DRM session manager. An inline `kid:key` pair is
 *    served from a [LocalMediaDrmCallback] as a ClearKey JWK set; a URL is served by
 *    [HttpMediaDrmCallback] with the declared request headers.
 *
 * DASH manifests buy their DRM metadata from the MPD, and plenty of broadcasters advertise only
 * PlayReady even though the stream is CENC ClearKey (Channel 4's Yospace feed is one). A plain
 * [MediaItem.DrmConfiguration] can never match that manifest: media3 asks the manifest for a
 * scheme entry with the ClearKey UUID, finds none, and fails with DRM_SCHEME_UNSUPPORTED before
 * the key ever reaches the CDM. So the manager wraps the format and injects a synthesized ClearKey
 * PSSH built from the playlist keys — exactly the KID the MPD's PlayReady `mspr:kid` carries.
 */
object PlayerFactory {

    private const val DEFAULT_UA = "LetsTv/1.0 (Android)"

    /**
     * Creates a prepared-to-start player. The caller attaches its listener before calling
     * [androidx.media3.common.Player.prepare], so a fast source failure cannot arrive before the
     * error handler is installed.
     */
    suspend fun create(
        context: Context,
        channel: Channel,
        httpClient: OkHttpClient,
        subtitlesEnabled: Boolean = false,
        preferredSubtitleLanguage: String? = null,
        requestAudioFocus: Boolean = true,
    ): ChannelPlayback {
        val headers = mergedHeaders(channel)
        val userAgent = headers.entries
            .firstOrNull { it.key.equals("User-Agent", true) }
            ?.value
            ?: DEFAULT_UA
        val defaultHeaders = headers.filterKeys { !it.equals("User-Agent", true) }
        val manifestHeaders = channel.manifestHeaders.filterValues { it.isNotBlank() }

        // One client backs both the type probe, manifest resolver, and playback, so redirects and
        // session cookies are handled identically. Request headers are applied explicitly by each
        // transport.
        val declaredMime = mimeTypeFor(channel)
        val probed = if (declaredMime == null) {
            StreamTypeDetector.detectDetailed(httpClient, channel.url, headers)
        } else {
            DetectedStreamType(declaredMime, declaredMime)
        }
        val detectedMimeType = probed.media3MimeType
        val sampleAesMaterial = SampleAesKeys.materialFor(channel.licenseType, channel.licenseKey)
        val resolvedManifest = AdaptiveManifestResolver.resolve(
            client = httpClient,
            originalUrl = channel.url,
            headers = headers,
            manifestHeaders = manifestHeaders,
            mimeType = detectedMimeType,
            hasDrmConfiguration = hasDrmConfiguration(channel),
            sampleAesKeys = sampleAesMaterial,
        )
        val playbackUrl = resolvedManifest.url
        val mimeType = resolvedManifest.mimeType
        val castMimeType = mimeType ?: probed.castMimeType
        // A statically keyed HLS SAMPLE-AES stream keeps its URL but is rewrapped and decrypted on
        // the way to Media3; Media3's HLS parser has no SAMPLE-AES support of its own.
        val sampleAesSession = if (resolvedManifest.sampleAes && sampleAesMaterial != null) {
            val sessionHeaders = LinkedHashMap<String, String>()
            headers.forEach { (name, value) -> if (value.isNotBlank()) sessionHeaders[name] = value }
            if (sessionHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                sessionHeaders["User-Agent"] = userAgent
            }
            SampleAesSession(
                client = httpClient,
                rootUrl = playbackUrl,
                baseHeaders = sessionHeaders,
                extraManifestHeaders = manifestHeaders,
                material = sampleAesMaterial,
            )
        } else {
            null
        }

        return withContext(Dispatchers.Main.immediate) {
            val httpFactory = OkHttpDataSource.Factory(httpClient)
                .setUserAgent(userAgent)
                .setDefaultRequestProperties(defaultHeaders)

            val baseFactory = DefaultDataSource.Factory(context, httpFactory)
            val dataSourceFactory: DataSource.Factory = if (manifestHeaders.isEmpty()) {
                baseFactory
            } else {
                // `test:` URLs and RTSP never touch HTTP defaults; the resolver only adds the manifest
                // bag where Kodi would, so segments cannot inherit a header meant for the MPD.
                ResolvingDataSource.Factory(baseFactory) { spec ->
                    if (isManifestRequest(spec.uri, playbackUrl)) {
                        spec.withAdditionalHeaders(manifestHeaders)
                    } else {
                        spec
                    }
                }
            }

            // The SAMPLE-AES path decrypts in its own data source, so no DRM session manager is
            // installed: Media3 must see clear media, not a scheme it has no CDM for.
            val drm = if (sampleAesSession != null) {
                null
            } else {
                buildDrm(channel, baseFactory, headers, userAgent)
            }
            val effectiveDataSourceFactory: DataSource.Factory =
                if (sampleAesSession != null) {
                    SampleAesDataSource.Factory(sampleAesSession)
                } else {
                    dataSourceFactory
                }
            val mediaSourceFactory = DefaultMediaSourceFactory(effectiveDataSourceFactory)
            if (drm != null) {
                val manager = drm.manager
                mediaSourceFactory.setDrmSessionManagerProvider(DrmSessionManagerProvider { manager })
            }

            val itemUri = sampleAesSession?.rootUri() ?: playbackUrl
            val item = MediaItem.Builder()
                .setUri(itemUri)
                .setMediaId(channel.id)
                .apply { mimeType?.let { setMimeType(it) } }
                .build()

            // Decoder fallback matters on cheap IPTV boxes: when the first H.264 codec refuses the
            // stream, ExoPlayer walks the remaining hardware/software decoders instead of erroring out.
            val renderers = NextRenderersFactory(context)
            renderers.setEnableDecoderFallback(true)
            // Platform codecs remain first. The bundled FFmpeg renderers fill only the formats the
            // device cannot decode, so software fallback does not override a working hardware path.
            renderers.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

            // Highest supported quality is the default. Force-highest disables adaptive downgrade
            // selection, so a variant playlist cannot quietly start on a low-bitrate rendition.
            // Text tracks stay disabled until the viewer enables them; the preference is global and
            // survives a channel change.
            val initialTrackParameters = TrackSelectionParameters.Builder()
                .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                .setMaxVideoFrameRate(Int.MAX_VALUE)
                .setMaxVideoBitrate(Int.MAX_VALUE)
                .setForceLowestBitrate(false)
                .setForceHighestSupportedBitrate(true)
                .setSelectUndeterminedTextLanguage(true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
                .apply {
                    preferredSubtitleLanguage?.takeIf { it.isNotBlank() }
                        ?.let(::setPreferredTextLanguage)
                }
                .build()
            val trackSelector = DefaultTrackSelector(context, initialTrackParameters)

            val player = ExoPlayer.Builder(context, renderers)
                .setMediaSourceFactory(mediaSourceFactory)
                .setTrackSelector(trackSelector)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    // Request audio focus, so background music pauses instead of talking over the feed.
                    // Multiscreen extra streams pass false: one focused stream owns audio and the
                    // others are muted by volume, so two ExoPlayers never fight over focus.
                    requestAudioFocus,
                )
                .setHandleAudioBecomingNoisy(true)
                .build()
            player.setMediaItem(item)
            ChannelPlayback(
                player = player,
                drmSessionManager = drm?.manager,
                sourceUrl = channel.url,
                playbackUrl = playbackUrl,
                mimeType = mimeType,
                castMimeType = castMimeType,
            )
        }
    }

    private fun hasDrmConfiguration(channel: Channel): Boolean =
        channel.licenseType?.isNotBlank() == true ||
            channel.licenseKey?.isNotBlank() == true ||
            channel.licenseUrl?.isNotBlank() == true

    private fun mergedHeaders(channel: Channel): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        channel.headers.forEach { (key, value) -> if (value.isNotBlank()) out[key] = value }
        // Kodi treats stream_headers as request properties for the media, overriding the generic
        // VLC options when a provider sets both.
        channel.streamHeaders.forEach { (key, value) -> if (value.isNotBlank()) out[key] = value }
        return out
    }

    /** Manifest requests: the MPD/M3U8 itself and every child manifest, not the segments. */
    private fun isManifestRequest(uri: Uri, manifestUrl: String): Boolean {
        val raw = uri.toString()
        if (raw == manifestUrl) return true
        if (raw.substringBefore('?') == manifestUrl.substringBefore('?')) return true
        val path = uri.path?.lowercase() ?: return false
        return path.endsWith(".m3u8") ||
            path.endsWith(".m3u") ||
            path.endsWith(".mpd") ||
            path.endsWith(".ism") ||
            path.endsWith(".isml")
    }

    /**
     * `manifest_type` wins over the URL suffix, then the suffix decides. Kodi spells DASH as
     * `mpd` on the wire (see inputstream.adaptive's manifest types), not `dash`.
     */
    private fun mimeTypeFor(channel: Channel): String? {
        when (channel.manifestType?.lowercase()) {
            "hls", "m3u8" -> return MimeTypes.APPLICATION_M3U8
            "mpd", "dash" -> return MimeTypes.APPLICATION_MPD
            "ism", "isml", "smoothstreaming", "ss" -> return MimeTypes.APPLICATION_SS
            "rtsp" -> return MimeTypes.APPLICATION_RTSP
        }
        val path = Uri.parse(channel.url).path?.lowercase() ?: return null
        return when {
            path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            path.endsWith(".ism") || path.endsWith(".isml") -> MimeTypes.APPLICATION_SS
            path.endsWith(".mp4") || path.endsWith(".m4v") -> MimeTypes.APPLICATION_MP4
            path.endsWith(".webm") -> MimeTypes.APPLICATION_WEBM
            else -> null
        }
    }

    // ------------------------------------------------------------------------ DRM

    private class DrmSetup(val manager: DrmSessionManager)

    private fun buildDrm(
        channel: Channel,
        dataSourceFactory: DataSource.Factory,
        headers: Map<String, String>,
        userAgent: String,
    ): DrmSetup? {
        val declaredType = channel.licenseType?.lowercase().orEmpty()
        val rawKey = channel.licenseKey?.trim().orEmpty()
        val explicitUrl = channel.licenseUrl?.trim().orEmpty()

        // A bare `kid:key` (or comma-separated list) is ClearKey even when license_type is absent;
        // Kodi infers the scheme from the payload and providers rely on that.
        val clearKey = parseClearKey(rawKey)
        val licenceUrl = when {
            explicitUrl.startsWith("http://", true) || explicitUrl.startsWith("https://", true) ->
                explicitUrl
            rawKey.startsWith("http://", true) || rawKey.startsWith("https://", true) ->
                rawKey.substringBefore('|').trim()
            else -> null
        }

        if (clearKey == null && licenceUrl == null) return null

        val uuid: UUID = when {
            clearKey != null -> C.CLEARKEY_UUID
            declaredType.contains("clearkey") -> C.CLEARKEY_UUID
            declaredType.contains("playready") -> C.PLAYREADY_UUID
            else -> C.WIDEVINE_UUID
        }

        val callback: MediaDrmCallback
        var injected: ByteArray? = null

        if (clearKey != null) {
            callback = LocalMediaDrmCallback(jwkSet(clearKey))
            // Android's ClearKey CDM (frameworks/av .../clearkey/InitDataParser.cpp parsePssh)
            // requires a **version 1** atom with zero scheme data: it rejects anything else on the
            // EME version comparison, then checks readPosition + keyIdCount*16 == size - 4
            // (DataSize == 0). A version 0 pssh from buildPsshAtom(uuid, data) fails both and dies
            // as ERROR_DRM_CANNOT_HANDLE, so the KIDs go in the atom and the payload stays null.
            val keyIds = clearKey.map { bytesToUuid(it.first) }.toTypedArray()
            injected = PsshAtomUtil.buildPsshAtom(C.CLEARKEY_UUID, keyIds, null)
        } else {
            val url = licenceUrl ?: return null
            val http = HttpMediaDrmCallback(url, dataSourceFactory)
            headers.forEach { (key, value) ->
                if (key.isNotBlank() && value.isNotBlank()) http.setKeyRequestProperty(key, value)
            }
            http.setKeyRequestProperty("User-Agent", userAgent)
            // `license_key=url|Header=One&Header2=Two` — the pipe carries licence-server headers.
            channel.licenseHeaders.forEach { (key, value) ->
                if (key.isNotBlank() && value.isNotBlank()) http.setKeyRequestProperty(key, value)
            }
            callback = http
        }

        val delegate = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(uuid, FrameworkMediaDrm.DEFAULT_PROVIDER)
            // Live services rotate keys; multi-session keeps each track's request independent.
            .setMultiSession(true)
            .build(callback)

        val manager: DrmSessionManager = if (injected != null) {
            ClearKeySchemeInjector(delegate, injected)
        } else {
            delegate
        }
        return DrmSetup(manager)
    }

    /**
     * Adds a synthesized ClearKey PSSH to any format that already carries a DRM init block. The
     * delegate asks the DrmInitData for a scheme entry matching its UUID; without this addition a
     * PlayReady-only MPD yields "missing scheme data" and playback dies before the key request.
     */
    private class ClearKeySchemeInjector(
        private val delegate: DefaultDrmSessionManager,
        private val pssh: ByteArray,
    ) : DrmSessionManager by delegate {

        // The interface defaults are no-ops; unless the lifecycle is forwarded explicitly the
        // ExoMediaDrm is never acquired and getCryptoType() trips over a null CDM. DASH/HLS call
        // these from prepareSourceInternal(), before the first format is inspected.
        override fun prepare() {
            delegate.prepare()
        }

        override fun release() {
            delegate.release()
        }

        override fun setPlayer(playbackLooper: Looper, playerId: PlayerId) {
            delegate.setPlayer(playbackLooper, playerId)
        }

        override fun getCryptoType(format: Format): Int = delegate.getCryptoType(withClearKey(format))

        override fun acquireSession(
            eventDispatcher: DrmSessionEventListener.EventDispatcher?,
            format: Format,
        ): DrmSession? = delegate.acquireSession(eventDispatcher, withClearKey(format))

        private fun withClearKey(format: Format): Format {
            val existing = format.drmInitData ?: return format
            val mime = if (format.sampleMimeType?.startsWith("audio/") == true) {
                MimeTypes.AUDIO_MP4
            } else {
                MimeTypes.VIDEO_MP4
            }
            val schemes = ArrayList<DrmInitData.SchemeData>(existing.schemeDataCount + 1)
            schemes.add(DrmInitData.SchemeData(C.CLEARKEY_UUID, null, mime, pssh))
            for (i in 0 until existing.schemeDataCount) {
                val scheme = existing.get(i)
                if (!scheme.matches(C.CLEARKEY_UUID)) schemes.add(scheme)
            }
            val initData = DrmInitData(existing.schemeType ?: "cenc", schemes)
            return format.buildUpon().setDrmInitData(initData).build()
        }
    }

    /**
     * `kid:key` pairs, comma separated when a stream uses several keys. KIDs shorter than 16 bytes
     * are left-padded; the Android ClearKey CDM matches on the full 16-byte value.
     */
    private fun parseClearKey(raw: String): List<Pair<ByteArray, ByteArray>>? =
        ClearKeys.parse(raw)?.map { it.kid to it.key }

    /** The key response the ClearKey CDM consumes: a JWK set of octet keys. */
    private fun jwkSet(keys: List<Pair<ByteArray, ByteArray>>): ByteArray {
        val array = JSONArray()
        keys.forEach { (kid, key) ->
            array.put(
                JSONObject()
                    .put("kty", "oct")
                    .put("kid", b64url(kid))
                    .put("k", b64url(key)),
            )
        }
        return JSONObject()
            .put("keys", array)
            .put("type", "temporary")
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    /** Key ids travel as raw UUIDs inside a version 1 PSSH atom. */
    private fun bytesToUuid(bytes: ByteArray): UUID {
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        return UUID(buffer.long, buffer.long)
    }
}
