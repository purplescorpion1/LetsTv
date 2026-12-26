package com.letstv.app.data.recording

import com.letstv.app.data.cast.DashPlanner
import java.io.IOException
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

/**
 * Records a SmoothStreaming (MS-SSTR) channel without a player.
 *
 * SmoothStreaming fragments are fragmented-MP4 `moof`+`mdat` chunks without an init segment; the
 * codec configuration lives in each QualityLevel's `CodecPrivateData`. [SmoothCodecs] turns that
 * into the same [Fmp4TrackConfig] the DASH path uses, and the fragments are remuxed into one
 * MPEG-TS file by [Fmp4TsRemuxer]. Chunk times come from the StreamIndex timeline (not `tfdt`,
 * which SmoothStreaming fragments usually omit).
 *
 * VOD manifests record every chunk and finish early; live manifests start on the newest listed
 * chunk, poll the manifest, and record every chunk that appears afterwards. PlayReady-protected
 * manifests are rejected with a clear message because their keys can't leave the DRM module.
 */
internal class SmoothStreamingRecorder(
    client: OkHttpClient,
    private val rootUrl: String,
    private val manifestHeaders: Map<String, String>,
    private val segmentHeaders: Map<String, String>,
    private val openOutput: (extension: String) -> RecordingOutput,
    private val initialBytes: Long = 0L,
) {

    private val http = RecordingHttp(client)
    private var output: RecordingOutput? = null
    private var remuxer: Fmp4TsRemuxer? = null

    private class Track(
        val kind: MediaKind,
        var stream: SmoothStream,
        val quality: SmoothQuality,
        val config: Fmp4TrackConfig,
    ) {
        val pending = ArrayDeque<SmoothChunk>()
        val seen = HashSet<Long>()
        var nextIndex: Long = 0L
        var discoveredUntil: Long? = null
    }

    private class Loaded(val finalUrl: String, val manifest: SmoothManifest)

    suspend fun record(shouldStop: () -> Boolean, onProgress: (Long) -> Unit): Long {
        val loaded = loadManifest(rootUrl)
        if (loaded.manifest.isProtected) {
            throw IOException(
                "This SmoothStreaming channel is DRM protected (PlayReady); its keys stay in the " +
                    "device DRM module and can't be used to record.",
            )
        }
        val video = pickVideo(loaded.manifest)
        val audio = pickAudio(loaded.manifest)
        if (video == null && audio == null) {
            throw IOException("This SmoothStreaming manifest has no recordable video or audio stream.")
        }
        val tracks = listOfNotNull(video, audio)
        try {
            val out = openOutput("ts")
            output = out
            val muxer = Fmp4TsRemuxer(
                output = out,
                video = video?.config,
                audio = audio?.config,
                startOffsetUs = initialBytes,
            )
            remuxer = muxer
            muxer.start()
            if (loaded.manifest.isLive) {
                recordLive(loaded, tracks, shouldStop, onProgress)
            } else {
                recordVod(loaded, tracks, shouldStop, onProgress)
            }
            onProgress(progress())
        } finally {
            remuxer?.flush()
            output?.flush()
            output?.close()
        }
        return progress()
    }

    private fun progress(): Long = initialBytes + (output?.bytesWritten ?: 0L)

    private fun loadManifest(url: String): Loaded {
        val fetched = http.get(url, manifestHeaders, MAX_MANIFEST_BYTES)
            ?: throw IOException("SmoothStreaming manifest could not be downloaded.")
        val text = String(fetched.bytes, Charsets.UTF_8)
        val manifest = SmoothManifestParser.parse(text, fetched.finalUrl)
            ?: throw IOException("SmoothStreaming manifest could not be parsed.")
        return Loaded(fetched.finalUrl, manifest)
    }

    private fun pickVideo(manifest: SmoothManifest): Track? {
        val stream = manifest.streams.firstOrNull { it.type == "video" } ?: return null
        val sorted = stream.qualities.sortedByDescending { it.bitrate }
        val capped = sorted.filter { it.maxHeight in 1..1080 }.ifEmpty { sorted }
        capped.forEach { quality ->
            val config = SmoothCodecs.videoConfig(quality, stream.timeScale) ?: return@forEach
            return Track(MediaKind.VIDEO, stream, quality, config)
        }
        return null
    }

    private fun pickAudio(manifest: SmoothManifest): Track? {
        val stream = manifest.streams.firstOrNull { it.type == "audio" } ?: return null
        val aac = stream.qualities.filter { SmoothCodecs.isAac(it.fourCC) }.sortedByDescending { it.bitrate }
        val other = stream.qualities.filterNot { SmoothCodecs.isAac(it.fourCC) }.sortedByDescending { it.bitrate }
        (aac + other).forEach { quality ->
            val config = SmoothCodecs.audioConfig(quality, stream.timeScale) ?: return@forEach
            return Track(MediaKind.AUDIO, stream, quality, config)
        }
        return null
    }

    // ------------------------------------------------------------------ loops

    private fun recordVod(
        loaded: Loaded,
        tracks: List<Track>,
        shouldStop: () -> Boolean,
        onProgress: (Long) -> Unit,
    ) {
        tracks.forEach { track ->
            track.nextIndex = 0L
            discoverVod(track, 32)
        }
        var failures = 0
        while (!shouldStop()) {
            val next = nextPending(tracks)
            if (next == null) {
                var added = 0
                tracks.forEach { track -> added += discoverVod(track, 32) }
                if (added == 0) break
                continue
            }
            if (processChunk(loaded, next.first, next.second)) {
                failures = 0
                onProgress(progress())
            } else {
                failures++
                if (failures >= MAX_CONSECUTIVE_FAILURES) {
                    throw IOException("SmoothStreaming chunks could not be downloaded for recording.")
                }
            }
        }
    }

    private suspend fun recordLive(
        loaded: Loaded,
        tracks: List<Track>,
        shouldStop: () -> Boolean,
        onProgress: (Long) -> Unit,
    ) {
        var current = loaded
        tracks.forEach { track ->
            val stream = track.stream
            if (stream.totalChunks > 0L) {
                stream.chunkAt(stream.totalChunks - 1)?.let { last ->
                    track.seen.add(last.startTime)
                    track.pending.addLast(last)
                    track.discoveredUntil = last.startTime
                }
            }
        }
        val pollMs = tracks.mapNotNull { track ->
            val repeat = track.stream.repeats.lastOrNull() ?: return@mapNotNull null
            (repeat.duration * 1000L / track.stream.timeScale) / 2L
        }.firstOrNull()?.coerceIn(1_000L, 4_000L) ?: 2_000L

        var failures = 0
        var refreshFailures = 0
        while (!shouldStop()) {
            while (!shouldStop()) {
                val next = nextPending(tracks) ?: break
                if (processChunk(current, next.first, next.second)) {
                    failures = 0
                    onProgress(progress())
                } else {
                    failures++
                    if (failures >= MAX_CONSECUTIVE_FAILURES) {
                        throw IOException("SmoothStreaming chunks could not be downloaded for recording.")
                    }
                }
            }
            if (shouldStop()) break
            delay(pollMs)
            if (shouldStop()) break
            val refreshed = try {
                loadManifest(current.finalUrl).also { refreshFailures = 0 }
            } catch (failure: IOException) {
                refreshFailures++
                if (refreshFailures >= MAX_REFRESH_FAILURES) {
                    throw IOException("SmoothStreaming manifest could not be refreshed for recording.", failure)
                }
                continue
            }
            current = refreshed
            tracks.forEach { track ->
                val fresh = current.manifest.streams.firstOrNull { it.type == track.stream.type }
                if (fresh != null) track.stream = fresh
                val after = track.discoveredUntil ?: Long.MIN_VALUE / 4
                track.stream.chunksAfter(after, 32).forEach { chunk ->
                    if (track.seen.add(chunk.startTime)) {
                        track.pending.addLast(chunk)
                        track.discoveredUntil = chunk.startTime
                    }
                }
            }
        }
    }

    private fun discoverVod(track: Track, limit: Int): Int {
        var added = 0
        while (added < limit && track.nextIndex < track.stream.totalChunks) {
            val chunk = track.stream.chunkAt(track.nextIndex) ?: break
            track.nextIndex++
            if (track.seen.add(chunk.startTime)) {
                track.pending.addLast(chunk)
                added++
            }
        }
        return added
    }

    private fun nextPending(tracks: List<Track>): Pair<Track, SmoothChunk>? {
        var best: Track? = null
        var bestSeconds = Double.MAX_VALUE
        tracks.forEach { track ->
            val head = track.pending.firstOrNull() ?: return@forEach
            val seconds = head.startTime.toDouble() / track.stream.timeScale.coerceAtLeast(1L)
            if (best == null || seconds < bestSeconds) {
                best = track
                bestSeconds = seconds
            }
        }
        val chosen = best ?: return null
        val chunk = chosen.pending.removeFirstOrNull() ?: return null
        return chosen to chunk
    }

    private fun processChunk(loaded: Loaded, track: Track, chunk: SmoothChunk): Boolean {
        val url = chunkUrl(loaded, track, chunk)
        val bytes = fetchSegment(url) ?: return false
        val fragments = Fmp4FragmentParser.parse(bytes)
        if (fragments.isEmpty()) return false
        fragments.forEach { fragment ->
            remuxer?.writeFragment(
                segment = bytes,
                fragment = fragment,
                config = track.config,
                fallbackBaseUnits = chunk.startTime,
                ignoreTfdt = true,
            )
        }
        return true
    }

    private fun chunkUrl(loaded: Loaded, track: Track, chunk: SmoothChunk): String {
        val template = track.stream.urlTemplate
            ?: "QualityLevels({bitrate})/Fragments(${if (track.kind == MediaKind.VIDEO) "video" else "audio"}={start time})"
        val bitrate = track.quality.bitrate.toString()
        val start = chunk.startTime.toString()
        val replaced = template
            .replace("{bitrate}", bitrate)
            .replace("{Bitrate}", bitrate)
            .replace("{start time}", start)
            .replace("{start_time}", start)
        return DashPlanner.resolveUrl(loaded.finalUrl, replaced) ?: replaced
    }

    private fun fetchSegment(url: String): ByteArray? {
        repeat(2) { attempt ->
            http.get(url, segmentHeaders, MAX_SEGMENT_BYTES)?.let { return it.bytes }
            if (attempt == 0) runCatching { Thread.sleep(250L) }
        }
        return null
    }

    private companion object {
        const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        const val MAX_SEGMENT_BYTES = 64 * 1024 * 1024
        const val MAX_CONSECUTIVE_FAILURES = 5
        const val MAX_REFRESH_FAILURES = 8
    }
}
