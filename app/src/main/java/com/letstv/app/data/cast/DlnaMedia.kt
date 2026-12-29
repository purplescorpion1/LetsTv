package com.letstv.app.data.cast

/** Outcome of preparing a planned channel for a DLNA renderer. */
sealed interface DlnaPreparation {
    data class Ready(val delivery: DlnaDelivery) : DlnaPreparation
    data class Blocked(val reason: String) : DlnaPreparation
}

/**
 * Turns a channel the shared [CastSourceResolver] already planned into a DLNA delivery.
 *
 * Relayed sources already point at [CastOrigin] (HLS/DASH/MPEG-TS as clear HLS, progressive media
 * as a header-forwarding blob). A source the Cast path hands over directly is published through the
 * same origin here so the television reaches it over plain LAN HTTP with the channel's headers,
 * and a direct adaptive source is checked for DRM exactly like a relayed one before the TV is told
 * to play it.
 */
internal suspend fun prepareDlnaDelivery(
    planned: CastSourceResolver.Planned,
    origin: CastOrigin,
    log: (String) -> Unit,
): DlnaPreparation {
    val rejected = planned.plan as? CastSourcePlan.Rejected
    if (rejected != null) {
        return DlnaPreparation.Blocked(rejected.reason.replace("default Cast receiver", "TV"))
    }
    val request = planned.request
    val base = origin.baseUrl
    val originPath = base?.let { prefix ->
        if (request.url.startsWith(prefix)) request.url.removePrefix(prefix) else null
    }
    val audioOnly = isAudioOnlyRequest(request)
    if (originPath != null) {
        return when {
            originPath.startsWith("/dash/") ||
                originPath.startsWith("/hls/") ||
                originPath.startsWith("/ts/") ->
                DlnaPreparation.Ready(DlnaDelivery.Adaptive(request.url, audioOnly))

            originPath.startsWith("/blob/") -> DlnaPreparation.Ready(
                DlnaDelivery.Progressive(
                    url = request.url,
                    mimeType = castContentTypeOrNull(request.mimeType, request.url) ?: DEFAULT_CAST_CONTENT_TYPE,
                    audioOnly = audioOnly,
                ),
            )

            else -> DlnaPreparation.Blocked("Couldn't prepare this channel for the TV")
        }
    }

    val contentType = castContentTypeOrNull(request.mimeType, request.url)
    suspend fun blockedByDrm(inspection: CastOriginInspection): DlnaPreparation? =
        if (inspection.drmProtected) {
            DlnaPreparation.Blocked(
                "This channel is ${inspection.drmLabel ?: "DRM"}-protected. " +
                    "The TV can't decrypt it, so it stays on the phone.",
            )
        } else {
            null
        }

    suspend fun prepareHlsOrInspect(): DlnaPreparation {
        val relayed = origin.publish(
            CastOriginKind.HLS,
            request.url,
            request.manifestHeaders,
            request.segmentHeaders,
            request.clearKeys,
            request.sampleAesKiv,
        )
        if (relayed != null) {
            val inspection = origin.inspect(
                kind = CastOriginKind.HLS,
                url = request.url,
                manifestHeaders = request.manifestHeaders,
                segmentHeaders = request.segmentHeaders,
                clearKeys = request.clearKeys,
                relayedUrl = relayed,
                sampleAesKiv = request.sampleAesKiv,
            )
            blockedByDrm(inspection)?.let { return it }
            val resolvedKind = inspection.resolvedKind
            if (resolvedKind == CastOriginKind.MPEGTS) {
                val tsUrl = origin.publish(
                    CastOriginKind.MPEGTS,
                    request.url,
                    request.manifestHeaders,
                    request.segmentHeaders,
                    request.clearKeys,
                    request.sampleAesKiv,
                )
                return DlnaPreparation.Ready(DlnaDelivery.Adaptive(tsUrl ?: relayed, audioOnly))
            }
            if (resolvedKind == CastOriginKind.BYTES) {
                val mime = castContentTypeOrNull(request.mimeType, request.url) ?: "video/mp4"
                val blobUrl = origin.publishBytes(request.url, request.segmentHeaders, mime)
                return DlnaPreparation.Ready(DlnaDelivery.Progressive(blobUrl ?: request.url, mime, audioOnly))
            }
            return DlnaPreparation.Ready(DlnaDelivery.Adaptive(relayed, audioOnly))
        }
        return DlnaPreparation.Ready(DlnaDelivery.Adaptive(request.url, audioOnly))
    }

    return when (contentType) {
        "application/x-mpegURL" -> prepareHlsOrInspect()

        "application/dash+xml" -> {
            val relayed = origin.publish(
                CastOriginKind.DASH,
                request.url,
                request.manifestHeaders,
                request.segmentHeaders,
                request.clearKeys,
                request.sampleAesKiv,
            ) ?: return DlnaPreparation.Blocked("Couldn't relay this channel for the TV")
            val inspection = origin.inspect(
                kind = CastOriginKind.DASH,
                url = request.url,
                manifestHeaders = request.manifestHeaders,
                segmentHeaders = request.segmentHeaders,
                clearKeys = request.clearKeys,
                relayedUrl = relayed,
                sampleAesKiv = request.sampleAesKiv,
            )
            blockedByDrm(inspection)?.let { return it }
            DlnaPreparation.Ready(DlnaDelivery.Adaptive(relayed, audioOnly))
        }

        "video/mp2t" -> {
            val relayed = origin.publish(
                CastOriginKind.MPEGTS,
                request.url,
                request.manifestHeaders,
                request.segmentHeaders,
                request.clearKeys,
                request.sampleAesKiv,
            )
            if (relayed != null) {
                DlnaPreparation.Ready(DlnaDelivery.Adaptive(relayed, audioOnly))
            } else {
                DlnaPreparation.Ready(DlnaDelivery.Progressive(request.url, contentType, audioOnly))
            }
        }

        "application/vnd.ms-sstr+xml" -> DlnaPreparation.Ready(
            DlnaDelivery.Smooth(
                url = request.url,
                manifestHeaders = request.manifestHeaders,
                segmentHeaders = request.segmentHeaders,
                audioOnly = audioOnly,
            ),
        )

        else -> {
            val mime = contentType ?: DEFAULT_CAST_CONTENT_TYPE
            if (mime == DEFAULT_CAST_CONTENT_TYPE) {
                // Neither the playlist nor the probe said what the stream is: inspect and republish
                // as HLS or MPEG-TS so extensionless portals and encrypted streams resolve cleanly.
                prepareHlsOrInspect()
            } else {
                val relayed = origin.publishBytes(request.url, request.segmentHeaders, mime)
                DlnaPreparation.Ready(DlnaDelivery.Progressive(relayed ?: request.url, mime, audioOnly))
            }
        }
    }
}

/**
 * Turns a [DlnaDelivery] into the ordered list of URLs a renderer should be offered.
 *
 * For adaptive sources the phone's TS relay is preferred whenever the renderer advertises
 * MPEG-TS (or advertises nothing): progressive MPEG-TS is the format DLNA televisions implement
 * most consistently, and the relay also joins separate audio renditions and remuxes fMP4 to TS.
 * A renderer that lists HLS but not MPEG-TS gets the clear HLS URL first. Either way the other
 * delivery stays in the list as a fallback if the first one never starts playing.
 */
internal fun buildDlnaPlayables(
    delivery: DlnaDelivery,
    sink: List<DlnaProtocolEntry>,
    origin: CastOrigin,
): List<DlnaPlayable> = when (delivery) {
    is DlnaDelivery.Progressive -> listOf(
        DlnaPlayable(
            url = delivery.url,
            mimeType = DlnaProtocol.selectSpelling(sink, delivery.mimeType),
            seekable = true,
            audioOnly = delivery.audioOnly,
            label = "progressive",
        ),
    )

    is DlnaDelivery.Adaptive -> {
        val hlsSpelling = DlnaProtocol.hlsSpelling(sink)
        val tsSpelling = DlnaProtocol.mpegTsSpelling(sink)
        val hls = DlnaPlayable(
            url = delivery.hlsUrl,
            mimeType = hlsSpelling ?: DlnaProtocol.DEFAULT_HLS_MIME,
            seekable = false,
            audioOnly = delivery.audioOnly,
            label = "hls",
        )
        val tsMime = tsSpelling ?: DlnaProtocol.DEFAULT_TS_MIME
        val tsRelay = origin.publishDlnaTs(DlnaRelaySource.Hls(delivery.hlsUrl), tsMime)?.let { url ->
            DlnaPlayable(
                url = url,
                mimeType = tsMime,
                seekable = false,
                audioOnly = delivery.audioOnly,
                label = "ts-relay",
            )
        }
        val preferHls = tsSpelling == null && hlsSpelling != null
        if (preferHls) {
            listOfNotNull(hls, tsRelay)
        } else {
            listOfNotNull(tsRelay, hls)
        }
    }

    is DlnaDelivery.Smooth -> {
        val tsMime = DlnaProtocol.mpegTsSpelling(sink) ?: DlnaProtocol.DEFAULT_TS_MIME
        val relay = origin.publishDlnaTs(
            DlnaRelaySource.Smooth(delivery.url, delivery.manifestHeaders, delivery.segmentHeaders),
            tsMime,
        )?.let { url ->
            DlnaPlayable(
                url = url,
                mimeType = tsMime,
                seekable = false,
                audioOnly = delivery.audioOnly,
                label = "smooth-relay",
            )
        }
        listOfNotNull(relay)
    }
}

internal fun isAudioOnlyRequest(request: CastMediaRequest): Boolean {
    val contentType = castContentTypeOrNull(request.mimeType, request.url)
    return contentType?.startsWith("audio/") == true
}
