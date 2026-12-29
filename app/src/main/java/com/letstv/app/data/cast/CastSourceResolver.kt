package com.letstv.app.data.cast

/**
 * Resolves how a channel reaches a receiver, independent of the casting protocol.
 *
 * This is the exact planning path the Chromecast sender uses: DASH is republished as HLS through
 * [CastOrigin], encrypted adaptive manifests are inspected and refused when the receiver cannot
 * decrypt them, ClearKey licences are resolved on the phone, and streams that cannot be fetched by
 * a receiver on its own (headers, keys, MPEG-TS) are relayed. The DLNA sender reuses the same
 * resolves so both protocols accept and refuse the same channel set.
 */
internal class CastSourceResolver(
    private val origin: CastOrigin,
    private val log: (String) -> Unit,
) {

    data class Planned(
        val request: CastMediaRequest,
        val plan: CastSourcePlan,
        val sourceRequest: CastMediaRequest = request,
    ) {
        val rejection: String? get() = (plan as? CastSourcePlan.Rejected)?.reason
    }

    suspend fun plan(request: CastMediaRequest): Planned {
        origin.start()
        var effectiveRequest = request
        val clearKeyUrl = effectiveRequest.clearKeyLicenseUrl
        if (effectiveRequest.clearKeys.isEmpty() && !clearKeyUrl.isNullOrBlank()) {
            val contentType = castContentTypeOrNull(effectiveRequest.mimeType, effectiveRequest.url)
            val kind = when (contentType) {
                "application/dash+xml" -> CastOriginKind.DASH
                "application/x-mpegURL" -> CastOriginKind.HLS
                else -> null
            }
            if (kind != null) {
                val resolved = origin.resolveClearKeys(
                    kind = kind,
                    url = effectiveRequest.url,
                    manifestHeaders = effectiveRequest.manifestHeaders,
                    segmentHeaders = effectiveRequest.segmentHeaders,
                    clearKeyLicenseUrl = clearKeyUrl,
                    licenseHeaders = effectiveRequest.licenseHeaders,
                )
                if (resolved.isNotEmpty()) {
                    effectiveRequest = effectiveRequest.copy(clearKeys = resolved)
                }
            }
        }
        var plan = CastSourcePlanner.plan(
            mimeType = effectiveRequest.mimeType,
            url = effectiveRequest.url,
            manifestHeaders = effectiveRequest.manifestHeaders,
            segmentHeaders = effectiveRequest.segmentHeaders,
            origin = origin,
            clearKeys = effectiveRequest.clearKeys,
            sampleAesKiv = effectiveRequest.sampleAesKiv,
        )
        if (plan is CastSourcePlan.Rejected) {
            return Planned(effectiveRequest, plan)
        }
        if (plan is CastSourcePlan.Direct) {
            val recommended = origin.recommendRelayForDirect(effectiveRequest.url, effectiveRequest.mimeType)
            if (recommended != null) {
                val relayedUrl = origin.publish(
                    kind = recommended,
                    url = effectiveRequest.url,
                    manifestHeaders = effectiveRequest.manifestHeaders,
                    segmentHeaders = effectiveRequest.segmentHeaders,
                    clearKeys = effectiveRequest.clearKeys,
                    sampleAesKiv = effectiveRequest.sampleAesKiv,
                )
                if (relayedUrl != null) {
                    log("origin: direct probe recommends ${recommended.name} relay for ${effectiveRequest.url}")
                    plan = CastSourcePlan.Relayed(relayedUrl, recommended)
                }
            }
        }
        if (plan is CastSourcePlan.Relayed) {
            val inspection = origin.inspect(
                kind = plan.kind,
                url = effectiveRequest.url,
                manifestHeaders = effectiveRequest.manifestHeaders,
                segmentHeaders = effectiveRequest.segmentHeaders,
                clearKeys = effectiveRequest.clearKeys,
                relayedUrl = plan.url,
                sampleAesKiv = effectiveRequest.sampleAesKiv,
            )
            if (inspection.drmProtected) {
                log("origin: ${effectiveRequest.url} is ${inspection.drmLabel ?: "DRM"}-protected")
                return Planned(
                    effectiveRequest,
                    CastSourcePlan.Rejected(
                        "This channel is ${inspection.drmLabel ?: "DRM"}-protected. " +
                            "The default Cast receiver cannot decrypt it, so it stays on the phone.",
                    ),
                )
            }
            val finalKind = inspection.resolvedKind ?: plan.kind
            val finalUrl = if (finalKind != plan.kind) {
                origin.publish(
                    finalKind,
                    effectiveRequest.url,
                    effectiveRequest.manifestHeaders,
                    effectiveRequest.segmentHeaders,
                    effectiveRequest.clearKeys,
                    effectiveRequest.sampleAesKiv,
                ) ?: plan.url
            } else {
                plan.url
            }
            if (finalKind == CastOriginKind.MPEGTS && finalKind != plan.kind && finalUrl != plan.url) {
                origin.inspect(
                    kind = CastOriginKind.MPEGTS,
                    url = effectiveRequest.url,
                    manifestHeaders = effectiveRequest.manifestHeaders,
                    segmentHeaders = effectiveRequest.segmentHeaders,
                    clearKeys = effectiveRequest.clearKeys,
                    relayedUrl = finalUrl,
                    sampleAesKiv = effectiveRequest.sampleAesKiv,
                )
            }
            val liveRequest = if (finalKind == CastOriginKind.MPEGTS) {
                effectiveRequest.copy(live = true)
            } else {
                effectiveRequest
            }
            log("origin: ${effectiveRequest.url} -> $finalUrl")
            return Planned(
                request = relayedRequest(liveRequest, finalUrl, finalKind),
                plan = CastSourcePlan.Relayed(finalUrl, finalKind),
                sourceRequest = effectiveRequest,
            )
        }
        return Planned(effectiveRequest, plan, effectiveRequest)
    }

    private fun relayedRequest(
        request: CastMediaRequest,
        relayedUrl: String,
        kind: CastOriginKind,
    ): CastMediaRequest = request.copy(
        url = relayedUrl,
        mimeType = CastSourcePlanner.relayedMimeType(kind, request.mimeType, request.url),
    )
}
