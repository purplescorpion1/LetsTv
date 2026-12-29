package com.letstv.app.data.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Owns the Cast Framework session for the whole process: device discovery over the merged Cast
 * route selector, session lifecycle, and loading the resolved channel onto the receiver.
 *
 * Volume is deliberately one-way: no code path here calls `CastSession.setVolume`, `setMute`,
 * `RemoteMediaClient.setStreamVolume` or `setStreamMute`, and the framework media session is off
 * in `CastOptionsProvider`. [CastVolumeGuard] adds the activity-level key latch.
 *
 * Every media request is logged under [TAG] and its result is kept. The Default Media Receiver
 * answers a rejected request with `INVALID_REQUEST` (status 2001) and no message, and the Cast
 * SDK fails every in-flight request when that happens, so the phone keeps its own trail: what was
 * sent, what came back, and whether the receiver ever reported the channel as playing.
 *
 * The receiver's own DASH client is the reason live DASH died on the television while the phone
 * played it, so the controller republishes DASH through [CastOrigin]: the phone reads the
 * manifest, resolves the live segment window, and serves HLS the receiver can play.
 */
class CastController(
    context: Context,
    httpClient: OkHttpClient,
) {

    private companion object {
        const val TAG = "LetsTvCast"

        /**
         * Delays for the two retries that follow a rejected load. The receiver rejects a request
         * that lands while it is still settling the session or while another media request is
         * being answered; a second attempt arrives on a settled receiver.
         */
        val RETRY_DELAYS_MS = longArrayOf(1_200L, 2_500L)

        /**
         * How long the load waits for the receiver's first status report before it is sent
         * anyway. The report is the proof that the receiver's media namespace is live.
         */
        const val READY_TIMEOUT_MS = 2_000L

        /**
         * How long a receiver may stay in LOADING / BUFFERING before playback is assumed stalled
         * and promoted to the unified muxed MPEG-TS HLS fallback.
         */
        const val LOADING_STALL_TIMEOUT_MS = 10_000L
        const val MUXED_STALL_TIMEOUT_MS = 16_000L
    }

    private val appContext = context.applicationContext
    private val castContext: CastContext? = runCatching {
        CastContext.getSharedInstance(appContext)
    }.getOrNull()
    private val sessionManager = castContext?.sessionManager
    private val selector: MediaRouteSelector? = runCatching { castContext?.mergedSelector }.getOrNull()
    private val mediaRouter = MediaRouter.getInstance(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The phone's own media origin: the receiver pulls DASH, HLS, or segmented TS through it. */
    private val origin = CastOrigin(
        httpClient,
        log = { message -> Log.i(TAG, message) },
        onReleaseLocalStream = {
            _state.update { it.copy(releaseLocalStreamToken = it.releaseLocalStreamToken + 1) }
        },
    )

    private val existingSession = sessionManager?.currentCastSession
    private var pendingRequest: QueuedCastLoad? = null
    private var connectedDeviceId: String? = existingSession
        ?.takeIf { it.isConnected }
        ?.castDevice
        ?.deviceId
    private var discoveryRegistered = false

    /** The client the media callback is attached to, so it can be detached when the session ends. */
    private var callbackClient: RemoteMediaClient? = null

    /** Retry bookkeeping for a load the receiver turned down. */
    private var loadAttempt = 0
    private var retryRunnable: Runnable? = null

    /** A load waiting for the receiver's first status report. */
    private var pendingLoad: QueuedCastLoad? = null
    private var readyTimeout: Runnable? = null

    /** Stall watchdog if a receiver stays stuck in LOADING / BUFFERING without playing. */
    private var stallTimeout: Runnable? = null
    private var stallArmedForAttempt = -1

    /** The request currently loaded on the receiver, plus whether playback ever started. */
    private var activeRequest: CastMediaRequest? = null
    private var activeSourceRequest: CastMediaRequest? = null
    private var hasConfirmedPlayback = false

    /** URLs where direct loading already failed on this session run; skip repeating load #1. */
    private val directFailedUrls = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    private val _state = MutableStateFlow(
        CastUiState(
            available = sessionManager != null && selector != null,
            connectedDeviceName = if (connectedDeviceId != null && existingSession != null) {
                deviceName(existingSession)
            } else {
                null
            },
        ),
    )

    /** Channel planning shared by Chromecast and DLNA so both accept the same stream types. */
    private val sourceResolver = CastSourceResolver(
        origin = origin,
        log = { message -> Log.i(TAG, message) },
    )

    /** DLNA/UPnP MediaRenderer discovery and AVTransport playback, run beside Google Cast. */
    private val dlna = DlnaController(
        context = appContext,
        httpClient = httpClient,
        origin = origin,
        resolver = sourceResolver,
        onActiveChanged = { active ->
            CastVolumeGuard.castActive =
                active || sessionManager?.currentCastSession?.isConnected == true
        },
    )

    /**
     * The chooser sees one device list and one session state: Google Cast routes from
     * [MediaRouter] and DLNA renderers from [DlnaController] merged together. Chromecast fields
     * win whenever a Cast session is active; DLNA fields fill the state otherwise.
     */
    val state: StateFlow<CastUiState> = combine(_state, dlna.state) { cast, dlnaState ->
        cast.mergeDlna(dlnaState)
    }.stateIn(scope, SharingStarted.Eagerly, _state.value.mergeDlna(dlna.state.value))

    /**
     * Receiver-side playback state. `onStatusUpdated` fires whenever the receiver reports a new
     * media status, which is the only reliable proof that the channel is running on the TV.
     */
    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val client = callbackClient ?: return
            val status = client.mediaStatus
            val playerState = status?.playerState ?: MediaStatus.PLAYER_STATE_UNKNOWN
            val playing = playerState == MediaStatus.PLAYER_STATE_PLAYING
            if (playing) {
                hasConfirmedPlayback = true
                cancelStallTimeout()
            }
            Log.i(
                TAG,
                "media status: playerState=$playerState idleReason=${status?.idleReason} " +
                    "contentId=${status?.mediaInfo?.contentId}",
            )
            _state.update { it.copy(playing = playing) }
            val queued = pendingLoad
            if (queued != null) {
                // The receiver reported its first status: it is settled now, so the load goes out.
                pendingLoad = null
                cancelReadyTimeout()
                sendLoad(client, queued.request, queued.sourceRequest)
                return
            }
            val current = activeRequest
            val currentSource = activeSourceRequest ?: current
            if (!hasConfirmedPlayback && current != null && currentSource != null &&
                (playerState == MediaStatus.PLAYER_STATE_LOADING ||
                    playerState == MediaStatus.PLAYER_STATE_BUFFERING)
            ) {
                armStallTimeout(client, current, currentSource)
            }
            if (playerState == MediaStatus.PLAYER_STATE_IDLE &&
                status?.idleReason == MediaStatus.IDLE_REASON_ERROR
            ) {
                cancelStallTimeout()
                if (current != null && currentSource != null && !hasConfirmedPlayback &&
                    loadAttempt <= RETRY_DELAYS_MS.size + 1
                ) {
                    if (!isRelayed(current)) directFailedUrls.add(current.url)
                    val fallback = nextFallbackRequest(current, currentSource)
                    if (fallback != null && fallback.url != current.url) {
                        Log.i(TAG, "stream errored on receiver; retrying through ${fallback.url}")
                        sendLoad(client, fallback, currentSource)
                        return
                    }
                }
                _state.update {
                    if (it.error != null) it else it.copy(
                        playing = false,
                        error = "The cast device couldn't play this channel",
                    )
                }
            }
        }

        override fun onMediaError(error: MediaError) {
            Log.w(
                TAG,
                "receiver media error: type=${error.type} reason=${error.reason} " +
                    "detail=${error.detailedErrorCode}",
            )
            _state.update {
                it.copy(
                    playing = false,
                    error = "The cast device couldn't play this channel (${error.reason ?: error.type})",
                )
            }
        }
    }

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes()
        }

        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes()
        }

        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes()
        }

        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes()
        }

        override fun onRouteUnselected(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes()
        }
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            val name = deviceName(session)
            _state.update { it.copy(connectingDeviceName = name, error = null) }
            refreshRoutes()
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            CastVolumeGuard.castActive = true
            val name = deviceName(session)
            connectedDeviceId = session.castDevice?.deviceId
            val request = pendingRequest
            pendingRequest = null
            val client = session.remoteMediaClient
            Log.i(
                TAG,
                "session started: device=$name sessionId=$sessionId " +
                    "mediaClient=${client != null} pendingRequest=${request != null}",
            )
            when {
                client == null -> {
                    _state.update {
                        it.copy(
                            connectedDeviceName = name,
                            connectingDeviceName = null,
                            error = "That cast device didn't offer a media channel",
                        )
                    }
                }

                request == null -> {
                    _state.update {
                        it.copy(
                            connectedDeviceName = name,
                            connectingDeviceName = null,
                            error = "Pick a channel to cast",
                        )
                    }
                }

                else -> {
                    _state.update { it.copy(connectedDeviceName = name, connectingDeviceName = null) }
                    loadOnClient(client, request.request, request.sourceRequest)
                }
            }
            refreshRoutes()
        }

        override fun onSessionStartFailed(session: CastSession, errorCode: Int) {
            pendingRequest = null
            pendingLoad = null
            cancelRetry()
            cancelReadyTimeout()
            cancelStallTimeout()
            CastVolumeGuard.castActive =
                sessionManager?.currentCastSession?.isConnected == true
            Log.w(TAG, "session start failed: error=$errorCode")
            _state.update {
                it.copy(
                    connectingDeviceName = null,
                    error = "Couldn't connect to ${deviceName(session)} (error $errorCode)",
                )
            }
            refreshRoutes()
        }

        override fun onSessionEnding(session: CastSession) {
            // A route switch ends the old session while the replacement is already connecting;
            // keep the chooser's connecting state until the new session starts or fails.
            if (pendingRequest == null) {
                _state.update { it.copy(connectingDeviceName = null) }
            }
        }

        override fun onSessionEnded(session: CastSession, errorCode: Int) {
            cancelRetry()
            cancelReadyTimeout()
            cancelStallTimeout()
            pendingLoad = null
            activeRequest = null
            activeSourceRequest = null
            hasConfirmedPlayback = false
            // A DLNA cast may already be starting on this same origin when the Cast session ends
            // after a protocol switch; only shut the origin down when no DLNA session needs it.
            if (!dlna.isActiveOrBusy()) origin.stop()
            callbackClient?.unregisterCallback(mediaCallback)
            callbackClient = null
            val endedId = session.castDevice?.deviceId
            val wasConnected = endedId == null || endedId == connectedDeviceId
            Log.i(TAG, "session ended: device=${deviceName(session)} error=$errorCode")
            if (wasConnected) {
                connectedDeviceId = null
                CastVolumeGuard.castActive = dlna.state.value.connectedName != null
                if (pendingRequest == null) {
                    _state.update {
                        it.copy(
                            connectedDeviceName = null,
                            connectingDeviceName = null,
                            playing = false,
                        )
                    }
                } else {
                    _state.update { it.copy(connectedDeviceName = null, playing = false) }
                }
            }
            refreshRoutes()
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
            _state.update {
                it.copy(connectingDeviceName = deviceName(session), error = null)
            }
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            CastVolumeGuard.castActive = true
            connectedDeviceId = session.castDevice?.deviceId
            _state.update {
                it.copy(
                    connectedDeviceName = deviceName(session),
                    connectingDeviceName = null,
                    error = null,
                )
            }
            refreshRoutes()
        }

        override fun onSessionResumeFailed(session: CastSession, errorCode: Int) {
            val endedId = session.castDevice?.deviceId
            val wasConnected = endedId == null || endedId == connectedDeviceId
            if (wasConnected) {
                connectedDeviceId = null
                CastVolumeGuard.castActive = false
                if (pendingRequest == null) {
                    _state.update {
                        it.copy(
                            connectedDeviceName = null,
                            connectingDeviceName = null,
                            error = "Couldn't resume cast session (error $errorCode)",
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            connectedDeviceName = null,
                            error = "Couldn't resume cast session (error $errorCode)",
                        )
                    }
                }
            } else {
                _state.update {
                    it.copy(error = "Couldn't resume cast session (error $errorCode)")
                }
            }
            refreshRoutes()
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            CastVolumeGuard.castActive = false
        }
    }

    init {
        if (existingSession?.isConnected == true) {
            CastVolumeGuard.castActive = true
        }
        guardCast {
            sessionManager?.addSessionManagerListener(sessionListener, CastSession::class.java)
        }
    }

    /** Registers the Cast route callback so discovery starts while the player chrome is open. */
    fun startDiscovery() {
        dlna.startDiscovery()
        val sel = selector ?: return
        if (!discoveryRegistered) {
            mediaRouter.addCallback(sel, routerCallback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
            discoveryRegistered = true
        }
        refreshRoutes()
    }

    fun stopDiscovery() {
        dlna.stopDiscovery()
        if (!discoveryRegistered) return
        discoveryRegistered = false
        guardCast { mediaRouter.removeCallback(routerCallback) }
    }

    /** Re-arms a Cast route scan without leaving the chooser. */
    fun searchForDevices() {
        dlna.searchForDevices()
        val sel = selector ?: return
        if (discoveryRegistered) {
            mediaRouter.removeCallback(routerCallback)
        }
        mediaRouter.addCallback(sel, routerCallback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
        discoveryRegistered = true
        refreshRoutes()
    }

    /** Result of the Android 17 Nearby devices (local network) permission prompt. */
    fun onLocalNetworkPermissionResult(granted: Boolean) {
        if (granted) {
            dlna.searchForDevices()
        } else {
            dlna.reportPermissionMissing()
        }
    }

    /** Connects to the chosen route and queues [request] for load once the session starts. */
    fun castTo(deviceId: String, request: CastMediaRequest) {
        if (deviceId.startsWith(DlnaController.DEVICE_ID_PREFIX)) {
            castDlnaTo(deviceId.removePrefix(DlnaController.DEVICE_ID_PREFIX), request)
            return
        }
        if (selector == null) {
            _state.update { it.copy(error = "Casting isn't available on this device") }
            return
        }
        val route = mediaRouter.routes.firstOrNull { it.id == deviceId }
        if (route == null) {
            _state.update { it.copy(error = "That cast device is no longer available") }
            return
        }
        if (!route.isEnabled) {
            _state.update { it.copy(error = "${routeDisplayName(route)} isn't reachable right now") }
            return
        }
        // Switching from a DLNA television to a Cast device ends the DLNA session (and frees its
        // relay origin, which planning below starts again for the Cast receiver).
        dlna.stop()
        if (route.isSelected && sessionManager?.currentCastSession?.isConnected == true) {
            // Already on this device: just reload the current channel there.
            scope.launch {
                val planned = planRequest(request)
                val rejection = planned.rejection
                if (rejection != null) {
                    _state.update { it.copy(error = rejection) }
                    return@launch
                }
                sessionManager.currentCastSession?.remoteMediaClient?.let { client ->
                    loadOnClient(client, planned.request, planned.sourceRequest)
                }
            }
            return
        }
        _state.update {
            it.copy(connectingDeviceName = routeDisplayName(route), error = null, playing = false)
        }
        scope.launch {
            val planned = planRequest(request)
            val rejection = planned.rejection
            if (rejection != null) {
                _state.update {
                    it.copy(connectingDeviceName = null, error = rejection)
                }
                return@launch
            }
            startSession(route, planned.request, planned.sourceRequest)
        }
    }

    /**
     * Decides how the receiver reaches the channel and checks the receiver can play it.
     *
     * DASH is republished through the phone's origin, because the receiver's DASH client resolves
     * the live segment window with older rules than the phone's and lands on a segment the
     * broadcaster has already dropped. A manifest that carries real encryption is refused here:
     * the Default Media Receiver has no DRM support at all, so the channel stays on the phone
     * instead of going black on the television.
     */
    private suspend fun planRequest(request: CastMediaRequest): PlannedRequest {
        val planned = sourceResolver.plan(request)
        if (planned.plan is CastSourcePlan.Direct && directFailedUrls.contains(planned.request.url)) {
            val relayed = originVariant(planned.sourceRequest)
            if (relayed.url != planned.request.url) {
                Log.i(TAG, "skipping known failing direct URL; using origin ${relayed.url}")
                return PlannedRequest(relayed, CastSourcePlan.Relayed(relayed.url, CastOriginKind.HLS), planned.sourceRequest)
            }
        }
        return PlannedRequest(planned.request, planned.plan, planned.sourceRequest)
    }

    /**
     * Switches the television to the DLNA path. An active Google Cast session is ended first so
     * the receiver and the renderer never compete for the stream or the phone's relay origin.
     */
    private fun castDlnaTo(rendererId: String, request: CastMediaRequest) {
        val session = sessionManager?.currentCastSession
        if (session?.isConnected == true || pendingRequest != null) {
            pendingRequest = null
            pendingLoad = null
            activeRequest = null
            activeSourceRequest = null
            hasConfirmedPlayback = false
            cancelRetry()
            cancelReadyTimeout()
            cancelStallTimeout()
            guardCast { sessionManager?.endCurrentSession(true) }
            _state.update {
                it.copy(connectedDeviceName = null, connectingDeviceName = null, playing = false)
            }
        }
        dlna.castTo(rendererId, request)
    }

    /** A request that has been routed to the receiver, or refused with a reason. */
    private data class PlannedRequest(
        val request: CastMediaRequest,
        val plan: CastSourcePlan,
        val sourceRequest: CastMediaRequest = request,
    ) {
        val rejection: String? get() = (plan as? CastSourcePlan.Rejected)?.reason
    }

    private data class QueuedCastLoad(
        val request: CastMediaRequest,
        val sourceRequest: CastMediaRequest,
    )

    /** Selects the route with [request] queued for the load that follows the session start. */
    private fun startSession(
        route: MediaRouter.RouteInfo,
        request: CastMediaRequest,
        sourceRequest: CastMediaRequest,
    ) {
        cancelRetry()
        pendingRequest = QueuedCastLoad(request, sourceRequest)
        guardCast {
            mediaRouter.selectRoute(route)
        }.onFailure { failure ->
            pendingRequest = null
            _state.update {
                it.copy(
                    connectingDeviceName = null,
                    error = failure.message ?: "Couldn't start cast session",
                )
            }
        }
    }

    /**
     * Reloads [request] onto an already running session, or replaces the queued request while a
     * connection is still being established. Used when a player screen is opened while a cast is
     * already active or connecting, so the channel on screen wins over the one queued earlier.
     */
    fun loadCurrentChannelIfCasting(request: CastMediaRequest) {
        val dlnaState = dlna.state.value
        if (dlnaState.connectedId != null || dlnaState.connectingId != null) {
            dlna.load(request)
            return
        }
        val session = sessionManager?.currentCastSession
        if (session?.isConnected == true) {
            val client = session.remoteMediaClient
            if (client == null) {
                Log.w(TAG, "loadCurrentChannelIfCasting: no media client on the live session")
                _state.update { it.copy(error = "That cast device didn't offer a media channel") }
                return
            }
            scope.launch {
                val planned = planRequest(request)
                val rejection = planned.rejection
                if (rejection != null) {
                    _state.update { it.copy(error = rejection) }
                    return@launch
                }
                loadOnClient(client, planned.request, planned.sourceRequest)
            }
            return
        }
        if (pendingRequest != null) {
            scope.launch {
                val planned = planRequest(request)
                if (planned.rejection == null) {
                    pendingRequest = QueuedCastLoad(planned.request, planned.sourceRequest)
                }
            }
        }
    }

    /** Ends the current session; the receiver stops and the phone resumes live playback. */
    fun stopCasting() {
        val castSession = sessionManager?.currentCastSession
        val castWasActive = castSession?.isConnected == true ||
            pendingRequest != null ||
            _state.value.connectingDeviceName != null
        dlna.stop()
        pendingRequest = null
        pendingLoad = null
        activeRequest = null
        activeSourceRequest = null
        hasConfirmedPlayback = false
        cancelRetry()
        cancelReadyTimeout()
        cancelStallTimeout()
        val manager = sessionManager
        _state.update { it.copy(connectingDeviceName = null, error = null, playing = false) }
        if (manager == null || !castWasActive) {
            if (connectedDeviceId == null) CastVolumeGuard.castActive = false
            return
        }
        guardCast { manager.endCurrentSession(true) }.onFailure { failure ->
            _state.update {
                it.copy(error = failure.message ?: "Couldn't end the cast session")
            }
        }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
        dlna.clearError()
    }

    /** One chooser list and one session snapshot from the Cast and DLNA backends. */
    private fun CastUiState.mergeDlna(dlnaState: DlnaState): CastUiState {
        val dlnaDevices = dlnaState.devices.map { renderer ->
            CastDeviceOption(
                id = DlnaController.DEVICE_ID_PREFIX + renderer.id,
                name = renderer.friendlyName,
                description = renderer.description,
                enabled = true,
                connecting = dlnaState.connectingId == renderer.id,
                selected = dlnaState.connectedId == renderer.id,
                protocol = CastProtocol.DLNA,
            )
        }
        // While a DLNA session is the active path, a late Cast callback error (for example from a
        // session that was ended to switch protocols) must not mask the DLNA state.
        val dlnaActive = dlnaState.connectedId != null || dlnaState.connectingId != null
        return copy(
            available = available || dlnaState.available,
            devices = (devices + dlnaDevices).sortedBy { it.name.lowercase() },
            connectedDeviceName = connectedDeviceName ?: dlnaState.connectedName,
            connectingDeviceName = connectingDeviceName ?: dlnaState.connectingName,
            playing = playing || dlnaState.playing,
            error = if (dlnaActive) dlnaState.error else (error ?: dlnaState.error),
        )
    }

    private fun refreshRoutes() {
        val sel = selector ?: return
        val devices = mediaRouter.routes
            .asSequence()
            .filter { route ->
                route.matchesSelector(sel) &&
                    route.playbackType == MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE &&
                    !route.isDefault &&
                    !route.isBluetooth
            }
            .map { route ->
                CastDeviceOption(
                    id = route.id,
                    name = routeDisplayName(route),
                    description = route.description.orEmpty(),
                    enabled = route.isEnabled,
                    connecting = route.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTING,
                    selected = route.isSelected,
                )
            }
            .sortedBy { it.name.lowercase() }
            .toList()
        _state.update { it.copy(devices = devices) }
    }

    /**
     * Sends the channel to a live session and keeps the receiver's playback state in [state].
     *
     * The load waits for the receiver's first status report. The Default Media Receiver answers a
     * request that arrives while it is still settling with `INVALID_REQUEST` (status 2001) and
     * plays nothing, and the Cast SDK fails every in-flight request when that happens - including
     * the load that was on its way. The status report is the proof that the receiver's media
     * namespace is live, so the load goes out after it instead of racing it.
     */
    private fun loadOnClient(
        client: RemoteMediaClient,
        request: CastMediaRequest,
        sourceRequest: CastMediaRequest = request,
    ) {
        attachMediaCallback(client)
        cancelRetry()
        cancelReadyTimeout()
        cancelStallTimeout()
        loadAttempt = 0
        hasConfirmedPlayback = false
        pendingLoad = QueuedCastLoad(request, sourceRequest)
        if (client.mediaStatus != null) {
            pendingLoad = null
            sendLoad(client, request, sourceRequest)
            return
        }
        val timeout = Runnable {
            val queued = pendingLoad
            pendingLoad = null
            readyTimeout = null
            if (queued != null) {
                Log.i(TAG, "receiver stayed quiet; sending the load anyway")
                sendLoad(client, queued.request, queued.sourceRequest)
            }
        }
        readyTimeout = timeout
        mainHandler.postDelayed(timeout, READY_TIMEOUT_MS)
    }

    /**
     * One load request plus its result. The receiver answers a request it refuses with status
     * 2001 (`INVALID_REQUEST`) and no message, so the status code is the only signal the phone
     * gets; it is logged and surfaced instead of being dropped.
     */
    private fun sendLoad(
        client: RemoteMediaClient,
        request: CastMediaRequest,
        sourceRequest: CastMediaRequest = request,
    ) {
        cancelStallTimeout()
        loadAttempt += 1
        activeRequest = request
        activeSourceRequest = sourceRequest
        val loadRequest = MediaLoadRequestData.Builder()
            .setMediaInfo(buildCastMediaInfo(request))
            .setAutoplay(true)
            .build()
        val payload = runCatching { loadRequest.toJson().toString() }.getOrElse { "<unavailable>" }
        Log.i(
            TAG,
            "load #$loadAttempt url=${request.url} " +
                "contentType=${castContentType(request.mimeType, request.url)} live=${request.live} " +
                "payload=$payload",
        )
        val pending = runCatching { client.load(loadRequest) }.getOrElse { failure ->
            Log.w(TAG, "load #$loadAttempt threw ${failure.javaClass.simpleName}: ${failure.message}")
            _state.update {
                it.copy(error = failure.message ?: "Couldn't load the channel on the cast device")
            }
            return
        }
        pending.setResultCallback { result ->
            val status = result.status
            val code = status.statusCode
            val message = status.statusMessage
            Log.i(TAG, "load #$loadAttempt result statusCode=$code message=$message")
            if (code == 0) {
                _state.update { it.copy(error = null) }
                if (!hasConfirmedPlayback) {
                    armStallTimeout(client, request, sourceRequest)
                }
            } else {
                onLoadRejected(client, request, sourceRequest, code, message)
            }
        }
    }

    /**
     * A rejected load is retried on the same session: the receiver turns down a request that
     * arrives while it is still settling, and the second attempt lands on a settled receiver.
     * The local player keeps running until the receiver confirms playback, so a refusal never
     * leaves the viewer with a black screen.
     */
    private fun onLoadRejected(
        client: RemoteMediaClient,
        request: CastMediaRequest,
        sourceRequest: CastMediaRequest,
        code: Int,
        message: String?,
    ) {
        if (!isRelayed(request)) directFailedUrls.add(request.url)
        val retryIndex = loadAttempt - 1
        if (retryIndex < RETRY_DELAYS_MS.size) {
            val delay = RETRY_DELAYS_MS[retryIndex]
            Log.w(TAG, "load rejected (code=$code message=$message); retrying in $delay ms")
            _state.update {
                it.copy(error = "The cast device refused the channel (error $code). Retrying…")
            }
            // Promote direct -> origin relay -> muxed MPEG-TS HLS fallback across retries.
            val next = nextFallbackRequest(request, sourceRequest) ?: request
            val retry = Runnable {
                if (callbackClient === client) {
                    sendLoad(client, next, sourceRequest)
                } else {
                    Log.w(TAG, "retry skipped: the cast session changed")
                }
            }
            retryRunnable = retry
            mainHandler.postDelayed(retry, delay)
            return
        }
        Log.w(TAG, "load failed (code=$code message=$message); giving up")
        _state.update {
            it.copy(
                playing = false,
                error = "Couldn't start playback on the cast device " +
                    "(error $code${message?.takeIf { detail -> detail.isNotBlank() }?.let { detail -> ": $detail" } ?: ""})",
            )
        }
    }

    private fun armStallTimeout(
        client: RemoteMediaClient,
        request: CastMediaRequest,
        sourceRequest: CastMediaRequest,
    ) {
        val attempt = loadAttempt
        if (stallArmedForAttempt == attempt && stallTimeout != null) return
        cancelStallTimeout()
        stallArmedForAttempt = attempt
        val delayMs = if (isMuxed(request)) MUXED_STALL_TIMEOUT_MS else LOADING_STALL_TIMEOUT_MS
        val watchdog = Runnable {
            stallTimeout = null
            if (callbackClient !== client || hasConfirmedPlayback || activeRequest !== request) {
                return@Runnable
            }
            if (!isMuxed(request)) {
                val fallback = muxedVariant(sourceRequest)
                if (fallback != null && fallback.url != request.url) {
                    Log.i(
                        TAG,
                        "receiver stalled before playback on ${request.url}; switching to muxed fallback ${fallback.url}",
                    )
                    sendLoad(client, fallback, sourceRequest)
                    return@Runnable
                }
            }
            Log.w(TAG, "receiver stayed stalled on ${request.url}; giving up")
            _state.update {
                it.copy(playing = false, error = "The cast device didn't start playing this channel")
            }
        }
        stallTimeout = watchdog
        mainHandler.postDelayed(watchdog, delayMs)
    }

    private fun isRelayed(request: CastMediaRequest): Boolean {
        val base = origin.baseUrl ?: return false
        return request.url.startsWith(base)
    }

    private fun isMuxed(request: CastMediaRequest): Boolean {
        val base = origin.baseUrl ?: return false
        return request.url.startsWith("$base/mux/")
    }

    private fun nextFallbackRequest(
        current: CastMediaRequest,
        sourceRequest: CastMediaRequest,
    ): CastMediaRequest? {
        if (!isRelayed(current)) {
            val relayed = originVariant(sourceRequest)
            if (relayed.url != current.url) return relayed
        }
        if (!isMuxed(current)) {
            val muxed = muxedVariant(sourceRequest)
            if (muxed != null && muxed.url != current.url) return muxed
        }
        return null
    }

    private fun relayedRequest(
        request: CastMediaRequest,
        relayedUrl: String,
        kind: CastOriginKind,
    ): CastMediaRequest = request.copy(
        url = relayedUrl,
        mimeType = CastSourcePlanner.relayedMimeType(kind, request.mimeType, request.url),
    )

    /** The same channel, republished through the phone's origin when it is not there already. */
    private fun originVariant(request: CastMediaRequest): CastMediaRequest {
        if (isRelayed(request)) return request
        if (!origin.start()) return request
        val plan = CastSourcePlanner.plan(
            mimeType = request.mimeType,
            url = request.url,
            manifestHeaders = request.manifestHeaders,
            segmentHeaders = request.segmentHeaders,
            origin = origin,
            clearKeys = request.clearKeys,
            sampleAesKiv = request.sampleAesKiv,
        )
        if (plan is CastSourcePlan.Relayed) {
            Log.i(TAG, "origin: retrying ${request.url} through ${plan.url}")
            return relayedRequest(request, plan.url, plan.kind)
        }
        if (plan is CastSourcePlan.Direct) {
            val detected = castContentTypeOrNull(request.mimeType, request.url)
            val kind = when {
                detected == "video/mp2t" -> CastOriginKind.MPEGTS
                detected == null || detected == DEFAULT_CAST_CONTENT_TYPE -> CastOriginKind.HLS
                else -> CastOriginKind.BYTES
            }
            val relayed = origin.publish(
                kind,
                request.url,
                request.manifestHeaders,
                request.segmentHeaders,
                request.clearKeys,
                request.sampleAesKiv,
            )
            if (relayed != null) {
                Log.i(TAG, "origin: relaying direct ${request.url} through $relayed")
                return relayedRequest(request, relayed, kind)
            }
        }
        return request
    }

    /**
     * Republishes an adaptive stream through the app's unified MPEG-TS remuxer (`/mux/<id>.m3u8`),
     * giving legacy/budget Web receivers one clean single-program HLS v3 stream with no fMP4,
     * separate audio renditions, ClearKey/SAMPLE-AES tags, or SSAI discontinuities.
     */
    private fun muxedVariant(sourceRequest: CastMediaRequest): CastMediaRequest? {
        if (!origin.start()) return null
        val detected = castContentTypeOrNull(sourceRequest.mimeType, sourceRequest.url)
        val path = sourceRequest.url.substringBefore('?').substringBefore('#').lowercase()
        val kind = when {
            detected == "application/dash+xml" || path.endsWith(".mpd") -> CastOriginKind.DASH
            detected == null || detected == DEFAULT_CAST_CONTENT_TYPE ||
                path.endsWith(".m3u8") || path.endsWith(".m3u") -> CastOriginKind.HLS
            else -> return null
        }
        val muxUrl = origin.publishMuxed(
            kind = kind,
            url = sourceRequest.url,
            manifestHeaders = sourceRequest.manifestHeaders,
            segmentHeaders = sourceRequest.segmentHeaders,
            clearKeys = sourceRequest.clearKeys,
            sampleAesKiv = sourceRequest.sampleAesKiv,
        ) ?: return null
        return relayedRequest(sourceRequest, muxUrl, CastOriginKind.HLS).copy(live = true)
    }

    private fun attachMediaCallback(client: RemoteMediaClient) {
        if (callbackClient === client) return
        callbackClient?.unregisterCallback(mediaCallback)
        callbackClient = client
        client.registerCallback(mediaCallback)
    }

    private fun cancelRetry() {
        retryRunnable?.let(mainHandler::removeCallbacks)
        retryRunnable = null
    }

    private fun cancelReadyTimeout() {
        readyTimeout?.let(mainHandler::removeCallbacks)
        readyTimeout = null
    }

    private fun cancelStallTimeout() {
        stallTimeout?.let(mainHandler::removeCallbacks)
        stallTimeout = null
        stallArmedForAttempt = -1
    }

    private fun deviceName(session: CastSession): String =
        session.castDevice?.friendlyName?.takeIf { it.isNotBlank() } ?: "Cast device"

    private fun routeDisplayName(route: MediaRouter.RouteInfo): String =
        route.name?.takeIf { it.isNotBlank() }
            ?: route.description?.takeIf { it.isNotBlank() }
            ?: "Cast device"

    private fun <T> guardCast(block: () -> T): Result<T> = runCatching(block)
}
