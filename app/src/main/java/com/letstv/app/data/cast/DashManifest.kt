package com.letstv.app.data.cast

import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * The pieces of a DASH manifest the phone needs to republish a live stream as HLS.
 *
 * The Default Media Receiver has its own DASH client, and it is the weak link: it resolves the
 * live segment window with an older rule set than the phone's Media3, so a time-numbered live
 * window (BBC's `$Number$` segments) or a fragmented live timeline ends on a segment the origin
 * has already dropped, and the receiver goes idle with an error while the phone keeps playing.
 * The phone therefore reads the manifest itself and hands the receiver plain HLS with explicit
 * segment URLs - nothing for the receiver to compute.
 */
data class DashSegmentTemplate(
    val media: String?,
    val initialization: String?,
    val timescale: Long,
    val duration: Long?,
    val startNumber: Long,
    val presentationTimeOffset: Long,
)

/** One `<S>` entry of a segment timeline, with its repeat count. */
data class DashTimelineEntry(
    val startTime: Long?,
    val duration: Long,
    val repeat: Int,
)

/**
 * `<SegmentBase>` metadata for single-file representations: the sidx byte range to read the index
 * from and the optional explicit initialization range (otherwise the bytes before the index are
 * the initialization segment).
 */
data class DashSegmentBase(
    val timescale: Long,
    val presentationTimeOffset: Long,
    val indexRange: String?,
    val initializationRange: String?,
    val initializationSourceUrl: String?,
)

/** One playable representation inside an adaptation set. */
data class DashRepresentation(
    val id: String,
    val mimeType: String,
    val codecs: String?,
    val bandwidth: Long,
    val width: Int?,
    val height: Int?,
    val language: String?,
    val contentType: String,
    val template: DashSegmentTemplate?,
    val timeline: List<DashTimelineEntry>,
    val segmentUrls: List<String>,
    val baseUrl: String = "",
    val role: String? = null,
    val segmentBase: DashSegmentBase? = null,
)

/** The DRM declarations found in a manifest. */
data class DashDrm(
    val schemes: List<String>,
    val hasProtectionBox: Boolean,
    /**
     * The common encryption scheme the manifest declares (`cenc`, `cbcs` or `cbc1`). The phone
     * needs it to undo the protection the way the packager applied it.
     */
    val mp4Scheme: String? = null,
) {
    val declared: Boolean get() = schemes.isNotEmpty() || hasProtectionBox
}

/** A parsed DASH manifest. */
data class DashManifest(
    val sourceUrl: String,
    val baseUrl: String,
    val location: String?,
    val dynamic: Boolean,
    val availabilityStartTimeMs: Long?,
    val publishTimeMs: Long?,
    val minimumUpdatePeriodMs: Long,
    val periodStartMs: Long,
    val periodDurationMs: Long?,
    val representations: List<DashRepresentation>,
    val drm: DashDrm,
) {
    val videoRepresentations: List<DashRepresentation>
        get() = representations.filter { it.contentType == "video" }

    val audioRepresentations: List<DashRepresentation>
        get() = representations.filter { it.contentType == "audio" }
}

/** Parses the subset of DASH the origin needs. */
object DashManifestParser {

    private val isoPatterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
    )

    fun parse(xml: String, manifestUrl: String): DashManifest? {
        val document = try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = false
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            factory.isExpandEntityReferences = false
            factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        } catch (_: Exception) {
            return null
        }
        val root = document.documentElement ?: return null
        if (!root.tagName.substringAfter(':').equals("MPD", ignoreCase = true)) return null

        val baseUrl = DashPlanner.resolveUrl(manifestUrl, firstText(root, "BaseURL")) ?: manifestUrl
        val location = firstText(root, "Location")?.let { DashPlanner.resolveUrl(manifestUrl, it) }
        val dynamic = root.getAttribute("type").equals("dynamic", ignoreCase = true)

        val availabilityStartTimeMs = parseIsoMillis(root.getAttribute("availabilityStartTime"))
        val publishTimeMs = parseIsoMillis(root.getAttribute("publishTime"))
        val periods = children(root, "Period")
        val selected = selectPeriod(periods, dynamic, availabilityStartTimeMs, publishTimeMs) ?: return null
        val period = selected.first
        val periodStartMs = selected.second
        val periodDurationMs = parseDurationMs(period.getAttribute("duration"))
            ?: parseDurationMs(root.getAttribute("mediaPresentationDuration"))
                ?.let { (it - periodStartMs).takeIf { value -> value > 0L } }
        val periodBaseUrl = DashPlanner.resolveUrl(baseUrl, firstText(period, "BaseURL")) ?: baseUrl
        val periodTemplate = children(period, "SegmentTemplate").firstOrNull()
        val periodTimeline = children(period, "SegmentTimeline").firstOrNull()
            ?: periodTemplate?.let { children(it, "SegmentTimeline").firstOrNull() }

        val representations = ArrayList<DashRepresentation>()
        val drmSchemes = ArrayList<String>()
        var hasProtectionBox = false
        var mp4Scheme: String? = null

        children(period, "AdaptationSet").forEach { adaptation ->
            val adaptationBaseUrl = DashPlanner.resolveUrl(periodBaseUrl, firstText(adaptation, "BaseURL"))
                ?: periodBaseUrl
            val role = children(adaptation, "Role").firstOrNull()?.getAttribute("value")?.ifBlank { null }
            children(adaptation, "ContentProtection").forEach { protection ->
                val scheme = protection.getAttribute("schemeIdUri")
                if (scheme.isNotBlank()) drmSchemes.add(scheme)
                mp4Scheme = mp4Scheme ?: protection.getAttribute("value").trim().lowercase()
                    .takeIf { it in setOf("cenc", "cbcs", "cbc1") }
                if (protection.getElementsByTagName("*").length > 0) hasProtectionBox = true
            }
            children(adaptation, "Representation").forEach { representation ->
                val repBaseUrl = DashPlanner.resolveUrl(adaptationBaseUrl, firstText(representation, "BaseURL"))
                    ?: adaptationBaseUrl
                children(representation, "ContentProtection").forEach { protection ->
                    val scheme = protection.getAttribute("schemeIdUri")
                    if (scheme.isNotBlank()) drmSchemes.add(scheme)
                    mp4Scheme = mp4Scheme ?: protection.getAttribute("value").trim().lowercase()
                        .takeIf { it in setOf("cenc", "cbcs", "cbc1") }
                    if (protection.getElementsByTagName("*").length > 0) hasProtectionBox = true
                }
                val template = children(representation, "SegmentTemplate").firstOrNull()
                    ?: children(adaptation, "SegmentTemplate").firstOrNull()
                    ?: periodTemplate
                val timelineElement = children(representation, "SegmentTimeline").firstOrNull()
                    ?: template?.let { children(it, "SegmentTimeline").firstOrNull() }
                    ?: children(adaptation, "SegmentTimeline").firstOrNull()
                    ?: periodTimeline
                val segmentList = children(representation, "SegmentList").firstOrNull()
                    ?: children(adaptation, "SegmentList").firstOrNull()
                val segmentBase = children(representation, "SegmentBase").firstOrNull()
                    ?: children(adaptation, "SegmentBase").firstOrNull()
                    ?: children(period, "SegmentBase").firstOrNull()

                val mimeType = representation.getAttribute("mimeType").ifBlank {
                    adaptation.getAttribute("mimeType")
                }
                val codecs = representation.getAttribute("codecs").ifBlank {
                    adaptation.getAttribute("codecs")
                }
                val contentType = classify(mimeType, codecs, adaptation.getAttribute("contentType"))

                val parsedTemplate = template?.let { parseTemplate(it) } ?: segmentList?.let { list ->
                    val initSource = children(list, "Initialization").firstOrNull()
                        ?.getAttribute("sourceURL")?.ifBlank { null }
                    DashSegmentTemplate(
                        media = null,
                        initialization = initSource,
                        timescale = list.getAttribute("timescale").toLongOrNull() ?: 1L,
                        duration = list.getAttribute("duration").toLongOrNull(),
                        startNumber = list.getAttribute("startNumber").toLongOrNull() ?: 1L,
                        presentationTimeOffset = list.getAttribute("presentationTimeOffset").toLongOrNull() ?: 0L,
                    )
                }

                representations.add(
                    DashRepresentation(
                        id = representation.getAttribute("id"),
                        mimeType = mimeType.ifBlank {
                            if (contentType == "audio") "audio/mp4" else "video/mp4"
                        },
                        codecs = codecs.ifBlank { null },
                        bandwidth = representation.getAttribute("bandwidth").toLongOrNull() ?: 0L,
                        width = representation.getAttribute("width").toIntOrNull(),
                        height = representation.getAttribute("height").toIntOrNull(),
                        language = representation.getAttribute("lang").ifBlank {
                            adaptation.getAttribute("lang").ifBlank { null }
                        },
                        contentType = contentType,
                        template = parsedTemplate,
                        timeline = timelineElement?.let { parseTimeline(it) } ?: emptyList(),
                        segmentUrls = segmentList?.let { list ->
                            children(list, "SegmentURL").map { it.getAttribute("media") }
                        } ?: emptyList(),
                        baseUrl = repBaseUrl,
                        role = role,
                        segmentBase = parseSegmentBase(segmentBase),
                    ),
                )
            }
        }

        return DashManifest(
            sourceUrl = manifestUrl,
            baseUrl = baseUrl,
            location = location,
            dynamic = dynamic,
            availabilityStartTimeMs = availabilityStartTimeMs,
            publishTimeMs = publishTimeMs,
            minimumUpdatePeriodMs = parseDurationMs(root.getAttribute("minimumUpdatePeriod")) ?: 4_000L,
            periodStartMs = periodStartMs,
            periodDurationMs = periodDurationMs,
            representations = representations,
            drm = DashDrm(drmSchemes.distinct(), hasProtectionBox, mp4Scheme),
        )
    }

    private fun selectPeriod(
        periods: List<Element>,
        dynamic: Boolean,
        availabilityStartTimeMs: Long?,
        publishTimeMs: Long?,
    ): Pair<Element, Long>? {
        val withStarts = ArrayList<Pair<Element, Long>>(periods.size)
        var cursorStartMs = 0L
        periods.forEach { period ->
            val explicitStart = parseDurationMs(period.getAttribute("start"))
            val startMs = explicitStart ?: cursorStartMs
            val durationMs = parseDurationMs(period.getAttribute("duration"))
            withStarts.add(period to startMs)
            cursorStartMs = if (durationMs != null) startMs + durationMs else startMs
        }
        val nonEmpty = withStarts.filter { (p, _) -> children(p, "AdaptationSet").isNotEmpty() }
            .ifEmpty { withStarts }
        if (!dynamic) return nonEmpty.firstOrNull()
        val anchor = availabilityStartTimeMs ?: publishTimeMs
        if (anchor != null) {
            val nowOffsetMs = System.currentTimeMillis() - anchor
            val active = nonEmpty.lastOrNull { (period, startMs) ->
                val durationMs = parseDurationMs(period.getAttribute("duration"))
                startMs <= nowOffsetMs + 5_000L &&
                    (durationMs == null || nowOffsetMs <= startMs + durationMs + 5_000L)
            }
            if (active != null) return active
        }
        return nonEmpty.lastOrNull()
    }

    private fun parseTemplate(element: Element) = DashSegmentTemplate(
        media = element.getAttribute("media").ifBlank { null },
        initialization = element.getAttribute("initialization").ifBlank { null },
        timescale = element.getAttribute("timescale").toLongOrNull() ?: 1L,
        duration = element.getAttribute("duration").toLongOrNull(),
        startNumber = element.getAttribute("startNumber").toLongOrNull() ?: 1L,
        presentationTimeOffset = element.getAttribute("presentationTimeOffset").toLongOrNull() ?: 0L,
    )

    private fun parseSegmentBase(element: Element?): DashSegmentBase? {
        if (element == null) return null
        val initialization = children(element, "Initialization").firstOrNull()
        return DashSegmentBase(
            timescale = element.getAttribute("timescale").toLongOrNull()?.takeIf { it > 0L } ?: 1L,
            presentationTimeOffset = element.getAttribute("presentationTimeOffset").toLongOrNull() ?: 0L,
            indexRange = element.getAttribute("indexRange").ifBlank { null },
            initializationRange = initialization?.getAttribute("range")?.ifBlank { null },
            initializationSourceUrl = initialization?.getAttribute("sourceURL")?.ifBlank { null },
        )
    }

    private fun parseTimeline(element: Element): List<DashTimelineEntry> =
        children(element, "S").map { entry ->
            DashTimelineEntry(
                startTime = entry.getAttribute("t").toLongOrNull(),
                duration = entry.getAttribute("d").toLongOrNull() ?: 0L,
                repeat = entry.getAttribute("r").toIntOrNull() ?: 0,
            )
        }

    private fun classify(mimeType: String, codecs: String, declared: String): String {
        if (mimeType.startsWith("video", ignoreCase = true)) return "video"
        if (mimeType.startsWith("audio", ignoreCase = true)) return "audio"
        if (mimeType.startsWith("text", ignoreCase = true) || mimeType.contains("vtt", ignoreCase = true)) {
            return "text"
        }
        if (declared.equals("video", ignoreCase = true)) return "video"
        if (declared.equals("audio", ignoreCase = true)) return "audio"
        if (codecs.startsWith("avc", ignoreCase = true) ||
            codecs.startsWith("hev", ignoreCase = true) ||
            codecs.startsWith("hvc", ignoreCase = true) ||
            codecs.startsWith("vp0", ignoreCase = true) ||
            codecs.startsWith("vp8", ignoreCase = true) ||
            codecs.startsWith("vp9", ignoreCase = true) ||
            codecs.startsWith("av01", ignoreCase = true)
        ) {
            return "video"
        }
        if (codecs.startsWith("mp4a", ignoreCase = true) || codecs.startsWith("ac-3", ignoreCase = true)) {
            return "audio"
        }
        return "unknown"
    }

    private fun children(parent: Element, tag: String): List<Element> {
        val result = ArrayList<Element>()
        val nodes = parent.childNodes
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val element = node as Element
            val name = element.tagName.substringAfter(':')
            if (name.equals(tag, ignoreCase = true)) result.add(element)
        }
        return result
    }

    private fun firstText(parent: Element, tag: String): String? =
        children(parent, tag).firstOrNull()?.textContent?.trim()?.ifBlank { null }

    internal fun parseDurationMs(value: String?): Long? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (!raw.startsWith("P", ignoreCase = true)) return null
        var index = 1
        var total = 0.0
        var number = StringBuilder()
        var sawField = false
        while (index < raw.length) {
            val char = raw[index]
            if (char.isDigit() || char == '.' || char == '-' || char == '+') {
                number.append(char)
                index++
                continue
            }
            val amount = number.toString().toDoubleOrNull() ?: 0.0
            number = StringBuilder()
            when (char.uppercaseChar()) {
                'Y' -> total += amount * 365 * 24 * 3600
                'D' -> total += amount * 24 * 3600
                'H' -> total += amount * 3600
                'M' -> total += amount * 60
                'S' -> total += amount
                'T' -> Unit
                else -> return null
            }
            sawField = true
            index++
        }
        return if (sawField) (total * 1000).toLong() else null
    }

    internal fun parseIsoMillis(value: String?): Long? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        runCatching { return java.time.Instant.parse(raw).toEpochMilli() }
        runCatching { return java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli() }
        for (pattern in isoPatterns) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.timeZone = TimeZone.getTimeZone("UTC")
                return format.parse(raw)?.time
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }
}

/** One segment the origin will publish. */
data class PlannedSegment(
    val url: String,
    val durationMs: Long,
    /** The presentation time of the segment, measured from the start of the period. */
    val startTimeMs: Long,
    /** The number the segment carries in the URL template. */
    val sequence: Long,
)

/** A span of presentation time the renditions share. */
data class DashWindow(
    val startMs: Long,
    val endMs: Long,
)

/**
 * Turns a parsed manifest into the live segment window the receiver will play.
 *
 * The window is the same for every rendition: the newest complete segments that all renditions
 * can serve, so the audio never runs ahead of the video.
 */
object DashPlanner {

    /** How many segments the published window carries. Three keeps the receiver close to live. */
    const val WINDOW_SEGMENTS = 3

    fun selectVideo(manifest: DashManifest): DashRepresentation? =
        manifest.videoRepresentations
            .filter { it.template != null || it.segmentUrls.isNotEmpty() }
            .let { candidates ->
                val capped = candidates.filter { (it.height ?: 0) <= 1080 }
                val pool = capped.ifEmpty { candidates }
                pool.maxByOrNull { it.bandwidth }
            }

    /**
     * Ordered video ABR ladder for Cast (`<= 1080p`). The first entry is chosen for broad hardware
     * compatibility (H.264 up to Level 4.1 when present), followed by other distinct tiers so the
     * receiver can adapt up or down.
     */
    fun selectCastVideos(manifest: DashManifest): List<DashRepresentation> {
        val candidates = manifest.videoRepresentations
            .filter { it.template != null || it.segmentUrls.isNotEmpty() }
        if (candidates.isEmpty()) return emptyList()
        val capped = candidates.filter { (it.height ?: 0) <= 1080 }.ifEmpty { candidates }
        val sorted = capped.sortedByDescending { it.bandwidth }
        val primary = sorted.firstOrNull { isBroadCastVideo(it) } ?: sorted.first()
        val ladder = ArrayList<DashRepresentation>(5)
        ladder.add(primary)
        sorted.forEach { rep ->
            if (rep.id != primary.id && ladder.size < 5) {
                ladder.add(rep)
            }
        }
        return ladder
    }

    private fun isBroadCastVideo(rep: DashRepresentation): Boolean {
        val codec = rep.codecs?.trim()?.lowercase() ?: return true
        if (!codec.startsWith("avc1.") && !codec.startsWith("avc3.")) return false
        val profileLevel = codec.substringAfter('.')
        if (profileLevel.length < 6) return true
        val level = profileLevel.substring(4, 6).toIntOrNull(16) ?: return true
        return level <= 0x29 // Level 4.1 (41 decimal)
    }

    private val secondaryAudioRoles = setOf("alternate", "description", "commentary", "dub", "supplementary")

    fun selectAudio(manifest: DashManifest): DashRepresentation? =
        manifest.audioRepresentations
            .filter { it.template != null || it.segmentUrls.isNotEmpty() }
            .let { candidates ->
                val explicitMain = candidates.filter { it.role.equals("main", ignoreCase = true) }
                val primary = explicitMain.ifEmpty {
                    candidates.filter { it.role?.lowercase() !in secondaryAudioRoles }
                }.ifEmpty { candidates }
                val aac = primary.filter {
                    it.codecs?.contains("mp4a", ignoreCase = true) == true
                }
                aac.ifEmpty { primary }.maxByOrNull { it.bandwidth }
            }

    /** Resolves an initialization template (expanding `$RepresentationID$` / `$Bandwidth$`). */
    fun expandInitializationUrl(
        baseUrl: String,
        representation: DashRepresentation,
        template: DashSegmentTemplate,
    ): String? {
        val raw = template.initialization ?: return null
        val expanded = expandTemplate(raw, representation, template, null, template.startNumber)
        return resolveUrl(baseUrl, expanded)
    }

    /**
     * The live edge in media time, measured from the start of the period. A segment is playable
     * once its own end has passed this point.
     */
    fun liveEdgeMs(manifest: DashManifest, nowMs: Long): Long {
        if (!manifest.dynamic) return manifest.periodDurationMs ?: Long.MAX_VALUE / 4
        val anchor = manifest.availabilityStartTimeMs
            ?: manifest.publishTimeMs
            ?: return nowMs - manifest.periodStartMs
        return nowMs - anchor - manifest.periodStartMs
    }

    /**
     * The segments a rendition can serve, ordered by presentation time.
     *
     * The window end is the live edge for a live stream: only the segments that have already
     * ended are published, because a segment still being written would stall the receiver.
     */
    fun segments(
        manifest: DashManifest,
        representation: DashRepresentation,
        windowEndMs: Long,
    ): List<PlannedSegment> {
        val template = representation.template ?: return emptyList()
        val timescale = template.timescale.coerceAtLeast(1L)
        val effectiveBase = representation.baseUrl.ifBlank { manifest.baseUrl }
        if (representation.segmentUrls.isNotEmpty()) {
            val duration = segmentListDuration(manifest, representation)
            return representation.segmentUrls.mapIndexed { index, media ->
                PlannedSegment(
                    url = resolveUrl(effectiveBase, media) ?: media,
                    durationMs = duration,
                    startTimeMs = index * duration,
                    sequence = index.toLong(),
                )
            }
        }
        val mediaTemplate = template.media ?: return emptyList()
        val offsetMs = template.presentationTimeOffset * 1000 / timescale
        if (representation.timeline.isNotEmpty()) {
            return expandTimeline(manifest, effectiveBase, representation, template, mediaTemplate, timescale)
        }
        val duration = template.duration ?: return emptyList()
        val durationMs = duration * 1000 / timescale
        if (durationMs <= 0L) return emptyList()
        val lastIndex = (windowEndMs.toDouble() * timescale / (duration.toDouble() * 1000.0)).toLong() - 1
        if (lastIndex < 0L) return emptyList()
        val first = (lastIndex - (WINDOW_SEGMENTS + 2)).coerceAtLeast(0L)
        val result = ArrayList<PlannedSegment>()
        for (index in first..lastIndex) {
            val number = template.startNumber + index
            result.add(
                PlannedSegment(
                    url = resolveUrl(
                        effectiveBase,
                        expandTemplate(mediaTemplate, representation, template, null, number),
                    ) ?: "",
                    durationMs = durationMs,
                    startTimeMs = (index.toDouble() * duration * 1000.0 / timescale).toLong() - offsetMs,
                    sequence = number,
                ),
            )
        }
        return result
    }

    private fun expandTimeline(
        manifest: DashManifest,
        baseUrl: String,
        representation: DashRepresentation,
        template: DashSegmentTemplate,
        mediaTemplate: String,
        timescale: Long,
    ): List<PlannedSegment> {
        val result = ArrayList<PlannedSegment>()
        var cursor = 0L
        var index = 0L
        representation.timeline.forEach { entry ->
            val durationMs = entry.duration * 1000 / timescale
            val start = entry.startTime ?: cursor
            if (entry.duration <= 0L) return@forEach
            val repeat = when {
                entry.repeat >= 0 -> entry.repeat
                else -> repeatUntilPeriodEnd(manifest, start, entry.duration)
            }
            for (repeatIndex in 0..repeat) {
                val segmentStart = start + repeatIndex * entry.duration
                val number = template.startNumber + index
                result.add(
                    PlannedSegment(
                        url = resolveUrl(
                            baseUrl,
                            expandTemplate(mediaTemplate, representation, template, segmentStart, number),
                        ) ?: "",
                        durationMs = durationMs,
                        startTimeMs = (segmentStart - template.presentationTimeOffset) * 1000 / timescale,
                        sequence = number,
                    ),
                )
                index++
            }
            cursor = start + (repeat + 1) * entry.duration
        }
        return result
    }

    /** A negative repeat count means "keep going until the period ends". */
    private fun repeatUntilPeriodEnd(
        manifest: DashManifest,
        start: Long,
        duration: Long,
    ): Int {
        val periodEnd = manifest.periodDurationMs?.let { it * 1000 } ?: return 15
        val available = ((periodEnd - start) / duration).coerceAtLeast(0L)
        return available.coerceAtMost(64L).toInt()
    }

    private fun segmentListDuration(manifest: DashManifest, representation: DashRepresentation): Long {
        val template = representation.template
        val timescale = template?.timescale?.coerceAtLeast(1L) ?: 1L
        val declared = template?.duration
        if (declared != null && declared > 0L) return declared * 1000 / timescale
        val period = manifest.periodDurationMs
        if (period != null && period > 0L && representation.segmentUrls.isNotEmpty()) {
            return period / representation.segmentUrls.size
        }
        return 4_000L
    }

    /**
     * The window the renditions share: the newest complete segments that every rendition can
     * serve. The start is the latest of the renditions' first segments, so no rendition is
     * asked for content it does not have.
     */
    fun commonWindow(
        manifest: DashManifest,
        representations: List<DashRepresentation>,
        nowMs: Long,
    ): DashWindow? {
        val edge = liveEdgeMs(manifest, nowMs)
        val candidates = representations.mapNotNull { representation ->
            val all = segments(manifest, representation, edge)
            if (all.isEmpty()) return@mapNotNull null
            val complete = all.filter { it.startTimeMs + it.durationMs <= edge }.ifEmpty { all }
            representation to complete.takeLast(WINDOW_SEGMENTS)
        }
        if (candidates.isEmpty()) return null
        val end = candidates.minOf { (_, window) ->
            window.last().startTimeMs + window.last().durationMs
        }
        val trimmed = candidates.map { (representation, window) ->
            representation to window.filter { it.startTimeMs < end }
        }
        val start = trimmed.maxOf { (_, window) -> window.first().startTimeMs }
        return DashWindow(start, end)
    }

    /** The segments of [representation] that cover [window]. */
    fun covering(
        manifest: DashManifest,
        representation: DashRepresentation,
        window: DashWindow,
    ): List<PlannedSegment> =
        segments(manifest, representation, window.endMs).filter {
            it.startTimeMs < window.endMs && it.startTimeMs + it.durationMs > window.startMs
        }

    /**
     * Every segment of [representation] up to [windowEndMs], starting with the first one. Used when
     * recording VOD content. Timeline and SegmentList manifests expand their full list; a duration
     * template is walked from index 0, with the final segment included even when the presentation
     * duration does not divide evenly.
     */
    fun allSegments(
        manifest: DashManifest,
        representation: DashRepresentation,
        windowEndMs: Long,
    ): List<PlannedSegment> = rangeSegments(manifest, representation, windowEndMs, recentCount = null)

    /** The newest [count] segments ending before [windowEndMs]. Used for live recording. */
    fun recentSegments(
        manifest: DashManifest,
        representation: DashRepresentation,
        windowEndMs: Long,
        count: Int,
    ): List<PlannedSegment> = rangeSegments(manifest, representation, windowEndMs, recentCount = count.coerceAtLeast(1))

    private fun rangeSegments(
        manifest: DashManifest,
        representation: DashRepresentation,
        windowEndMs: Long,
        recentCount: Int?,
    ): List<PlannedSegment> {
        val template = representation.template ?: return emptyList()
        val timescale = template.timescale.coerceAtLeast(1L)
        val effectiveBase = representation.baseUrl.ifBlank { manifest.baseUrl }
        if (representation.segmentUrls.isNotEmpty()) {
            val duration = segmentListDuration(manifest, representation)
            val all = representation.segmentUrls.mapIndexed { index, media ->
                PlannedSegment(
                    url = resolveUrl(effectiveBase, media) ?: media,
                    durationMs = duration,
                    startTimeMs = index * duration,
                    sequence = index.toLong(),
                )
            }
            return if (recentCount == null) all else all.takeLast(recentCount)
        }
        val mediaTemplate = template.media ?: return emptyList()
        val offsetMs = template.presentationTimeOffset * 1000 / timescale
        if (representation.timeline.isNotEmpty()) {
            val all = expandTimeline(manifest, effectiveBase, representation, template, mediaTemplate, timescale)
            if (recentCount == null) return all
            val visible = all.filter { it.startTimeMs < windowEndMs }
            return (visible.ifEmpty { all }).takeLast(recentCount)
        }
        val duration = template.duration ?: return emptyList()
        val durationMs = duration * 1000 / timescale
        if (durationMs <= 0L) return emptyList()
        val lastIndex: Long = if (recentCount == null) {
            if (windowEndMs >= Long.MAX_VALUE / 8) {
                -1L
            } else {
                val exact = windowEndMs.toDouble() * timescale / (duration.toDouble() * 1000.0)
                kotlin.math.ceil(exact).toLong() - 1L
            }
        } else {
            if (windowEndMs >= Long.MAX_VALUE / 8) {
                -1L
            } else {
                val exact = windowEndMs.toDouble() * timescale / (duration.toDouble() * 1000.0)
                kotlin.math.floor(exact).toLong() - 1L
            }
        }
        if (lastIndex < 0L) return emptyList()
        val first = if (recentCount == null) 0L else (lastIndex - (recentCount - 1)).coerceAtLeast(0L)
        val result = ArrayList<PlannedSegment>()
        for (index in first..lastIndex) {
            val number = template.startNumber + index
            result.add(
                PlannedSegment(
                    url = resolveUrl(
                        effectiveBase,
                        expandTemplate(mediaTemplate, representation, template, null, number),
                    ) ?: "",
                    durationMs = durationMs,
                    startTimeMs = (index.toDouble() * duration * 1000.0 / timescale).toLong() - offsetMs,
                    sequence = number,
                ),
            )
        }
        return result
    }

    private val numberToken = Regex("\\\$Number(?:%0(\\d+)d)?\\\$")
    private val timeToken = Regex("\\\$Time(?:%0(\\d+)d)?\\\$")

    private fun expandTemplate(
        template: String,
        representation: DashRepresentation,
        segmentTemplate: DashSegmentTemplate,
        time: Long?,
        number: Long,
    ): String {
        val withIds = template
            .replace("\$\$", "\u0000")
            .replace("\$RepresentationID\$", representation.id)
            .replace("\$Bandwidth\$", representation.bandwidth.toString())
        val withTime = timeToken.replace(withIds) { match ->
            formatToken(time ?: 0L, match.groupValues[1])
        }
        val withNumber = numberToken.replace(withTime) { match ->
            formatToken(number, match.groupValues[1])
        }
        return withNumber.replace("\u0000", "$")
    }

    private fun formatToken(value: Long, widthText: String): String {
        val width = widthText.toIntOrNull() ?: return value.toString()
        return value.toString().padStart(width.coerceAtMost(32), '0')
    }

    /** Resolves a possibly relative URI against a base URL. */
    fun resolveUrl(base: String, raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value
        val baseUrl = base.toHttpUrlOrNull() ?: return null
        return baseUrl.resolve(value)?.toString()
    }
}
