package com.letstv.app.data.cast

import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.ClearKeys
import com.letstv.app.data.player.HlsAttributes
import com.letstv.app.data.player.SampleAesKeyMaterial
import com.letstv.app.data.player.SampleAesKeys
import com.letstv.app.data.player.SampleAesTag
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** The kinds of source the origin can republish for a receiver. */
enum class CastOriginKind {
    /** A DASH manifest, republished as HLS with explicit segment URLs. */
    DASH,

    /** An HLS playlist, relayed with the channel's own request headers. */
    HLS,

    /** A continuous MPEG-TS stream, segmented and republished as live HLS. */
    MPEGTS,

    /** A single media file, relayed byte for byte. */
    BYTES,
}

/** What the origin found when it looked at a source before handing it to a receiver. */
data class CastOriginInspection(
    val drmProtected: Boolean,
    val drmLabel: String?,
    val reachable: Boolean,
    /**
     * When inspecting an unknown/HLS source reveals a raw progressive container (such as a Stalker
     * `video/mp2t` stream), this carries the updated origin kind to switch to.
     */
    val resolvedKind: CastOriginKind? = null,
)

/**
 * The phone's cast origin: a small HTTP server the receiver pulls from.
 *
 * The receiver's own DASH client is the reason BBC One and Channel 4 died on the TV while the
 * phone played them. The origin moves that work to the phone, which already reads those
 * manifests correctly, and republishes the stream as HLS the receiver understands.
 */
class CastOrigin(
    private val client: OkHttpClient,
    private val log: (String) -> Unit,
    private val bindAddress: String? = null,
    private val onReleaseLocalStream: (suspend () -> Unit)? = null,
) {

    @Volatile
    private var server: CastOriginServer? = null

    @Volatile
    var baseUrl: String? = null
        private set

    val running: Boolean get() = server != null

    /** Starts the origin on the LAN address the receiver can reach. */
    @Synchronized
    fun start(): Boolean {
        if (server != null) return true
        val address = bindAddress ?: lanAddress()
        if (address == null) {
            log("origin: no LAN address found")
            return false
        }
        val instance = CastOriginServer(client, log)
        if (!instance.start(InetAddress.getByName(address))) return false
        server = instance
        baseUrl = "http://$address:${instance.port}"
        log("origin: ready at $baseUrl")
        return true
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
        baseUrl = null
    }

    /**
     * Publishes a source and returns the URL the receiver should load.
     *
     * Returns null when the origin could not be reached, which tells the caller to fall back to
     * handing the broadcaster URL straight to the receiver.
     */
    fun publish(
        kind: CastOriginKind,
        url: String,
        manifestHeaders: Map<String, String>,
        segmentHeaders: Map<String, String>,
        clearKeys: List<ClearKey> = emptyList(),
        sampleAesKiv: ByteArray? = null,
    ): String? {
        val instance = server ?: return null
        val base = baseUrl ?: return null
        val source = CastOriginServer.Source(url, manifestHeaders, segmentHeaders, clearKeys, sampleAesKiv)
        return when (kind) {
            CastOriginKind.DASH -> "$base/dash/${instance.registerDash(source)}.m3u8"
            CastOriginKind.HLS -> "$base/hls/${instance.registerHls(source)}.m3u8"
            CastOriginKind.MPEGTS -> "$base/ts/${instance.registerTs(source)}.m3u8"
            CastOriginKind.BYTES -> "$base/blob/${instance.registerBlob(url, segmentHeaders)}"
        }
    }

    /**
     * Publishes an adaptive stream through the app's unified MPEG-TS remuxer ([MuxedHlsSession]) as
     * a single-program HLS v3 playlist of keyframe-aligned `.ts` slices. Used as a compatibility
     * fallback when a receiver stalls on fMP4, split-audio renditions, or SSAI discontinuities.
     */
    fun publishMuxed(
        kind: CastOriginKind,
        url: String,
        manifestHeaders: Map<String, String>,
        segmentHeaders: Map<String, String>,
        clearKeys: List<ClearKey> = emptyList(),
        sampleAesKiv: ByteArray? = null,
    ): String? {
        val instance = server ?: return null
        val base = baseUrl ?: return null
        val source = CastOriginServer.Source(url, manifestHeaders, segmentHeaders, clearKeys, sampleAesKiv)
        return "$base/mux/${instance.registerMuxed(kind, source)}.m3u8"
    }

    /**
     * Relays a progressive resource (MP4, WebM, MP3, ...) byte for byte with the channel's request
     * headers, answering Range requests for televisions that seek. [contentType] overrides the
     * upstream response type when the broadcaster sends a generic one.
     */
    fun publishBytes(
        url: String,
        segmentHeaders: Map<String, String>,
        contentType: String?,
    ): String? {
        val instance = server ?: return null
        val base = baseUrl ?: return null
        return "$base/blob/${instance.registerBlob(url, segmentHeaders, contentTypeOverride = contentType)}"
    }

    /**
     * Publishes a progressive MPEG-TS relay that a DLNA renderer can pull directly. The serving
     * endpoint takes the source through [com.letstv.app.data.recording.HlsRecorder] or
     * [com.letstv.app.data.recording.SmoothStreamingRecorder] and streams the resulting transport
     * stream on the LAN address.
     */
    fun publishDlnaTs(source: DlnaRelaySource, contentType: String): String? {
        val instance = server ?: return null
        val base = baseUrl ?: return null
        return "$base/dlna/ts/${instance.registerDlnaRelay(DlnaRelaySpec(source, contentType))}.ts"
    }

    /** Whether a DLNA progressive-TS relay died early with a socket or upstream error. */
    fun isDlnaRelayFailed(url: String): Boolean {
        val instance = server ?: return false
        val id = url.substringAfter("/dlna/ts/", "")
            .substringBefore('?')
            .substringBefore('.')
            .takeIf { it.isNotBlank() }
            ?: return false
        return instance.isDlnaRelayFailed(id)
    }

    /**
     * Checks whether a headerless URL that [CastSourcePlanner] planned as `Direct` needs the phone
     * origin anyway — for example because it redirects across hosts, lacks receiver-readable CORS
     * headers (`Access-Control-Allow-Origin`), or serves extensionless raw MPEG-TS.
     *
     * Returns `null` when probing was inconclusive or the URL can be fetched directly.
     */
    suspend fun recommendRelayForDirect(url: String, mimeType: String?): CastOriginKind? =
        withContext(Dispatchers.IO) {
            val request = try {
                Request.Builder().url(url).get().build()
            } catch (_: Exception) {
                return@withContext null
            }
            try {
                val probeClient = client.newBuilder()
                    .callTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                probeClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val ct = response.header("Content-Type")
                    val acao = response.header("Access-Control-Allow-Origin")?.trim()
                    val redirectedHost = !response.request.url.host.equals(request.url.host, ignoreCase = true)
                    val lacksWildcardCors = acao != "*" && (acao.isNullOrBlank() || redirectedHost)
                    val prefixBuf = ByteArray(1024)
                    var prefixLen = 0
                    val source = response.body?.source()
                    if (source != null) {
                        while (prefixLen < prefixBuf.size) {
                            val read = source.read(prefixBuf, prefixLen, prefixBuf.size - prefixLen)
                            if (read <= 0) break
                            prefixLen += read
                        }
                    }
                    val prefix = if (prefixLen > 0) prefixBuf.copyOf(prefixLen) else ByteArray(0)
                    val progressive = detectProgressiveCastContentType(ct, prefix)
                    if (progressive == "video/mp2t") {
                        return@withContext CastOriginKind.MPEGTS
                    }
                    val text = prefix.toString(Charsets.UTF_8).trimStart('\uFEFF', '\u0000', ' ', '\t', '\r', '\n')
                    val isPlaylist = text.startsWith("#EXTM3U", ignoreCase = true) ||
                        castContentTypeOrNull(mimeType, url) == "application/x-mpegURL"
                    if (isPlaylist && (redirectedHost || lacksWildcardCors)) {
                        return@withContext CastOriginKind.HLS
                    }
                    if (progressive != null && lacksWildcardCors) {
                        return@withContext CastOriginKind.BYTES
                    }
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

    suspend fun resolveClearKeys(
        kind: CastOriginKind,
        url: String,
        manifestHeaders: Map<String, String>,
        segmentHeaders: Map<String, String>,
        clearKeyLicenseUrl: String,
        licenseHeaders: Map<String, String>,
    ): List<ClearKey> = withContext(Dispatchers.IO) {
        val kids = discoverKeyIds(kind, url, manifestHeaders, segmentHeaders)
        if (kids.isNotEmpty()) {
            val payload = JSONObject()
                .put("kids", JSONArray().apply {
                    kids.forEach { kid ->
                        put(Base64.getUrlEncoder().withoutPadding().encodeToString(kid))
                    }
                })
                .put("type", "temporary")
                .toString()
            val posted = postJson(clearKeyLicenseUrl, licenseHeaders, payload)
                ?.let { ClearKeys.parseJson(it) }
            if (!posted.isNullOrEmpty()) return@withContext posted
        }
        fetchManifest(clearKeyLicenseUrl, licenseHeaders)
            ?.let { ClearKeys.parseJson(it) }
            .orEmpty()
    }

    private fun discoverKeyIds(
        kind: CastOriginKind,
        url: String,
        manifestHeaders: Map<String, String>,
        segmentHeaders: Map<String, String>,
    ): List<ByteArray> {
        if (kind != CastOriginKind.DASH) return emptyList()
        val xml = fetchManifest(url, manifestHeaders) ?: return emptyList()
        val manifest = DashManifestParser.parse(xml, url) ?: return emptyList()
        val kids = ArrayList<ByteArray>()
        listOfNotNull(DashPlanner.selectVideo(manifest), DashPlanner.selectAudio(manifest))
            .forEach { rep ->
                val initUrl = rep.template?.let { template ->
                    DashPlanner.expandInitializationUrl(rep.baseUrl.ifBlank { manifest.baseUrl }, rep, template)
                } ?: return@forEach
                val bytes = fetchBytes(initUrl, segmentHeaders) ?: return@forEach
                val kid = CencDecryptor.defaultKeyId(bytes) ?: return@forEach
                if (kids.none { it.contentEquals(kid) }) kids.add(kid)
            }
        return kids
    }

    /**
     * Looks at a source before it is handed to a receiver.
     *
     * A DASH or HLS manifest that carries DRM declarations is checked against its own init
     * segment / key tags: the receiver cannot decrypt protected media, so a stream that really is
     * protected can only be republished in the clear - which the phone does when the channel
     * declares a ClearKey.
     */
    suspend fun inspect(
        kind: CastOriginKind,
        url: String,
        manifestHeaders: Map<String, String>,
        segmentHeaders: Map<String, String>,
        clearKeys: List<ClearKey> = emptyList(),
        relayedUrl: String? = null,
        sampleAesKiv: ByteArray? = null,
    ): CastOriginInspection = withContext(Dispatchers.IO) {
        if (kind == CastOriginKind.MPEGTS) {
            return@withContext inspectTs(relayedUrl)
        }
        if (kind == CastOriginKind.HLS) {
            return@withContext inspectHls(url, manifestHeaders, clearKeys, sampleAesKiv)
        }
        if (kind != CastOriginKind.DASH) return@withContext CastOriginInspection(false, null, true)
        val xml = fetchManifest(url, manifestHeaders) ?: return@withContext CastOriginInspection(
            drmProtected = false,
            drmLabel = null,
            reachable = false,
        )
        val manifest = DashManifestParser.parse(xml, url) ?: return@withContext CastOriginInspection(
            drmProtected = false,
            drmLabel = null,
            reachable = true,
        )
        if (!manifest.drm.declared) {
            return@withContext CastOriginInspection(false, null, true)
        }
        val label = drmLabel(manifest.drm.schemes)
        val initUrls = listOfNotNull(DashPlanner.selectVideo(manifest), DashPlanner.selectAudio(manifest))
            .mapNotNull { rep ->
                rep.template?.let { template ->
                    DashPlanner.expandInitializationUrl(rep.baseUrl.ifBlank { manifest.baseUrl }, rep, template)
                }
            }
            .distinct()
        val encrypted = initUrls.any { initUrl ->
            fetchBytes(initUrl, segmentHeaders)?.let { bytes -> hasEncryptionBox(bytes) } == true
        }
        // The phone can open a ClearKey stream itself, so it is republished in the clear.
        if (encrypted && clearKeys.isNotEmpty()) {
            return@withContext CastOriginInspection(false, null, true)
        }
        CastOriginInspection(encrypted, label, true)
    }

    private suspend fun inspectTs(relayedUrl: String?): CastOriginInspection {
        val id = relayedUrl?.substringAfter("/ts/")
            ?.substringBefore('/')
            ?.substringBefore('.')
            ?.takeIf { it.isNotBlank() }
            ?: return CastOriginInspection(false, null, true)
        val session = server?.tsSession(id) ?: return CastOriginInspection(false, null, true)
        var status = session.awaitInitialStatus()
        if (status == TsStreamSession.InitialStatus.CONFLICT && onReleaseLocalStream != null) {
            log("origin: upstream rejected concurrent stream; releasing local player and retrying")
            onReleaseLocalStream.invoke()
            kotlinx.coroutines.delay(250L)
            session.restart()
            status = session.awaitInitialStatus()
        }
        return CastOriginInspection(
            drmProtected = false,
            drmLabel = null,
            reachable = status == TsStreamSession.InitialStatus.READY,
        )
    }

    private suspend fun inspectHls(
        url: String,
        manifestHeaders: Map<String, String>,
        clearKeys: List<ClearKey>,
        sampleAesKiv: ByteArray?,
    ): CastOriginInspection {
        var sniff = sniffManifestOrMedia(url, manifestHeaders)
        if (sniff.conflict && onReleaseLocalStream != null) {
            log("origin: HLS probe hit upstream conflict; releasing local player and retrying")
            onReleaseLocalStream.invoke()
            kotlinx.coroutines.delay(250L)
            sniff = sniffManifestOrMedia(url, manifestHeaders)
        }
        val progressiveMime = sniff.progressiveMime
        if (progressiveMime != null) {
            val resolvedKind = if (progressiveMime == "video/mp2t") {
                CastOriginKind.MPEGTS
            } else {
                CastOriginKind.BYTES
            }
            return CastOriginInspection(false, null, true, resolvedKind = resolvedKind)
        }
        val body = sniff.body ?: return CastOriginInspection(false, null, false)
        val firstChild = firstHlsVariant(body, url)
        val firstAudio = firstHlsAudio(body, url)
        val childPlaylists = listOfNotNull(
            firstChild?.let { fetchManifest(it, manifestHeaders) },
            firstAudio?.takeIf { it != firstChild }?.let { fetchManifest(it, manifestHeaders) },
        )
        val playlistsToInspect = childPlaylists.ifEmpty { listOf(body) }
        val material = if (clearKeys.isNotEmpty() || sampleAesKiv != null) {
            SampleAesKeyMaterial(clearKeys, sampleAesKiv)
        } else {
            null
        }
        var unsupportedDrm: String? = null
        playlistsToInspect.forEach { playlist ->
            val hasMap = playlist.lineSequence().any { it.trim().startsWith("#EXT-X-MAP", ignoreCase = true) }
            playlist.lineSequence().forEach { raw ->
                val line = raw.trim()
                if (line.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                    line.startsWith("#EXT-X-SESSION-KEY", ignoreCase = true)
                ) {
                    val attrs = HlsAttributes.of(line)
                    val method = attrs["METHOD"]?.uppercase()
                    if (method == null || method == "NONE" || method == "AES-128") return@forEach
                    val label = hlsDrmLabel(line)
                    if (label == "Widevine" || label == "PlayReady") {
                        unsupportedDrm = unsupportedDrm ?: label
                        return@forEach
                    }
                    if (hasMap && clearKeys.isNotEmpty()) {
                        return@forEach
                    }
                    val keyFormat = attrs["KEYFORMAT"]
                    val uri = attrs["URI"]
                    val iv = attrs["IV"]
                    if (SampleAesKeys.isSampleAesMethod(method) ||
                        SampleAesKeys.isFairPlayKeyFormat(keyFormat, uri)
                    ) {
                        val tag = SampleAesTag(method, keyFormat, uri, iv, hasMap)
                        if (SampleAesKeys.canDecrypt(tag, material)) {
                            return@forEach
                        }
                    }
                    unsupportedDrm = unsupportedDrm ?: label
                }
            }
        }
        val drm = unsupportedDrm ?: return CastOriginInspection(false, null, true)
        return CastOriginInspection(true, drm, true)
    }

    private fun firstHlsAudio(playlist: String, baseUrl: String): String? {
        playlist.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) {
                val attrs = HlsAttributes.of(line)
                if (attrs["TYPE"]?.equals("AUDIO", ignoreCase = true) == true) {
                    val uri = attrs["URI"]?.trim()?.takeIf { it.isNotEmpty() }
                    if (uri != null) return DashPlanner.resolveUrl(baseUrl, uri)
                }
            }
        }
        return null
    }

    private fun firstHlsVariant(playlist: String, baseUrl: String): String? {
        var expectUri = false
        playlist.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) expectUri = true
                return@forEach
            }
            if (expectUri) {
                return DashPlanner.resolveUrl(baseUrl, line)
            }
        }
        return null
    }

    private fun hlsAttr(line: String, key: String): String? {
        val match = Regex("""$key=([^,\s]+|"[^"]*")""", RegexOption.IGNORE_CASE).find(line)
        return match?.groupValues?.getOrNull(1)?.trim('"')
    }

    private fun hlsDrmLabel(line: String): String {
        val lower = line.lowercase()
        return when {
            lower.contains("edef8ba9") || lower.contains("widevine") -> "Widevine"
            lower.contains("9a04f079") || lower.contains("playready") -> "PlayReady"
            lower.contains("streamingkeydelivery") || lower.contains("fairplay") -> "FairPlay"
            lower.contains("e2719d58") || lower.contains("clearkey") -> "ClearKey"
            else -> "DRM"
        }
    }

    private fun drmLabel(schemes: List<String>): String? = when {
        schemes.any { it.contains("edef8ba9", true) } -> "Widevine"
        schemes.any { it.contains("9a04f079", true) } -> "PlayReady"
        schemes.any { it.contains("e2719d58", true) } -> "ClearKey"
        schemes.isNotEmpty() -> "DRM"
        else -> null
    }

    private fun postJson(url: String, headers: Map<String, String>, json: String): String? {
        val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
        }.post(body).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** A protected init segment carries the encryption box inside the track header. */
    private fun hasEncryptionBox(bytes: ByteArray): Boolean {
        val text = String(bytes, Charsets.ISO_8859_1)
        return text.contains("tenc") || text.contains("encv") || text.contains("enca")
    }

    private data class SniffResult(
        val body: String? = null,
        val progressiveMime: String? = null,
        val conflict: Boolean = false,
    )

    private fun sniffManifestOrMedia(url: String, headers: Map<String, String>): SniffResult {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
        }.get().build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val conflict = response.code in setOf(401, 403, 429, 458, 503)
                    return SniffResult(conflict = conflict)
                }
                val contentType = response.header("Content-Type")
                val body = response.body ?: return SniffResult(conflict = true)
                val source = body.source()
                val probeBuf = ByteArray(1024)
                var probeLen = 0
                while (probeLen < probeBuf.size) {
                    val read = source.read(probeBuf, probeLen, probeBuf.size - probeLen)
                    if (read <= 0) break
                    probeLen += read
                }
                if (probeLen == 0) return SniffResult(conflict = true)
                val prefix = probeBuf.copyOf(probeLen)
                val progressive = detectProgressiveCastContentType(contentType, prefix)
                if (progressive != null) {
                    return SniffResult(progressiveMime = progressive)
                }
                val out = java.io.ByteArrayOutputStream()
                out.write(prefix)
                val buf = ByteArray(16_384)
                while (out.size() < MAX_MANIFEST_BYTES) {
                    val read = source.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
                SniffResult(body = String(out.toByteArray(), Charsets.UTF_8))
            }
        } catch (_: Exception) {
            SniffResult()
        }
    }

    private fun fetchManifest(url: String, headers: Map<String, String>): String? {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
        }.get().build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                val source = response.body?.source() ?: return null
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16_384)
                var checkedMagic = false
                while (out.size() < MAX_MANIFEST_BYTES) {
                    val read = source.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    if (!checkedMagic && out.size() >= 512) {
                        checkedMagic = true
                        if (detectProgressiveCastContentType(contentType, out.toByteArray()) != null) {
                            return null
                        }
                    }
                }
                val bytes = out.toByteArray()
                if (!checkedMagic && detectProgressiveCastContentType(contentType, bytes) != null) return null
                String(bytes, Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchBytes(url: String, headers: Map<String, String>): ByteArray? {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
            }
        }.get().build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.bytes()
            }
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024

        /**
         * The address the receiver can reach. A private address is what a phone on the same
         * network hands out; a carrier-grade address cannot be routed to from the television.
         */
        fun lanAddress(): String? {
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
                ?: return null
            val candidates = ArrayList<Pair<String, Inet4Address>>()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isAnyLocalAddress) {
                        candidates.add(networkInterface.name to address)
                    }
                }
            }
            val private = candidates.filter { (_, address) ->
                val host = address.hostAddress.orEmpty()
                host.startsWith("192.168.") ||
                    host.startsWith("10.") ||
                    (host.startsWith("172.") && host.split('.').getOrNull(1)?.toIntOrNull()?.let {
                        it in 16..31
                    } == true)
            }
            val pool = private.ifEmpty { candidates }
            val preferred = pool.firstOrNull { (name, _) ->
                name.contains("wlan", true) || name.contains("wifi", true) || name.contains("eth", true)
            }
            return (preferred ?: pool.firstOrNull())?.second?.hostAddress
        }
    }
}

/** How a channel should reach the receiver. */
sealed interface CastSourcePlan {

    /** The broadcaster URL is handed to the receiver unchanged. */
    data class Direct(val url: String) : CastSourcePlan

    /** The phone republishes the stream and the receiver pulls from the phone. */
    data class Relayed(val url: String, val kind: CastOriginKind) : CastSourcePlan

    /** The receiver cannot play this source at all. */
    data class Rejected(val reason: String) : CastSourcePlan
}

/**
 * Chooses how a channel reaches the receiver.
 *
 * DASH always goes through the phone: the receiver's DASH client resolves the live segment
 * window with older rules than the phone's, and a stream the phone plays fine is the one the
 * receiver gets wrong. Everything else is handed over directly unless the channel carries
 * request headers the receiver cannot send.
 */
object CastSourcePlanner {

    fun plan(
        mimeType: String?,
        url: String,
        manifestHeaders: Map<String, String>,
        segmentHeaders: Map<String, String>,
        origin: CastOrigin?,
        clearKeys: List<ClearKey> = emptyList(),
        sampleAesKiv: ByteArray? = null,
    ): CastSourcePlan {
        val normalized = mimeType?.trim()?.lowercase()
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        if (normalized == "application/rtsp" || normalized == "rtsp" || path.startsWith("rtsp://")) {
            return CastSourcePlan.Rejected(
                "RTSP streams can't be sent to the default Cast receiver",
            )
        }
        val isDash = normalized == "application/dash+xml" || path.endsWith(".mpd")
        if (isDash) {
            val relayed = origin?.publish(
                CastOriginKind.DASH,
                url,
                manifestHeaders,
                segmentHeaders,
                clearKeys,
                sampleAesKiv,
            )
            return if (relayed != null) {
                CastSourcePlan.Relayed(relayed, CastOriginKind.DASH)
            } else {
                CastSourcePlan.Direct(url)
            }
        }
        val isSmooth = normalized == "application/vnd.ms-sstr+xml" || path.endsWith(".ism") ||
            path.endsWith(".isml")
        if (isSmooth) return CastSourcePlan.Direct(url)

        val detected = castContentTypeOrNull(mimeType, url)
        if (detected == "video/mp2t") {
            val relayed = origin?.publish(
                CastOriginKind.MPEGTS,
                url,
                manifestHeaders,
                segmentHeaders,
                clearKeys,
                sampleAesKiv,
            )
            return if (relayed != null) {
                CastSourcePlan.Relayed(relayed, CastOriginKind.MPEGTS)
            } else {
                CastSourcePlan.Direct(url)
            }
        }

        if (manifestHeaders.isNotEmpty() || segmentHeaders.isNotEmpty() ||
            clearKeys.isNotEmpty() || sampleAesKiv != null
        ) {
            val kind = if (detected == null || detected == "application/x-mpegURL" || path.endsWith(".m3u8") || path.endsWith(".m3u")) {
                CastOriginKind.HLS
            } else {
                CastOriginKind.BYTES
            }
            val relayed = origin?.publish(kind, url, manifestHeaders, segmentHeaders, clearKeys, sampleAesKiv)
            if (relayed != null) return CastSourcePlan.Relayed(relayed, kind)
        }
        return CastSourcePlan.Direct(url)
    }

    /**
     * Canonical Cast content type for a relayed stream: DASH, HLS, and segmented MPEG-TS are all
     * served as HLS (`application/x-mpegURL`), whereas byte-relayed media keeps its original
     * content type.
     */
    fun relayedMimeType(
        kind: CastOriginKind,
        originalMimeType: String?,
        originalUrl: String,
    ): String? = when (kind) {
        CastOriginKind.DASH, CastOriginKind.HLS, CastOriginKind.MPEGTS -> DEFAULT_CAST_CONTENT_TYPE
        CastOriginKind.BYTES -> castContentTypeOrNull(originalMimeType, originalUrl) ?: originalMimeType
    }
}
