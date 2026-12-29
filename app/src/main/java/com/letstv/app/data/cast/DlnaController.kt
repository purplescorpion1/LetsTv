package com.letstv.app.data.cast

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Android 17 (API 37) gates local network traffic behind `ACCESS_LOCAL_NETWORK`. SSDP discovery
 * and the HTTP/SOAP calls to a television on the LAN — and the television pulling the origin
 * server — need the permission at runtime. Older Android versions grant LAN access implicitly.
 */
object LocalNetworkAccess {
    const val PERMISSION = android.Manifest.permission.ACCESS_LOCAL_NETWORK
    const val DENIED_MESSAGE =
        "Allow Nearby devices access so LetsTv can find DLNA TVs on this Wi-Fi network."

    fun required(): Boolean = Build.VERSION.SDK_INT >= 37

    fun granted(context: Context): Boolean =
        !required() || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
}

/** Snapshot of the DLNA backend, merged into [CastUiState] by [CastController]. */
internal data class DlnaState(
    val available: Boolean = true,
    val devices: List<DlnaRenderer> = emptyList(),
    val connectingId: String? = null,
    val connectingName: String? = null,
    val connectedId: String? = null,
    val connectedName: String? = null,
    val playing: Boolean = false,
    val error: String? = null,
)

/**
 * DLNA/UPnP MediaRenderer discovery and playback alongside the Google Cast path.
 *
 * Discovery is an SSDP M-SEARCH for `MediaRenderer` targets; a renderer's device description gives
 * the AVTransport control URL. Playback is the standard `SetAVTransportURI` + `Play` pair with a
 * DIDL-Lite item pointing at a URL served by [CastOrigin]. The origin does the work the TV cannot:
 * channel headers, ClearKey/SAMPLE-AES/AES-128 decryption, DASH/MPEG-TS republishing, and a
 * progressive MPEG-TS relay for televisions whose DLNA player does not list HLS.
 *
 * Google Cast devices never touch this class; [CastController] keeps the two state machines
 * separate and only merges their snapshots for the chooser.
 */
internal class DlnaController(
    context: Context,
    httpClient: OkHttpClient,
    private val origin: CastOrigin,
    private val resolver: CastSourceResolver,
    private val onActiveChanged: (Boolean) -> Unit = {},
) {

    companion object {
        const val DEVICE_ID_PREFIX = "dlna:"

        private const val TAG = "LetsTvDlna"
        private const val START_TIMEOUT_MS = 7_000L
        private const val POLL_START_MS = 600L
        private const val POLL_ACTIVE_MS = 1_500L
        private const val EARLY_FAILOVER_WINDOW_MS = 20_000L
        private const val MAX_POLL_ERRORS = 4
        private const val PLAY_ATTEMPTS = 3
        private const val PLAY_RETRY_DELAY_MS = 350L
        private const val DISCOVERY_ROUND_MS = 2_500L
        private const val DISCOVERY_TIMEOUT_MS = 2_200L
        private const val DEVICE_STALE_MS = 45_000L
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val controlClient = httpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .build()
    private val soap = UpnpSoapClient(controlClient) { message -> Log.i(TAG, message) }

    private val lock = Any()
    private val discovered = LinkedHashMap<String, DlnaRenderer>()
    private val lastSeen = HashMap<String, Long>()
    private val sinkCache = HashMap<String, List<DlnaProtocolEntry>>()
    private var discoveryJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var connectJob: Job? = null
    private var monitorJob: Job? = null
    private var activeRenderer: DlnaRenderer? = null
    private var generation = 0

    private val _state = MutableStateFlow(DlnaState())
    val state: StateFlow<DlnaState> = _state.asStateFlow()

    // ------------------------------------------------------------------ discovery

    fun startDiscovery() {
        if (!LocalNetworkAccess.granted(appContext)) {
            _state.update { it.copy(error = LocalNetworkAccess.DENIED_MESSAGE) }
            return
        }
        synchronized(lock) {
            if (discoveryJob?.isActive == true) return
            if (_state.value.error == LocalNetworkAccess.DENIED_MESSAGE) {
                _state.update { it.copy(error = null) }
            }
            acquireMulticastLockLocked()
            discoveryJob = scope.launch { discoveryLoop() }
        }
    }

    fun stopDiscovery() {
        synchronized(lock) {
            discoveryJob?.cancel()
            discoveryJob = null
            releaseMulticastLockLocked()
        }
    }

    /** Re-arms discovery right away (the Search button in the chooser). */
    fun searchForDevices() {
        if (!LocalNetworkAccess.granted(appContext)) {
            _state.update { it.copy(error = LocalNetworkAccess.DENIED_MESSAGE) }
            return
        }
        synchronized(lock) {
            discoveryJob?.cancel()
            if (_state.value.error == LocalNetworkAccess.DENIED_MESSAGE) {
                _state.update { it.copy(error = null) }
            }
            acquireMulticastLockLocked()
            discoveryJob = scope.launch { discoveryLoop() }
        }
    }

    fun reportPermissionMissing() {
        _state.update { it.copy(error = LocalNetworkAccess.DENIED_MESSAGE) }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    private fun acquireMulticastLockLocked() {
        if (multicastLock?.isHeld == true) return
        runCatching {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicastLock = wifi.createMulticastLock("LetsTvDlna").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseMulticastLockLocked() {
        runCatching { multicastLock?.let { if (it.isHeld) it.release() } }
        multicastLock = null
    }

    private suspend fun discoveryLoop() {
        while (currentCoroutineContext().isActive) {
            try {
                val responses = SsdpDiscovery.search(
                    timeoutMs = DISCOVERY_TIMEOUT_MS,
                    log = { message -> Log.d(TAG, message) },
                )
                val now = System.currentTimeMillis()
                val locations = responses.mapNotNull { it.location }.distinct()
                var changed = false
                locations.forEach { location ->
                    synchronized(lock) { lastSeen[location] = now }
                    val renderer = fetchRenderer(location) ?: return@forEach
                    synchronized(lock) {
                        val previous = discovered[renderer.id]
                        if (previous != renderer) {
                            discovered[renderer.id] = renderer
                            changed = true
                        }
                    }
                    Log.i(TAG, "renderer ${renderer.friendlyName} (${renderer.avTransportControlUrl})")
                }
                changed = pruneStaleDevices(now) || changed
                if (changed) publishDevices()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.d(TAG, "discovery round failed: ${failure.message}")
            }
            delay(DISCOVERY_ROUND_MS)
        }
    }

    private fun pruneStaleDevices(now: Long): Boolean {
        synchronized(lock) {
            val stale = discovered.values.filter { renderer ->
                val seen = lastSeen[renderer.location] ?: return@filter false
                now - seen > DEVICE_STALE_MS
            }
            if (stale.isEmpty()) return false
            stale.forEach { renderer ->
                discovered.remove(renderer.id)
                lastSeen.remove(renderer.location)
                sinkCache.remove(renderer.id)
            }
            return true
        }
    }

    private fun publishDevices() {
        val devices = synchronized(lock) { discovered.values.sortedBy { it.friendlyName.lowercase() } }
        _state.update { it.copy(devices = devices) }
    }

    private suspend fun fetchRenderer(location: String): DlnaRenderer? = withContext(Dispatchers.IO) {
        synchronized(lock) { discovered.values.firstOrNull { it.location == location } }?.let { return@withContext it }
        val request = Request.Builder().url(location).get().build()
        try {
            controlClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.d(TAG, "device description $location -> HTTP ${response.code}")
                    null
                } else {
                    val body = response.body?.string().orEmpty()
                    UpnpDescriptor.parse(body, location) ?: run {
                        Log.d(TAG, "device description $location is not a MediaRenderer")
                        null
                    }
                }
            }
        } catch (failure: Exception) {
            Log.d(TAG, "device description $location failed: ${failure.message}")
            null
        }
    }

    // ------------------------------------------------------------------ playback

    fun castTo(rendererId: String, request: CastMediaRequest) {
        val renderer = synchronized(lock) { discovered[rendererId] }
        if (renderer == null) {
            _state.update { it.copy(error = "That TV is no longer available") }
            return
        }
        cancelSessionJobs()
        val gen = ++generation
        val wasConnected = _state.value.connectedId != null
        activeRenderer = renderer
        _state.update {
            it.copy(
                connectingId = renderer.id,
                connectingName = renderer.friendlyName,
                connectedId = null,
                connectedName = null,
                playing = false,
                error = null,
            )
        }
        if (wasConnected) onActiveChanged(false)
        connectJob = scope.launch { connect(gen, renderer, request) }
    }

    /** Reloads [request] on the renderer that is already casting or connecting. */
    fun load(request: CastMediaRequest) {
        val renderer = activeRenderer ?: return
        val current = _state.value
        if (current.connectedId == null && current.connectingId == null) return
        cancelSessionJobs()
        val gen = ++generation
        _state.update { it.copy(playing = false, error = null) }
        connectJob = scope.launch { connect(gen, renderer, request) }
    }

    fun isActiveOrBusy(): Boolean {
        val snapshot = _state.value
        return snapshot.connectedId != null || snapshot.connectingId != null
    }

    fun stop() {
        val wasActive = isActiveOrBusy()
        val renderer = activeRenderer
        activeRenderer = null
        generation++
        cancelSessionJobs()
        _state.update {
            it.copy(
                connectingId = null,
                connectingName = null,
                connectedId = null,
                connectedName = null,
                playing = false,
                error = null,
            )
        }
        if (!wasActive) return
        onActiveChanged(false)
        origin.stop()
        if (renderer != null) {
            scope.launch {
                soap.call(
                    renderer.avTransportControlUrl,
                    renderer.avTransportServiceType,
                    "Stop",
                    listOf("InstanceID" to "0"),
                )
            }
        }
    }

    private fun cancelSessionJobs() {
        connectJob?.cancel()
        connectJob = null
        monitorJob?.cancel()
        monitorJob = null
    }

    private suspend fun connect(gen: Int, renderer: DlnaRenderer, request: CastMediaRequest) {
        try {
            val planned = resolver.plan(request)
            if (gen != generation) return
            when (val preparation = prepareDlnaDelivery(planned, origin, { message -> Log.i(TAG, message) })) {
                is DlnaPreparation.Blocked -> {
                    fail(gen, preparation.reason)
                    return
                }

                is DlnaPreparation.Ready -> {
                    val sink = loadSinkProtocolInfo(renderer)
                    if (gen != generation) return
                    val playables = buildDlnaPlayables(preparation.delivery, sink, origin)
                    if (playables.isEmpty()) {
                        fail(gen, "Couldn't prepare this channel for ${renderer.friendlyName}")
                        return
                    }
                    val (activeIndex, lastFailure) = startFirstPlayable(
                        gen,
                        renderer,
                        playables,
                        request,
                        startIndex = 0,
                    )
                    val resolvedIndex = if (activeIndex != null) {
                        activeIndex
                    } else {
                        val muxed = buildMuxedFallbackPlayable(preparation.delivery, sink)
                        if (muxed != null) {
                            val extended = playables + muxed
                            val (muxIndex, muxFailure) = startFirstPlayable(
                                gen,
                                renderer,
                                extended,
                                request,
                                startIndex = playables.size,
                            )
                            if (muxIndex != null) {
                                _state.update {
                                    it.copy(
                                        connectingId = null,
                                        connectingName = null,
                                        connectedId = renderer.id,
                                        connectedName = renderer.friendlyName,
                                        playing = true,
                                        error = null,
                                    )
                                }
                                onActiveChanged(true)
                                monitorJob = scope.launch {
                                    monitorSession(
                                        gen,
                                        renderer,
                                        extended.toMutableList(),
                                        muxIndex,
                                        preparation.delivery,
                                        request,
                                        sink,
                                        muxedAttempted = true,
                                    )
                                }
                                return
                            }
                            fail(gen, lastFailure ?: muxFailure ?: "The TV didn't start playing this channel")
                            return
                        }
                        fail(gen, lastFailure ?: "The TV didn't start playing this channel")
                        return
                    }
                    _state.update {
                        it.copy(
                            connectingId = null,
                            connectingName = null,
                            connectedId = renderer.id,
                            connectedName = renderer.friendlyName,
                            playing = true,
                            error = null,
                        )
                    }
                    onActiveChanged(true)
                    monitorJob = scope.launch {
                        monitorSession(
                            gen,
                            renderer,
                            playables.toMutableList(),
                            resolvedIndex,
                            preparation.delivery,
                            request,
                            sink,
                            muxedAttempted = false,
                        )
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "connect failed: ${failure.message}")
            fail(gen, failure.message ?: "Couldn't cast to ${renderer.friendlyName}")
        }
    }

    /** Returns null once the renderer reports PLAYING, or the reason it did not. */
    private suspend fun startPlayback(
        gen: Int,
        renderer: DlnaRenderer,
        playable: DlnaPlayable,
        request: CastMediaRequest,
    ): String? {
        val metadata = DlnaProtocol.buildDidlLite(request.title, playable)
        val set = soap.call(
            renderer.avTransportControlUrl,
            renderer.avTransportServiceType,
            "SetAVTransportURI",
            listOf(
                "InstanceID" to "0",
                "CurrentURI" to playable.url,
                "CurrentURIMetaData" to metadata,
            ),
        )
        if (!set.ok) {
            Log.w(TAG, "SetAVTransportURI refused: ${set.describeFailure()}")
            return "The TV refused the stream (${set.describeFailure()})"
        }
        // Some renderers reject Play while they are still switching to the new URI, and some
        // start on their own as soon as SetAVTransportURI lands. Retry briefly and accept a
        // transport that is already PLAYING.
        var playFailure: SoapResult? = null
        var playing = false
        for (attempt in 0 until PLAY_ATTEMPTS) {
            if (attempt > 0) delay(PLAY_RETRY_DELAY_MS * attempt)
            if (gen != generation) return "Cancelled"
            val play = soap.call(
                renderer.avTransportControlUrl,
                renderer.avTransportServiceType,
                "Play",
                listOf("InstanceID" to "0", "Speed" to "1"),
            )
            if (play.ok) {
                playing = true
                break
            }
            playFailure = play
            val state = soap.call(
                renderer.avTransportControlUrl,
                renderer.avTransportServiceType,
                "GetTransportInfo",
                listOf("InstanceID" to "0"),
            ).values["CurrentTransportState"]?.uppercase()
            if (state == "PLAYING") {
                playing = true
                break
            }
        }
        if (!playing) {
            val failure = playFailure
            Log.w(TAG, "Play refused: ${failure?.describeFailure()}")
            return "The TV refused to start playback (${failure?.describeFailure() ?: "no response"})"
        }
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        var lastState: String? = null
        while (System.currentTimeMillis() < deadline) {
            if (gen != generation) return "Cancelled"
            val info = soap.call(
                renderer.avTransportControlUrl,
                renderer.avTransportServiceType,
                "GetTransportInfo",
                listOf("InstanceID" to "0"),
            )
            val transportState = info.values["CurrentTransportState"]?.uppercase()
            if (transportState != null) lastState = transportState
            if (transportState == "PLAYING") return null
            delay(POLL_START_MS)
        }
        return "The TV didn't start playing this channel${lastState?.let { " ($it)" } ?: ""}"
    }

    private fun buildMuxedFallbackPlayable(
        delivery: DlnaDelivery,
        sink: List<DlnaProtocolEntry>,
    ): DlnaPlayable? {
        if (delivery !is DlnaDelivery.Adaptive || delivery.hlsUrl.contains("/mux/")) {
            return null
        }
        val muxUrl = origin.publishMuxed(
            kind = CastOriginKind.HLS,
            url = delivery.hlsUrl,
            manifestHeaders = emptyMap(),
            segmentHeaders = emptyMap(),
        ) ?: return null
        return DlnaPlayable(
            url = muxUrl,
            mimeType = DlnaProtocol.hlsSpelling(sink) ?: DlnaProtocol.DEFAULT_HLS_MIME,
            seekable = false,
            audioOnly = delivery.audioOnly,
            label = "muxed-hls",
        )
    }

    private suspend fun startFirstPlayable(
        gen: Int,
        renderer: DlnaRenderer,
        playables: List<DlnaPlayable>,
        request: CastMediaRequest,
        startIndex: Int,
    ): Pair<Int?, String?> {
        var lastFailure: String? = null
        for (index in startIndex until playables.size) {
            if (gen != generation) return null to "Cancelled"
            val playable = playables[index]
            Log.i(TAG, "deliver ${playable.label} (${playable.mimeType}) to ${renderer.friendlyName}: ${playable.url}")
            val failure = startPlayback(gen, renderer, playable, request)
            if (failure == null) {
                return index to null
            }
            lastFailure = lastFailure ?: failure
            Log.i(TAG, "${playable.label} did not start on ${renderer.friendlyName}: $failure")
            sendStopToRenderer(renderer)
            if (index < playables.lastIndex) delay(400L)
        }
        return null to lastFailure
    }

    private suspend fun sendStopToRenderer(renderer: DlnaRenderer) {
        runCatching {
            soap.call(
                renderer.avTransportControlUrl,
                renderer.avTransportServiceType,
                "Stop",
                listOf("InstanceID" to "0"),
            )
        }
    }

    private suspend fun monitorSession(
        gen: Int,
        renderer: DlnaRenderer,
        playables: MutableList<DlnaPlayable>,
        initialIndex: Int,
        delivery: DlnaDelivery,
        request: CastMediaRequest,
        sink: List<DlnaProtocolEntry>,
        muxedAttempted: Boolean,
    ) {
        var activeIndex = initialIndex
        var startedAtMs = System.currentTimeMillis()
        var stoppedPolls = 0
        var errorPolls = 0
        var triedMux = muxedAttempted

        suspend fun failoverOrEnd(endMessage: String): Boolean {
            if (gen != generation) return false
            var nextStart = activeIndex + 1
            if (nextStart >= playables.size && !triedMux) {
                triedMux = true
                buildMuxedFallbackPlayable(delivery, sink)?.let { playables.add(it) }
            }
            while (nextStart < playables.size && gen == generation) {
                Log.i(
                    TAG,
                    "${playables[activeIndex].label} dropped early on ${renderer.friendlyName}; " +
                        "failing over to ${playables[nextStart].label}",
                )
                sendStopToRenderer(renderer)
                delay(400L)
                val (restartedIndex, _) = startFirstPlayable(gen, renderer, playables, request, nextStart)
                if (restartedIndex != null) {
                    activeIndex = restartedIndex
                    startedAtMs = System.currentTimeMillis()
                    stoppedPolls = 0
                    errorPolls = 0
                    if (!_state.value.playing) _state.update { it.copy(playing = true, error = null) }
                    return true
                }
                if (!triedMux) {
                    triedMux = true
                    val nextQueueStart = playables.size
                    val muxed = buildMuxedFallbackPlayable(delivery, sink)
                    if (muxed != null) {
                        playables.add(muxed)
                        nextStart = nextQueueStart
                        continue
                    }
                }
                break
            }
            if (gen == generation) endDisconnected(renderer, endMessage)
            return false
        }

        while (gen == generation) {
            delay(POLL_ACTIVE_MS)
            if (gen != generation) break
            val inEarlyWindow = System.currentTimeMillis() - startedAtMs <= EARLY_FAILOVER_WINDOW_MS
            val activePlayable = playables.getOrNull(activeIndex)
            if (inEarlyWindow && activePlayable != null && origin.isDlnaRelayFailed(activePlayable.url)) {
                if (!failoverOrEnd("The TV couldn't play this channel")) break
                continue
            }
            val info = soap.call(
                renderer.avTransportControlUrl,
                renderer.avTransportServiceType,
                "GetTransportInfo",
                listOf("InstanceID" to "0"),
            )
            val transportState = info.values["CurrentTransportState"]?.uppercase()
            if (!info.ok || transportState == null) {
                errorPolls++
                if (errorPolls >= MAX_POLL_ERRORS) {
                    val disconnectReason = "Lost connection to ${renderer.friendlyName}"
                    if (inEarlyWindow) {
                        if (!failoverOrEnd(disconnectReason)) break
                    } else {
                        if (gen == generation) endDisconnected(renderer, disconnectReason)
                        break
                    }
                }
                continue
            }
            errorPolls = 0
            when (transportState) {
                "PLAYING" -> {
                    stoppedPolls = 0
                    if (!_state.value.playing) _state.update { it.copy(playing = true) }
                }

                "TRANSITIONING" -> stoppedPolls = 0

                "PAUSED_PLAYBACK", "PAUSED" -> {
                    stoppedPolls = 0
                    if (_state.value.playing) _state.update { it.copy(playing = false) }
                }

                "STOPPED", "NO_MEDIA_PRESENT" -> {
                    stoppedPolls++
                    val canTryFallback = inEarlyWindow && (activeIndex + 1 < playables.size || !triedMux)
                    val threshold = if (canTryFallback) 1 else 2
                    if (stoppedPolls >= threshold) {
                        if (inEarlyWindow) {
                            if (!failoverOrEnd("The TV stopped playing this channel")) break
                        } else {
                            if (gen == generation) endDisconnected(renderer, "The TV stopped playing this channel")
                            break
                        }
                    }
                }
            }
        }
    }

    private fun endDisconnected(renderer: DlnaRenderer, message: String) {
        generation++
        connectJob?.cancel()
        connectJob = null
        monitorJob = null
        activeRenderer = null
        val wasConnected = _state.value.connectedId != null
        _state.update {
            it.copy(
                connectingId = null,
                connectingName = null,
                connectedId = null,
                connectedName = null,
                playing = false,
                error = message,
            )
        }
        if (wasConnected) onActiveChanged(false)
        Log.i(TAG, "session ended on ${renderer.friendlyName}")
        origin.stop()
    }

    private fun fail(gen: Int, message: String) {
        if (gen != generation) return
        val wasConnected = _state.value.connectedId != null
        _state.update {
            it.copy(
                connectingId = null,
                connectingName = null,
                connectedId = null,
                connectedName = null,
                playing = false,
                error = message,
            )
        }
        activeRenderer = null
        if (wasConnected) onActiveChanged(false)
        origin.stop()
    }

    private suspend fun loadSinkProtocolInfo(renderer: DlnaRenderer): List<DlnaProtocolEntry> {
        synchronized(lock) { sinkCache[renderer.id] }?.let { return it }
        val controlUrl = renderer.connectionManagerControlUrl ?: return emptyList()
        val result = soap.call(
            controlUrl,
            renderer.connectionManagerServiceType,
            "GetProtocolInfo",
            emptyList(),
        )
        val sink = result.values["Sink"]?.let(DlnaProtocol::parseProtocolInfo).orEmpty()
        if (sink.isNotEmpty()) {
            synchronized(lock) { sinkCache[renderer.id] = sink }
        }
        return sink
    }

    private class SoapResult(
        val ok: Boolean,
        val values: Map<String, String>,
        val errorCode: Int?,
        val errorDescription: String?,
        val failure: String?,
    ) {
        fun describeFailure(): String = when {
            errorCode != null && !errorDescription.isNullOrBlank() -> "$errorCode $errorDescription"
            errorCode != null -> "UPnP error $errorCode"
            !errorDescription.isNullOrBlank() -> errorDescription
            !failure.isNullOrBlank() -> failure
            else -> "no response"
        }
    }

    private inner class UpnpSoapClient(
        private val client: OkHttpClient,
        private val log: (String) -> Unit,
    ) {
        fun call(
            controlUrl: String,
            serviceType: String,
            action: String,
            args: List<Pair<String, String>>,
        ): SoapResult {
            val envelope = DlnaSoap.envelope(serviceType, action, args)
            val request = Request.Builder()
                .url(controlUrl)
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .header("SOAPAction", "\"$serviceType#$action\"")
                .post(envelope.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
                .build()
            return try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val parsed = DlnaSoap.parseResponse(body)
                    if (parsed.isFault) {
                        log("$action fault code=${parsed.errorCode} ${parsed.errorDescription ?: parsed.faultString.orEmpty()}")
                        return SoapResult(
                            ok = false,
                            values = parsed.values,
                            errorCode = parsed.errorCode,
                            errorDescription = parsed.errorDescription ?: parsed.faultString,
                            failure = null,
                        )
                    }
                    if (!response.isSuccessful) {
                        log("$action -> HTTP ${response.code}")
                        return SoapResult(false, parsed.values, null, null, "HTTP ${response.code}")
                    }
                    SoapResult(true, parsed.values, null, null, null)
                }
            } catch (failure: Exception) {
                log("$action failed: ${failure.message}")
                SoapResult(false, emptyMap(), null, null, failure.message ?: "connection failed")
            }
        }
    }
}
