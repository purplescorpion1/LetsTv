package com.letstv.app.data.recording

import com.letstv.app.data.cast.CencDecryptor
import com.letstv.app.data.cast.DashManifest
import com.letstv.app.data.cast.DashManifestParser
import com.letstv.app.data.cast.DashPlanner
import com.letstv.app.data.cast.DashRepresentation
import com.letstv.app.data.cast.PlannedSegment
import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.ClearKeys
import com.letstv.app.data.player.SampleAesKeys
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

/**
 * Records a DASH channel without a player.
 *
 *  - The MPD is read directly; the highest-bandwidth video representation and its main audio
 *    representation are recorded together.
 *  - fMP4 segments (the normal DASH case) are decrypted with ClearKey material from the channel
 *    (`license_key` kid:key, or a ClearKey licence server), then remuxed by [Fmp4TsRemuxer] into
 *    one MPEG-TS file.
 *  - DASH with MPEG-TS segments (no initialization attribute) is recorded by copying the TS
 *    segments, joining separate video/audio TS representations with [CombinedTsWriter].
 *  - VOD manifests (`type="static"`) record every listed segment and finish early; live manifests
 *    poll the MPD, take the newest completed segment first and then every new segment as it appears.
 *  - SegmentTemplate (`$Number$`, `$Time$`, timelines), SegmentList and SegmentBase (single
 *    indexed MP4: the sidx references and the initialization range are fetched by HTTP Range)
 *    are supported. Widevine/PlayReady-only keys are rejected with a clear message.
 */
internal class DashRecorder(
    client: OkHttpClient,
    private val rootUrl: String,
    private val manifestHeaders: Map<String, String>,
    private val segmentHeaders: Map<String, String>,
    private val channel: Channel,
    private val openOutput: (extension: String) -> RecordingOutput,
    private val initialBytes: Long = 0L,
) {

    private val http = RecordingHttp(client)

    private enum class Mode { FMP4, TS_RAW, TS_COMBINED }

    private data class BaseReference(
        val offset: Long,
        val length: Long,
        val startTimeMs: Long,
        val durationMs: Long,
    )

    private class Track(
        val role: MediaKind,
        var representation: DashRepresentation,
        val config: Fmp4TrackConfig?,
        val protection: CencDecryptor.Protection?,
        val tsInfo: TsProgramInfo? = null,
        val baseUrl: String? = null,
        val baseIndexRange: HlsByteRange? = null,
        val baseRanges: MutableMap<String, HlsByteRange> = HashMap(),
        val baseReferences: MutableList<BaseReference> = ArrayList(),
        val baseSeenOffsets: MutableSet<Long> = HashSet(),
        val baseNew: ArrayDeque<PlannedSegment> = ArrayDeque(),
    )

    private class Loaded(val finalUrl: String, val manifest: DashManifest)

    private class Setup(
        val manifest: DashManifest,
        val tracks: List<Track>,
        val mode: Mode,
        val pollDelayMs: Long,
    )

    private var output: RecordingOutput? = null
    private var remuxer: Fmp4TsRemuxer? = null
    private var combinedTs: CombinedTsWriter? = null
    private var mode: Mode = Mode.FMP4

    suspend fun record(shouldStop: () -> Boolean, onProgress: (Long) -> Unit): Long {
        val loaded = loadManifest(rootUrl)
        val staticKeys = ClearKeys.parse(channel.licenseKey.orEmpty())
            ?.takeIf { it.isNotEmpty() }
            ?: SampleAesKeys.materialFor(channel.licenseType, channel.licenseKey)?.keys.orEmpty()
        val setup = prepare(loaded, staticKeys)
        try {
            openWriter(setup)
            if (setup.manifest.dynamic) {
                recordLive(setup, shouldStop, onProgress)
            } else {
                recordVod(setup, shouldStop, onProgress)
            }
            onProgress(progress())
        } finally {
            remuxer?.flush()
            combinedTs?.flush()
            output?.flush()
            output?.close()
        }
        return progress()
    }

    private fun progress(): Long = initialBytes + (output?.bytesWritten ?: 0L)

    // ------------------------------------------------------------------ setup

    private fun loadManifest(url: String): Loaded {
        val fetched = http.get(url, manifestHeaders, MAX_MANIFEST_BYTES)
            ?: throw IOException("DASH manifest could not be downloaded.")
        val text = String(fetched.bytes, Charsets.UTF_8)
        val manifest = DashManifestParser.parse(text, fetched.finalUrl)
            ?: throw IOException("DASH manifest could not be parsed.")
        return Loaded(fetched.finalUrl, manifest)
    }

    private fun prepare(loaded: Loaded, staticKeys: List<ClearKey>): Setup {
        val manifest = loaded.manifest
        val videoRep = DashPlanner.selectVideo(manifest)
            ?: manifest.videoRepresentations
                .filter { it.segmentBase != null }
                .let { candidates ->
                    val capped = candidates.filter { (it.height ?: 0) <= 1080 }
                    capped.ifEmpty { candidates }.maxByOrNull { it.bandwidth }
                }
        val audioRep = DashPlanner.selectAudio(manifest)
            ?: manifest.audioRepresentations
                .filter { it.segmentBase != null }
                .maxByOrNull { it.bandwidth }
        if (videoRep == null && audioRep == null) {
            throw IOException("This DASH manifest has no video or audio representation that can be recorded.")
        }
        val errors = ArrayList<String>()
        val video = videoRep?.let { rep ->
            try {
                prepareTrack(loaded, rep, MediaKind.VIDEO, staticKeys)
            } catch (failure: IOException) {
                errors.add(failure.message ?: "The DASH video track could not be prepared.")
                if (audioRep == null) throw failure
                null
            }
        }
        val audio = audioRep?.let { rep ->
            try {
                prepareTrack(loaded, rep, MediaKind.AUDIO, staticKeys)
            } catch (failure: IOException) {
                errors.add(failure.message ?: "The DASH audio track could not be prepared.")
                if (videoRep == null) throw failure
                null
            }
        }
        val prepared = listOfNotNull(video, audio)
        if (videoRep != null && video == null && errors.isNotEmpty()) {
            throw IOException(errors.first())
        }
        if (prepared.isEmpty()) {
            throw IOException(errors.firstOrNull() ?: "This DASH stream can't be recorded.")
        }
        val anyFmp4 = prepared.any { it.config != null }
        val anyTs = prepared.any { it.config == null }
        if (anyFmp4 && anyTs) {
            throw IOException("This DASH stream mixes MPEG-TS and fMP4 segments, which can't be recorded together.")
        }
        val tracks: List<Track>
        val mode: Mode
        if (anyFmp4) {
            tracks = prepared
            mode = Mode.FMP4
        } else {
            val videoTrack = prepared.firstOrNull { it.role == MediaKind.VIDEO }
            val audioTrack = prepared.firstOrNull { it.role == MediaKind.AUDIO }
            if (videoTrack == null) {
                tracks = prepared
                mode = Mode.TS_RAW
            } else if (videoTrack.tsInfo?.hasAudio == true || audioTrack == null) {
                tracks = listOf(videoTrack)
                mode = Mode.TS_RAW
            } else {
                tracks = prepared
                mode = Mode.TS_COMBINED
            }
        }
        val duration = tracks.firstNotNullOfOrNull { track ->
            if (track.baseReferences.isNotEmpty()) {
                track.baseReferences.first().durationMs
            } else {
                firstPlanned(manifest, track.representation)?.durationMs
            }
        } ?: 2_000L
        val pollDelayMs = (duration / 2).coerceIn(1_000L, 4_000L)
        return Setup(manifest, tracks, mode, pollDelayMs)
    }

    private fun prepareTrack(
        loaded: Loaded,
        rep: DashRepresentation,
        role: MediaKind,
        staticKeys: List<ClearKey>,
    ): Track {
        val manifest = loaded.manifest
        if (rep.template == null && rep.segmentBase != null) {
            return prepareSegmentBaseTrack(loaded, rep, role, staticKeys)
        }
        val template = rep.template
            ?: throw IOException("This DASH representation has no segment template.")
        val base = rep.baseUrl.ifBlank { manifest.baseUrl }
        val initUrl = DashPlanner.expandInitializationUrl(base, rep, template)
        val initBytes: ByteArray
        if (initUrl == null) {
            val peek = firstPlanned(manifest, rep)
                ?: throw IOException("This DASH stream has no available segments yet.")
            val raw = http.get(peek.url, segmentHeaders, MAX_SEGMENT_BYTES)?.bytes
                ?: throw IOException("DASH segment could not be downloaded.")
            if (isTransportStream(raw)) {
                val info = TsProgramParser.parse(raw)
                    ?: throw IOException("This DASH MPEG-TS segment has no program map table.")
                if (role == MediaKind.VIDEO && !info.hasVideo) {
                    throw IOException("The DASH video representation carried no video stream.")
                }
                return Track(role, rep, config = null, protection = null, tsInfo = info)
            }
            initBytes = splitInit(raw)
                ?: throw IOException("This DASH representation has no initialization segment.")
        } else {
            initBytes = http.get(initUrl, segmentHeaders, MAX_INIT_BYTES)?.bytes
                ?: throw IOException("DASH initialization segment could not be downloaded.")
        }

        val (config, protection) = decodeInit(initBytes, manifest, role, staticKeys)
        return Track(role, rep, config, protection)
    }

    /** Decrypts (when protected) and parses an fMP4 initialization segment into a track config. */
    private fun decodeInit(
        initBytes: ByteArray,
        manifest: DashManifest,
        role: MediaKind,
        staticKeys: List<ClearKey>,
    ): Pair<Fmp4TrackConfig, CencDecryptor.Protection?> {
        var protection: CencDecryptor.Protection? = null
        var clearInit = initBytes
        if (looksEncrypted(initBytes)) {
            val scheme = CencDecryptor.initScheme(initBytes)
                ?: CencDecryptor.Scheme.from(manifest.drm.mp4Scheme)
            val kid = CencDecryptor.defaultKeyId(initBytes)
            var keys = staticKeys
            val matching = if (kid != null) {
                keys.any { it.kid.contentEquals(kid) }
            } else {
                keys.isNotEmpty()
            }
            if (!matching) {
                fetchClearKeys(kid)?.takeIf { it.isNotEmpty() }?.let { keys = it }
            }
            val resolved = CencDecryptor.protection(initBytes, keys, scheme)
                ?: throw IOException(drmMessage(manifest, kid))
            protection = resolved
            clearInit = CencDecryptor.decryptInit(initBytes) ?: initBytes
        }
        val parsed = Fmp4InitParser.parse(clearInit)
        val config = parsed.firstOrNull { it.kind == role }
            ?: parsed.firstOrNull()
            ?: throw IOException("The DASH initialization segment has no ${role.name.lowercase()} track.")
        return config to protection
    }

    /**
     * Prepares a single-file `<SegmentBase>` representation: reads the initialization bytes and
     * the `sidx` index range, turns every media reference into a byte range, and keeps the index
     * range so a live index can be re-read for new references. Without `indexRange` the whole file
     * is fetched once and recorded as one fragment range (needs a moof-based fragmented MP4).
     */
    private fun prepareSegmentBaseTrack(
        loaded: Loaded,
        rep: DashRepresentation,
        role: MediaKind,
        staticKeys: List<ClearKey>,
    ): Track {
        val manifest = loaded.manifest
        val segmentBase = rep.segmentBase
            ?: throw IOException("This DASH representation has no segment template or segment base.")
        val base = rep.baseUrl.ifBlank { manifest.baseUrl }
        val indexRange = parseByteRange(segmentBase.indexRange)
        val initSource = segmentBase.initializationSourceUrl
            ?.let { DashPlanner.resolveUrl(base, it) }
            ?: base
        var initBytes: ByteArray? = null
        if (segmentBase.initializationRange != null) {
            val range = parseByteRange(segmentBase.initializationRange)
                ?: throw IOException("This DASH SegmentBase has an invalid initialization range.")
            initBytes = fetchRange(initSource, range, MAX_INIT_BYTES)
                ?: throw IOException("The DASH initialization range could not be downloaded.")
        }
        val references = ArrayList<BaseReference>()
        if (indexRange != null) {
            val indexBytes = fetchRange(base, indexRange, MAX_INDEX_BYTES)
                ?: throw IOException("The DASH SegmentBase index could not be downloaded.")
            val sidx = SidxParser.parse(indexBytes)
                ?: throw IOException("The DASH SegmentBase index range has no usable sidx box.")
            sidx.references.forEach { ref ->
                references.add(
                    BaseReference(
                        offset = indexRange.offset + ref.offset,
                        length = ref.length,
                        startTimeMs = ref.startTimeMs,
                        durationMs = ref.durationMs,
                    ),
                )
            }
            if (initBytes == null) {
                if (indexRange.offset > 0L) {
                    initBytes = fetchRange(
                        base,
                        HlsByteRange(length = indexRange.offset, offset = 0L),
                        MAX_INIT_BYTES,
                    ) ?: throw IOException("The DASH initialization bytes could not be downloaded.")
                } else {
                    val prefix = fetchRange(
                        base,
                        HlsByteRange(length = MAX_INIT_PREFIX.toLong(), offset = 0L),
                        MAX_INIT_PREFIX,
                    ) ?: throw IOException("The DASH initialization bytes could not be downloaded.")
                    initBytes = splitInit(prefix)
                }
            }
        } else {
            val whole = http.get(base, segmentHeaders, MAX_SINGLE_FILE_BYTES)?.bytes
                ?: throw IOException(
                    "This DASH SegmentBase file has no index range and could not be downloaded " +
                        "(or is larger than ${MAX_SINGLE_FILE_BYTES / (1024 * 1024)} MB).",
                )
            val top = Fmp4Boxes.topLevel(whole)
            val moov = top.firstOrNull { it.type == "moov" }
                ?: throw IOException("This DASH SegmentBase file has no moov box.")
            val moofs = top.filter { it.type == "moof" }
            if (moofs.isEmpty()) {
                throw IOException("This DASH SegmentBase file is a plain MP4 without fragments and can't be recorded.")
            }
            if (initBytes == null) initBytes = whole.copyOfRange(0, moov.end)
            val mediaEnd = top.filter { it.type == "mdat" }.maxOfOrNull { it.end } ?: whole.size
            val mediaStart = moofs.first().start
            references.add(
                BaseReference(
                    offset = mediaStart.toLong(),
                    length = (mediaEnd - mediaStart).toLong(),
                    startTimeMs = 0L,
                    durationMs = 0L,
                ),
            )
        }
        val init = initBytes
            ?: throw IOException("This DASH SegmentBase representation has no initialization data.")
        val (config, protection) = decodeInit(init, manifest, role, staticKeys)
        val ranges = HashMap<String, HlsByteRange>()
        references.forEach { ref ->
            ranges[baseKey(base, ref)] = HlsByteRange(length = ref.length, offset = ref.offset)
        }
        return Track(
            role = role,
            representation = rep,
            config = config,
            protection = protection,
            baseUrl = base,
            baseIndexRange = indexRange,
            baseRanges = ranges,
            baseReferences = references,
            baseSeenOffsets = references.mapTo(HashSet()) { it.offset },
        )
    }

    private fun openWriter(setup: Setup) {
        mode = setup.mode
        val out = openOutput("ts")
        output = out
        when (setup.mode) {
            Mode.FMP4 -> {
                val video = setup.tracks.firstOrNull { it.role == MediaKind.VIDEO }
                val audio = setup.tracks.firstOrNull { it.role == MediaKind.AUDIO }
                val muxer = Fmp4TsRemuxer(
                    output = out,
                    video = video?.config,
                    audio = audio?.config,
                    startOffsetUs = initialBytes,
                )
                remuxer = muxer
                muxer.start()
            }
            Mode.TS_RAW -> Unit
            Mode.TS_COMBINED -> {
                val video = setup.tracks.firstOrNull { it.role == MediaKind.VIDEO }
                val audio = setup.tracks.firstOrNull { it.role == MediaKind.AUDIO }
                val videoInfo = video?.tsInfo
                val audioInfo = audio?.tsInfo
                if (videoInfo == null || audioInfo == null || audioInfo.audioStreams.isEmpty()) {
                    throw IOException("The DASH MPEG-TS audio representation carried no audio stream.")
                }
                val combined = CombinedTsWriter(out, videoInfo, audioInfo, adtsAudio = false)
                combinedTs = combined
                combined.start()
            }
        }
    }

    // ------------------------------------------------------------------ VOD / live loops

    private fun recordVod(setup: Setup, shouldStop: () -> Boolean, onProgress: (Long) -> Unit) {
        val manifest = setup.manifest
        val edge = manifest.periodDurationMs ?: Long.MAX_VALUE / 4
        val pending = ArrayList<Pair<Track, PlannedSegment>>()
        setup.tracks.forEach { track ->
            val segments = if (track.baseUrl != null) {
                basePlannedSegments(track)
            } else {
                DashPlanner.allSegments(manifest, track.representation, edge)
            }
            segments.forEach { segment ->
                pending.add(track to segment)
            }
        }
        if (pending.isEmpty()) {
            throw IOException("This DASH VOD manifest has no recordable segments.")
        }
        pending.sortBy { it.second.startTimeMs }
        var failures = 0
        for ((track, segment) in pending) {
            if (shouldStop()) break
            try {
                writeSegment(track, segment)
                failures = 0
                onProgress(progress())
            } catch (failure: IOException) {
                failures++
                if (failures >= MAX_CONSECUTIVE_FAILURES) throw failure
            }
        }
    }

    private suspend fun recordLive(setup: Setup, shouldStop: () -> Boolean, onProgress: (Long) -> Unit) {
        val sourceUrl = setup.manifest.location ?: setup.manifest.sourceUrl
        var current = Loaded(sourceUrl, setup.manifest)
        // Insertion order (video before audio) keeps tie-breaking deterministic for equal start times.
        val queues = LinkedHashMap<Track, ArrayDeque<PlannedSegment>>()
        val seen = HashMap<Track, MutableSet<String>>()
        val lastStartMs = HashMap<Track, Long>()

        val initialWindows = setup.tracks.associateWith { planLiveWindow(current.manifest, it, initial = true) }
        val videoTrack = setup.tracks.firstOrNull { it.role == MediaKind.VIDEO }
        val audioTrack = setup.tracks.firstOrNull { it.role == MediaKind.AUDIO }
        val videoWin = videoTrack?.let { initialWindows[it].orEmpty() }.orEmpty()
        val audioWin = audioTrack?.let { initialWindows[it].orEmpty() }.orEmpty()
        val alignedAnchorMs = if (videoWin.isNotEmpty() && audioWin.isNotEmpty()) {
            val vLast = videoWin.last().startTimeMs
            val aLast = audioWin.last().startTimeMs
            if (abs(vLast - aLast) <= 15_000L) {
                if (aLast < vLast - 500L) {
                    (videoWin.lastOrNull { it.startTimeMs <= aLast } ?: videoWin.last()).startTimeMs
                } else {
                    vLast
                }
            } else {
                null
            }
        } else {
            null
        }

        setup.tracks.forEach { track ->
            val window = initialWindows[track].orEmpty()
            if (window.isEmpty()) return@forEach
            val chosen = if (alignedAnchorMs != null) {
                window.filter { it.startTimeMs >= alignedAnchorMs }.ifEmpty { window.takeLast(1) }
            } else {
                window.takeLast(1)
            }
            val cutoff = chosen.last().startTimeMs
            val seenSet = seen.getOrPut(track) { HashSet() }
            window.forEach { segment ->
                if (segment.startTimeMs <= cutoff) seenSet.add(segmentKey(segment))
            }
            lastStartMs[track] = cutoff
            val queue = queues.getOrPut(track) { ArrayDeque() }
            chosen.forEach { segment ->
                queue.addLast(segment)
            }
        }

        var segmentFailures = 0
        var refreshFailures = 0
        while (!shouldStop()) {
            while (!shouldStop()) {
                val next = nextPending(queues) ?: break
                try {
                    writeSegment(next.first, next.second)
                    segmentFailures = 0
                    onProgress(progress())
                } catch (failure: IOException) {
                    segmentFailures++
                    if (segmentFailures >= MAX_CONSECUTIVE_FAILURES) throw failure
                }
            }
            if (shouldStop()) break
            delay(setup.pollDelayMs)
            if (shouldStop()) break
            val refreshed = try {
                val target = current.manifest.location ?: current.finalUrl
                loadManifest(target).also { refreshFailures = 0 }
            } catch (failure: IOException) {
                refreshFailures++
                if (refreshFailures >= MAX_REFRESH_FAILURES) {
                    throw IOException("DASH manifest could not be refreshed for recording.", failure)
                }
                continue
            }
            current = refreshed
            setup.tracks.forEach { track ->
                if (track.baseUrl != null) {
                    refreshBaseTrack(track)
                } else {
                    matchRepresentation(current.manifest, track)?.let { track.representation = it }
                }
                val prevMax = lastStartMs[track]
                planLiveWindow(current.manifest, track, initial = false).forEach { segment ->
                    if (prevMax != null && segment.durationMs > 0L && segment.startTimeMs <= prevMax) {
                        return@forEach
                    }
                    val key = segmentKey(segment)
                    if (seen.getOrPut(track) { HashSet() }.add(key)) {
                        queues.getOrPut(track) { ArrayDeque() }.addLast(segment)
                        lastStartMs[track] = maxOf(lastStartMs[track] ?: Long.MIN_VALUE, segment.startTimeMs)
                    }
                }
            }
        }
    }

    private fun planLiveWindow(
        manifest: DashManifest,
        track: Track,
        initial: Boolean,
    ): List<PlannedSegment> {
        if (track.baseUrl != null) {
            if (initial) return basePlannedSegments(track)
            val fresh = ArrayList<PlannedSegment>()
            while (track.baseNew.isNotEmpty()) fresh.add(track.baseNew.removeFirst())
            return fresh
        }
        val edge = DashPlanner.liveEdgeMs(manifest, System.currentTimeMillis())
        val recent = DashPlanner.recentSegments(
            manifest = manifest,
            representation = track.representation,
            windowEndMs = edge,
            count = 12,
        )
        val complete = recent.filter { it.startTimeMs + it.durationMs <= edge }
        return complete.ifEmpty { recent.filter { it.startTimeMs < edge }.takeLast(1) }
    }

    private fun matchRepresentation(manifest: DashManifest, track: Track): DashRepresentation? {
        val previous = track.representation
        val byId = manifest.representations.firstOrNull {
            it.contentType == previous.contentType &&
                previous.id.isNotBlank() && it.id == previous.id
        }
        if (byId != null) return byId
        val byBandwidth = manifest.representations.firstOrNull {
            it.contentType == previous.contentType && it.bandwidth == previous.bandwidth &&
                it.template?.media == previous.template?.media
        }
        if (byBandwidth != null) return byBandwidth
        return if (track.role == MediaKind.VIDEO) DashPlanner.selectVideo(manifest) else DashPlanner.selectAudio(manifest)
    }

    private fun nextPending(
        queues: LinkedHashMap<Track, ArrayDeque<PlannedSegment>>,
    ): Pair<Track, PlannedSegment>? {
        var bestTrack: Track? = null
        var bestStart = Long.MAX_VALUE
        queues.forEach { (track, queue) ->
            val head = queue.firstOrNull() ?: return@forEach
            if (bestTrack == null || head.startTimeMs < bestStart) {
                bestTrack = track
                bestStart = head.startTimeMs
            }
        }
        val chosen = bestTrack ?: return null
        val segment = queues[chosen]?.removeFirstOrNull() ?: return null
        if (queues[chosen]?.isEmpty() == true) queues.remove(chosen)
        return chosen to segment
    }

    private fun segmentKey(segment: PlannedSegment): String =
        segment.url.ifBlank { "${segment.sequence}|${segment.startTimeMs}" }

    private fun basePlannedSegments(track: Track): List<PlannedSegment> {
        val base = track.baseUrl ?: return emptyList()
        return track.baseReferences.map { ref ->
            PlannedSegment(
                url = baseKey(base, ref),
                durationMs = ref.durationMs,
                startTimeMs = ref.startTimeMs,
                sequence = ref.offset,
            )
        }
    }

    private fun baseKey(base: String, ref: BaseReference): String =
        "$base#range=${ref.offset}-${ref.offset + ref.length - 1}"

    /** Re-reads a live SegmentBase index and queues references whose byte offsets are new. */
    private fun refreshBaseTrack(track: Track) {
        val base = track.baseUrl ?: return
        val indexRange = track.baseIndexRange ?: return
        val indexBytes = fetchRange(base, indexRange, MAX_INDEX_BYTES) ?: return
        val sidx = SidxParser.parse(indexBytes) ?: return
        sidx.references.forEach { ref ->
            val absoluteOffset = indexRange.offset + ref.offset
            if (!track.baseSeenOffsets.add(absoluteOffset)) return@forEach
            val reference = BaseReference(
                offset = absoluteOffset,
                length = ref.length,
                startTimeMs = ref.startTimeMs,
                durationMs = ref.durationMs,
            )
            track.baseReferences.add(reference)
            track.baseRanges[baseKey(base, reference)] = HlsByteRange(
                length = reference.length,
                offset = reference.offset,
            )
            track.baseNew.addLast(
                PlannedSegment(
                    url = baseKey(base, reference),
                    durationMs = reference.durationMs,
                    startTimeMs = reference.startTimeMs,
                    sequence = reference.offset,
                ),
            )
        }
    }

    private fun writeSegment(track: Track, segment: PlannedSegment) {
        val range = track.baseRanges[segment.url]
        val baseUrl = track.baseUrl
        val bytes = if (range != null && baseUrl != null) {
            fetchRange(baseUrl, range, MAX_SEGMENT_BYTES)
        } else {
            fetchSegment(segment.url)
        } ?: throw IOException("DASH segment could not be downloaded.")
        when (mode) {
            Mode.FMP4 -> {
                val config = track.config
                    ?: throw IOException("DASH track has no codec configuration.")
                val decrypted = if (track.protection != null) {
                    CencDecryptor.decryptSegment(bytes, track.protection)
                        ?: throw IOException("DASH segment could not be decrypted.")
                } else {
                    bytes
                }
                val parsed = Fmp4FragmentParser.parse(decrypted, config)
                val fragments = parsed.filter {
                    it.trackId == 0 || config.trackId == 0 || it.trackId == config.trackId
                }.ifEmpty { parsed }
                if (fragments.isEmpty()) {
                    throw IOException("DASH segment carried no media fragments.")
                }
                val timescale = config.timescale.coerceAtLeast(1L)
                val fallbackBase = segment.startTimeMs * timescale / 1000L
                fragments.forEach { fragment ->
                    remuxer?.writeFragment(
                        segment = decrypted,
                        fragment = fragment,
                        config = config,
                        fallbackBaseUnits = fallbackBase,
                        ignoreTfdt = false,
                    )
                }
            }
            Mode.TS_RAW -> {
                output?.write(bytes)
                output?.flush()
            }
            Mode.TS_COMBINED -> {
                if (track.role == MediaKind.VIDEO) {
                    combinedTs?.writeVideo(bytes)
                } else {
                    combinedTs?.writeAudioTs(bytes)
                }
            }
        }
    }

    private fun fetchSegment(url: String): ByteArray? {
        repeat(2) { attempt ->
            http.get(url, segmentHeaders, MAX_SEGMENT_BYTES)?.let { return it.bytes }
            if (attempt == 0) runCatching { Thread.sleep(250L) }
        }
        return null
    }

    private fun fetchRange(url: String, range: HlsByteRange, maxBytes: Int): ByteArray? {
        repeat(2) { attempt ->
            http.get(url, segmentHeaders, maxBytes, range)?.let { return it.bytes }
            if (attempt == 0) runCatching { Thread.sleep(250L) }
        }
        return null
    }

    private fun parseByteRange(spec: String?): HlsByteRange? {
        val raw = spec?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split('-', limit = 2)
        if (parts.size != 2) return null
        val start = parts[0].trim().toLongOrNull() ?: return null
        val end = parts[1].trim().toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        return HlsByteRange(length = end - start + 1L, offset = start)
    }

    private fun firstPlanned(manifest: DashManifest, rep: DashRepresentation): PlannedSegment? {
        return if (manifest.dynamic) {
            val edge = DashPlanner.liveEdgeMs(manifest, System.currentTimeMillis())
            val recent = DashPlanner.recentSegments(manifest, rep, edge, 2)
            recent.filter { it.startTimeMs + it.durationMs <= edge }.lastOrNull() ?: recent.lastOrNull()
        } else {
            val edge = manifest.periodDurationMs ?: Long.MAX_VALUE / 4
            DashPlanner.allSegments(manifest, rep, edge).firstOrNull()
        }
    }

    // ------------------------------------------------------------------ DRM helpers

    private fun fetchClearKeys(kid: ByteArray?): List<ClearKey>? = ClearKeyLicenseClient.fetch(
        http = http,
        licenseUrl = channel.licenseUrl,
        licenseKey = channel.licenseKey,
        segmentHeaders = segmentHeaders,
        licenseHeaders = channel.licenseHeaders,
        kid = kid,
    )

    private fun drmMessage(manifest: DashManifest, kid: ByteArray?): String {
        val schemes = manifest.drm.schemes.joinToString(" ").lowercase()
        val widevine = schemes.contains("edef8ba9")
        val playready = schemes.contains("9a04f079")
        return when {
            widevine || playready -> buildString {
                append("This DASH stream uses ")
                append(if (widevine) "Widevine" else "PlayReady")
                append(" DRM, whose keys stay inside the device DRM module and can't be used to record. ")
                append("Supply ClearKey keys (kid:key) in license_key or a ClearKey licence server.")
            }
            kid != null -> "No ClearKey key matches this DASH stream's key id " +
                "(${kid.joinToString("") { "%02x".format(it) }}). Add the matching kid:key to license_key."
            else -> "This DASH stream is encrypted and no ClearKey key was found in license_key."
        }
    }

    private fun looksEncrypted(init: ByteArray): Boolean {
        val text = String(init, Charsets.ISO_8859_1)
        return text.contains("tenc") || text.contains("encv") || text.contains("enca")
    }

    private fun isTransportStream(bytes: ByteArray): Boolean {
        if (bytes.size < 188) return false
        if ((bytes[0].toInt() and 0xFF) != 0x47) return false
        return bytes.size == 188 || (bytes.size >= 376 && (bytes[188].toInt() and 0xFF) == 0x47)
    }

    private fun splitInit(bytes: ByteArray): ByteArray? {
        val moov = Fmp4Boxes.topLevel(bytes).firstOrNull { it.type == "moov" } ?: return null
        return bytes.copyOfRange(0, moov.end)
    }

    private companion object {
        const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        const val MAX_INIT_BYTES = 16 * 1024 * 1024
        const val MAX_INIT_PREFIX = 4 * 1024 * 1024
        const val MAX_INDEX_BYTES = 4 * 1024 * 1024
        const val MAX_SINGLE_FILE_BYTES = 256 * 1024 * 1024
        const val MAX_SEGMENT_BYTES = 64 * 1024 * 1024
        const val MAX_CONSECUTIVE_FAILURES = 5
        const val MAX_REFRESH_FAILURES = 8
    }
}
