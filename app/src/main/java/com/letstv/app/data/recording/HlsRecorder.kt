package com.letstv.app.data.recording

import com.letstv.app.data.player.SampleAesAdtsDecryptor
import com.letstv.app.data.player.SampleAesKeyMaterial
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * Records an HLS stream to a single playable file without a player:
 *
 *  - master playlists resolve to the highest-bandwidth variant, plus its audio rendition when the
 *    audio is delivered separately;
 *  - live media playlists are polled and every new segment (by media sequence) is fetched, decrypted
 *    by [HlsSegmentDecoder] and appended — the newest segment at start time is the first one kept;
 *  - MPEG-TS streams are concatenated as `.ts`; when video and audio arrive as separate TS
 *    playlists `CombinedTsWriter` republishes them as one transport stream with a combined
 *    PAT/PMT; packed ADTS audio is wrapped into TS PES packets using the ID3 timestamp for sync;
 *  - fMP4 streams write their init once and append decrypted `moof`/`mdat` segments (`.mp4`);
 *    packed ADTS-only streams write `.aac` with per-segment ID3 tags stripped;
 *  - VOD playlists (`EXT-X-ENDLIST`) record all listed segments and finish before the stop time.
 */
internal class HlsRecorder(
    client: OkHttpClient,
    private val rootUrl: String,
    private val manifestHeaders: Map<String, String>,
    private val segmentHeaders: Map<String, String>,
    material: SampleAesKeyMaterial?,
    private val openOutput: (extension: String) -> RecordingOutput,
    private val initialBytes: Long = 0L,
    licenseUrl: String? = null,
    licenseKey: String? = null,
    licenseHeaders: Map<String, String> = emptyMap(),
    private val initialLiveSegments: Int = 1,
) {
    private val http = RecordingHttp(client)
    private val decoder = HlsSegmentDecoder(
        http = http,
        material = material,
        segmentHeaders = segmentHeaders,
        licenseUrl = licenseUrl,
        licenseKey = licenseKey,
        licenseHeaders = licenseHeaders,
    )
    private var output: RecordingOutput? = null
    private var writer: CombinedTsWriter? = null
    private var remuxer: Fmp4TsRemuxer? = null
    private var videoFmp4Config: Fmp4TrackConfig? = null
    private var inlineAudioFmp4Config: Fmp4TrackConfig? = null
    private var videoFallbackMs: Long = 0L
    private var container: Container? = null
    private var lastMapUrl: String? = null
    private var audioPlan: AudioPlan? = null

    @Volatile
    private var outputFailed = false

    private enum class Container { TS, TS_MUXED, FMP4, FMP4_MUXED, ADTS }
    private enum class Sniffed { TS, ADTS, UNKNOWN }
    private enum class AudioMode { TS, ADTS, FMP4 }

    private class LoadedText(val finalUrl: String, val body: String)

    private class MediaSource(val playlistUrl: String, val playlist: HlsMediaPlaylist)

    private class AudioPlan(
        val playlistUrl: String,
        val mode: AudioMode,
        val adts: Boolean,
        val programInfo: TsProgramInfo?,
        val firstBytes: ByteArray,
        val queued: List<HlsSegment>,
        var lastSequence: Long,
        var targetDurationSeconds: Double,
        var endList: Boolean,
        val fmp4Config: Fmp4TrackConfig? = null,
        val firstDurationSeconds: Double = 0.0,
        var fallbackMs: Long = 0L,
        val emitFirst: Boolean = true,
    )

    private fun progress(): Long = initialBytes + (output?.bytesWritten ?: 0L)

    suspend fun record(shouldStop: () -> Boolean, onProgress: (Long) -> Unit): Long {
        outputFailed = false
        val effectiveStop: () -> Boolean = { outputFailed || shouldStop() }
        val root = fetchTextWithRetry(rootUrl, manifestHeaders)
        val videoPlaylistUrl: String
        var audioRendition: HlsAudioRendition? = null
        val initialMedia: HlsMediaPlaylist
        if (HlsPlaylistParser.isMaster(root.body)) {
            val master = HlsPlaylistParser.parseMaster(root.body, root.finalUrl)
            val variant = master.bestVariant() ?: throw IOException("HLS master playlist has no playable variant.")
            videoPlaylistUrl = variant.url
            audioRendition = master.audioFor(variant)
            initialMedia = fetchMediaPlaylistWithRetry(videoPlaylistUrl)
        } else {
            videoPlaylistUrl = root.finalUrl
            initialMedia = HlsPlaylistParser.parseMedia(root.body, root.finalUrl)
        }

        var lastSequence = -1L
        var firstPoll = true
        var failures = 0
        var skipped = 0
        var videoEndedNaturally = false

        try {
            coroutineScope {
                var audioJob: Job? = null
                try {
                    while (!effectiveStop()) {
                        val media: HlsMediaPlaylist
                        if (firstPoll) {
                            media = initialMedia
                        } else {
                            try {
                                media = fetchMediaPlaylist(videoPlaylistUrl)
                                failures = 0
                            } catch (failure: IOException) {
                                failures++
                                if (failures >= MAX_PLAYLIST_FAILURES) {
                                    throw IOException("HLS playlist could not be refreshed for recording.", failure)
                                }
                                delay(retryDelay(failures))
                                continue
                            }
                        }
                        val segments = if (firstPoll) {
                            if (media.endList) media.segments else media.segments.takeLast(initialLiveSegments.coerceAtLeast(1))
                        } else {
                            media.segments.filter { it.sequence > lastSequence }
                        }
                        if (segments.isEmpty() && media.endList) {
                            if (firstPoll) throw IOException("HLS playlist contains no segments.")
                            break
                        }
                        for (seg in segments) {
                            if (effectiveStop()) break
                            val decoded = decoder.decode(seg)
                            if (decoded == null) {
                                skipped++
                                if (skipped >= MAX_SKIPPED_SEGMENTS) {
                                    throw IOException("Too many HLS segments failed to download.")
                                }
                                continue
                            }
                            skipped = 0
                            val audio = audioRendition
                            val startAudio = try {
                                handleSegment(seg, decoded, audio)
                            } catch (io: IOException) {
                                outputFailed = true
                                throw io
                            }
                            if (startAudio && audio != null) {
                                audioJob = launch { runAudioRendition(effectiveStop) }
                            }
                            lastSequence = maxOf(lastSequence, seg.sequence)
                            output?.flush()
                            onProgress(progress())
                        }
                        if (firstPoll) firstPoll = false
                        if (media.endList) {
                            videoEndedNaturally = true
                            break
                        }
                        if (effectiveStop()) break
                        delay(pollDelay(media.targetDurationSeconds))
                    }
                } finally {
                    audioJob?.let { job ->
                        if (videoEndedNaturally && !outputFailed) {
                            val finished = withTimeoutOrNull(15_000L) { job.join() }
                            if (finished == null) runCatching { job.cancelAndJoin() }
                        } else {
                            runCatching { job.cancelAndJoin() }
                        }
                    }
                }
            }
        } finally {
            writer?.flush()
            remuxer?.flush()
            output?.flush()
            output?.close()
        }
        return progress()
    }

    // ------------------------------------------------------------------ segment handling

    private fun handleSegment(
        seg: HlsSegment,
        decoded: HlsSegmentDecoder.Decoded,
        audioRendition: HlsAudioRendition?,
    ): Boolean {
        val out = output
        if (out == null) return openFirst(seg, decoded, audioRendition)
        return when (container) {
            Container.FMP4 -> {
                val init = decoded.init
                if (init != null && seg.mapUrl != lastMapUrl) {
                    lastMapUrl = seg.mapUrl
                    out.write(init.clearInit)
                }
                out.write(decoded.bytes)
                false
            }
            Container.ADTS -> {
                out.write(stripId3Tags(decoded.bytes))
                false
            }
            Container.TS -> {
                out.write(decoded.bytes)
                false
            }
            Container.TS_MUXED -> {
                writer?.writeVideo(decoded.bytes)
                false
            }
            Container.FMP4_MUXED -> {
                writeMuxedFmp4Segment(
                    bytes = decoded.bytes,
                    videoConfig = videoFmp4Config,
                    inlineAudioConfig = inlineAudioFmp4Config,
                    fallbackMs = videoFallbackMs,
                )
                videoFallbackMs += (seg.durationSeconds * 1000.0).toLong()
                false
            }
            null -> false
        }
    }

    private fun openFirst(
        seg: HlsSegment,
        decoded: HlsSegmentDecoder.Decoded,
        audioRendition: HlsAudioRendition?,
    ): Boolean {
        val init = decoded.init
        if (init != null) {
            val parsed = Fmp4InitParser.parse(init.clearInit)
            val videoConfig = parsed.firstOrNull { it.kind == MediaKind.VIDEO }
            val inlineAudioConfig = parsed.firstOrNull { it.kind == MediaKind.AUDIO }
            val plan = if (videoConfig != null && audioRendition != null) {
                prepareAudioPlan(audioRendition, seg)
            } else {
                null
            }
            val separateFmp4Audio = plan?.takeIf { it.mode == AudioMode.FMP4 }?.fmp4Config
            val remuxVideo = videoConfig ?: if (inlineAudioConfig == null) parsed.firstOrNull() else null
            val remuxAudio = separateFmp4Audio ?: inlineAudioConfig
            if (remuxVideo != null || remuxAudio != null) {
                val out = openOutput("ts")
                output = out
                val inlineAudio = if (separateFmp4Audio == null) inlineAudioConfig else null
                val muxer = Fmp4TsRemuxer(
                    output = out,
                    video = remuxVideo,
                    audio = remuxAudio,
                    startOffsetUs = initialBytes,
                )
                remuxer = muxer
                videoFmp4Config = remuxVideo
                inlineAudioFmp4Config = inlineAudio
                videoFallbackMs = 0L
                container = Container.FMP4_MUXED
                muxer.start()
                writeMuxedFmp4Segment(decoded.bytes, remuxVideo, inlineAudio, 0L)
                videoFallbackMs = (seg.durationSeconds * 1000.0).toLong()
                if (separateFmp4Audio != null && plan != null) {
                    if (plan.emitFirst) {
                        writeFmp4Fragments(plan.firstBytes, separateFmp4Audio, 0L)
                        plan.fallbackMs = (plan.firstDurationSeconds * 1000.0).toLong()
                    }
                    audioPlan = plan
                    return true
                }
                return false
            }
            val out = openOutput("mp4")
            output = out
            container = Container.FMP4
            if (!out.isAppend) out.write(init.clearInit)
            out.write(decoded.bytes)
            lastMapUrl = seg.mapUrl
            return false
        }
        return when (sniff(decoded.bytes)) {
            Sniffed.TS -> openTs(seg, decoded.bytes, audioRendition)
            Sniffed.ADTS -> {
                val out = openOutput("aac")
                output = out
                container = Container.ADTS
                out.write(stripId3Tags(decoded.bytes))
                false
            }
            Sniffed.UNKNOWN -> throw IOException(
                "HLS segment is neither MPEG-TS nor ADTS after decryption; check the stream's key/IV.",
            )
        }
    }

    private fun openTs(
        videoSeg: HlsSegment,
        firstBytes: ByteArray,
        audioRendition: HlsAudioRendition?,
    ): Boolean {
        val info = TsProgramParser.parse(firstBytes)
            ?: throw IOException("MPEG-TS segment has no program map table.")
        val out = openOutput("ts")
        output = out
        if (info.hasAudio || audioRendition == null) {
            container = Container.TS
            out.write(firstBytes)
            return false
        }
        val plan = prepareAudioPlan(audioRendition, videoSeg)
        if (plan == null) {
            container = Container.TS
            out.write(firstBytes)
            return false
        }
        val combined = CombinedTsWriter(out, info, plan.programInfo, plan.adts)
        writer = combined
        container = Container.TS_MUXED
        combined.start()
        if (plan.emitFirst) {
            combined.writeVideo(firstBytes)
            if (plan.adts) combined.writeAdts(plan.firstBytes) else combined.writeAudioTs(plan.firstBytes)
        } else {
            combined.writeVideo(firstBytes)
        }
        audioPlan = plan
        return true
    }

    // ------------------------------------------------------------------ separate audio rendition

    private fun prepareAudioPlan(rendition: HlsAudioRendition, videoSeg: HlsSegment): AudioPlan? {
        return try {
            val source = openMedia(rendition.url)
            val playlist = source.playlist
            if (playlist.segments.isEmpty()) return null
            val initial: List<HlsSegment>
            var emitFirst = true
            var probeSeg: HlsSegment? = null
            var resumeAfterSequence: Long? = null
            if (playlist.endList) {
                initial = playlist.segments
            } else {
                val match = playlist.segments.firstOrNull { it.sequence == videoSeg.sequence }
                val lastSeq = playlist.segments.last().sequence
                val seqDelta = videoSeg.sequence - lastSeq
                if (match != null) {
                    val idx = playlist.segments.indexOf(match)
                    initial = playlist.segments.subList(idx, playlist.segments.size)
                } else if (seqDelta in 1L..8L) {
                    // Audio playlist trails slightly behind video; probe format without writing pre-video audio.
                    probeSeg = playlist.segments.last()
                    initial = emptyList()
                    emitFirst = false
                    resumeAfterSequence = videoSeg.sequence - 1L
                } else if (kotlin.math.abs(seqDelta) > 64L && videoSeg.programDateTimeMs != null) {
                    val targetPdt = videoSeg.programDateTimeMs
                    val pdtMatch = playlist.segments
                        .filter { it.programDateTimeMs != null }
                        .minByOrNull { kotlin.math.abs((it.programDateTimeMs ?: 0L) - targetPdt) }
                    if (pdtMatch != null) {
                        val idx = playlist.segments.indexOf(pdtMatch)
                        initial = playlist.segments.subList(idx, playlist.segments.size)
                    } else {
                        initial = playlist.segments.takeLast(1)
                    }
                } else {
                    initial = playlist.segments.takeLast(1)
                }
            }
            val firstSeg = probeSeg ?: initial.firstOrNull() ?: return null
            val decoded = decoder.decode(firstSeg) ?: return null
            val queued = if (emitFirst) initial.drop(1) else emptyList()
            val lastSequence = resumeAfterSequence ?: initial.last().sequence
            val bytes = decoded.bytes
            if (decoded.init != null) {
                val parsed = Fmp4InitParser.parse(decoded.init.clearInit)
                val audioConfig = parsed.firstOrNull { it.kind == MediaKind.AUDIO } ?: parsed.firstOrNull()
                if (audioConfig != null) {
                    return AudioPlan(
                        playlistUrl = source.playlistUrl,
                        mode = AudioMode.FMP4,
                        adts = false,
                        programInfo = null,
                        firstBytes = bytes,
                        queued = queued,
                        lastSequence = lastSequence,
                        targetDurationSeconds = playlist.targetDurationSeconds,
                        endList = playlist.endList,
                        fmp4Config = audioConfig,
                        firstDurationSeconds = firstSeg.durationSeconds,
                        emitFirst = emitFirst,
                    )
                }
                return null
            }
            val mode: AudioMode
            val adts: Boolean
            val info: TsProgramInfo?
            when (sniff(bytes)) {
                Sniffed.TS -> {
                    val parsed = TsProgramParser.parse(bytes) ?: return null
                    if (parsed.audioStreams.isEmpty()) return null
                    mode = AudioMode.TS
                    adts = false
                    info = parsed
                }
                Sniffed.ADTS -> {
                    mode = AudioMode.ADTS
                    adts = true
                    info = null
                }
                Sniffed.UNKNOWN -> return null
            }
            AudioPlan(
                playlistUrl = source.playlistUrl,
                mode = mode,
                adts = adts,
                programInfo = info,
                firstBytes = bytes,
                queued = queued,
                lastSequence = lastSequence,
                targetDurationSeconds = playlist.targetDurationSeconds,
                endList = playlist.endList,
                emitFirst = emitFirst,
            )
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun runAudioRendition(shouldStop: () -> Boolean) {
        val plan = audioPlan ?: return
        val combined = writer
        if (plan.fmp4Config == null && combined == null) return
        val queue = ArrayDeque(plan.queued)
        var failures = 0
        try {
            while (!shouldStop()) {
                if (queue.isNotEmpty()) {
                    val seg = queue.removeFirst()
                    val decoded = try {
                        decoder.decode(seg)
                    } catch (_: IOException) {
                        return
                    } ?: continue
                    val fmp4Config = plan.fmp4Config
                    try {
                        if (fmp4Config != null) {
                            writeFmp4Fragments(decoded.bytes, fmp4Config, plan.fallbackMs)
                            plan.fallbackMs += (seg.durationSeconds * 1000.0).toLong()
                        } else if (combined != null) {
                            writeAudioPlan(combined, plan, decoded.bytes)
                        }
                    } catch (_: IOException) {
                        outputFailed = true
                        return
                    }
                    output?.flush()
                    plan.lastSequence = maxOf(plan.lastSequence, seg.sequence)
                    continue
                }
                if (plan.endList) break
                val media = try {
                    fetchMediaPlaylist(plan.playlistUrl).also { failures = 0 }
                } catch (_: IOException) {
                    failures++
                    if (failures >= MAX_PLAYLIST_FAILURES) return
                    delay(retryDelay(failures))
                    continue
                }
                val fresh = media.segments.filter { it.sequence > plan.lastSequence }
                fresh.forEach(queue::addLast)
                if (fresh.isNotEmpty()) plan.lastSequence = fresh.last().sequence
                plan.endList = media.endList
                plan.targetDurationSeconds = media.targetDurationSeconds
                if (queue.isEmpty()) {
                    if (plan.endList) break
                    delay(pollDelay(plan.targetDurationSeconds))
                }
            }
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (_: Exception) {
            // Audio-side failures must never abort the video recording.
        }
    }

    private fun writeAudioPlan(combined: CombinedTsWriter, plan: AudioPlan, bytes: ByteArray) {
        if (plan.adts) combined.writeAdts(bytes) else combined.writeAudioTs(bytes)
    }

    /**
     * Feeds one fMP4 media segment into the combined TS remuxer. [fallbackMs] is only used when
     * the fragment has no `tfdt`; HLS media sequences of separate renditions do not share a base,
     * so the fallback is the running segment duration from zero for each rendition.
     */
    private fun writeFmp4Fragments(bytes: ByteArray, config: Fmp4TrackConfig, fallbackMs: Long) {
        val muxer = remuxer ?: return
        val parsed = Fmp4FragmentParser.parse(bytes, config)
        val fragments = parsed.filter {
            it.trackId == 0 || config.trackId == 0 || it.trackId == config.trackId
        }.ifEmpty { parsed }
        if (fragments.isEmpty()) return
        val timescale = config.timescale.coerceAtLeast(1L)
        val fallbackUnits = fallbackMs * timescale / 1000L
        fragments.forEach { fragment ->
            muxer.writeFragment(
                segment = bytes,
                fragment = fragment,
                config = config,
                fallbackBaseUnits = fallbackUnits,
                ignoreTfdt = false,
            )
        }
    }

    private fun writeMuxedFmp4Segment(
        bytes: ByteArray,
        videoConfig: Fmp4TrackConfig?,
        inlineAudioConfig: Fmp4TrackConfig?,
        fallbackMs: Long,
    ) {
        val muxer = remuxer ?: return
        val fragments = Fmp4FragmentParser.parse(bytes, videoConfig ?: inlineAudioConfig)
        if (fragments.isEmpty()) return
        fragments.forEach { fragment ->
            val targetConfig = when {
                videoConfig != null && (fragment.trackId == videoConfig.trackId || (inlineAudioConfig == null && videoConfig.trackId == 0)) -> videoConfig
                inlineAudioConfig != null && (fragment.trackId == inlineAudioConfig.trackId || (videoConfig == null && inlineAudioConfig.trackId == 0)) -> inlineAudioConfig
                else -> null
            } ?: return@forEach
            val parsedForTrack = if (targetConfig === inlineAudioConfig && videoConfig != null) {
                Fmp4FragmentParser.parse(bytes, inlineAudioConfig).firstOrNull { it.trackId == fragment.trackId } ?: fragment
            } else {
                fragment
            }
            val timescale = targetConfig.timescale.coerceAtLeast(1L)
            val fallbackUnits = fallbackMs * timescale / 1000L
            muxer.writeFragment(
                segment = bytes,
                fragment = parsedForTrack,
                config = targetConfig,
                fallbackBaseUnits = fallbackUnits,
                ignoreTfdt = false,
            )
        }
    }

    // ------------------------------------------------------------------ playlist and HTTP helpers

    private fun openMedia(url: String): MediaSource {
        val fetched = fetchTextWithRetry(url, manifestHeaders)
        if (!HlsPlaylistParser.isMaster(fetched.body)) {
            return MediaSource(fetched.finalUrl, HlsPlaylistParser.parseMedia(fetched.body, fetched.finalUrl))
        }
        val master = HlsPlaylistParser.parseMaster(fetched.body, fetched.finalUrl)
        val variant = master.bestVariant() ?: throw IOException("HLS master playlist has no playable variant.")
        val childUrl = variant.url
        val child = fetchTextWithRetry(childUrl, manifestHeaders)
        return MediaSource(child.finalUrl, HlsPlaylistParser.parseMedia(child.body, child.finalUrl))
    }

    private fun fetchMediaPlaylist(url: String): HlsMediaPlaylist {
        val fetched = fetchTextOrNull(url, manifestHeaders) ?: throw IOException("HLS playlist refresh failed.")
        return HlsPlaylistParser.parseMedia(fetched.body, fetched.finalUrl)
    }

    private fun fetchMediaPlaylistWithRetry(url: String): HlsMediaPlaylist {
        val fetched = fetchTextWithRetry(url, manifestHeaders)
        return HlsPlaylistParser.parseMedia(fetched.body, fetched.finalUrl)
    }

    private fun fetchTextWithRetry(
        url: String,
        headers: Map<String, String>,
        attempts: Int = 3,
    ): LoadedText {
        var last: Exception? = null
        repeat(attempts) { index ->
            try {
                return fetchTextOrNull(url, headers) ?: throw IOException("HLS manifest request failed.")
            } catch (failure: Exception) {
                last = failure
                if (index < attempts - 1) Thread.sleep(200L * (index + 1))
            }
        }
        throw IOException("HLS manifest could not be loaded.", last)
    }

    private fun fetchTextOrNull(url: String, headers: Map<String, String>): LoadedText? {
        val fetched = http.get(url, headers, MAX_MANIFEST_BYTES) ?: return null
        val body = String(fetched.bytes, Charsets.UTF_8)
        if (!body.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U", ignoreCase = true)) {
            return null
        }
        return LoadedText(fetched.finalUrl, body)
    }

    private fun sniff(data: ByteArray): Sniffed {
        if (data.size >= 188 && (data[0].toInt() and 0xFF) == 0x47) {
            if (data.size == 188 || (data.size > 188 && (data[188].toInt() and 0xFF) == 0x47)) {
                return Sniffed.TS
            }
        }
        val offset = SampleAesAdtsDecryptor.skipId3(data, 0)
        if (offset + 1 < data.size &&
            (data[offset].toInt() and 0xFF) == 0xFF &&
            (data[offset + 1].toInt() and 0xF6) == 0xF0
        ) {
            return Sniffed.ADTS
        }
        return Sniffed.UNKNOWN
    }

    private fun stripId3Tags(data: ByteArray): ByteArray {
        val start = SampleAesAdtsDecryptor.skipId3(data, 0)
        return if (start <= 0 || start >= data.size) data else data.copyOfRange(start, data.size)
    }

    private fun pollDelay(targetDurationSeconds: Double): Long =
        ((targetDurationSeconds * 500.0).toLong()).coerceIn(1_000L, 4_000L)

    private fun retryDelay(failures: Int): Long =
        (1_000L * failures).coerceAtMost(5_000L)

    private companion object {
        const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        const val MAX_PLAYLIST_FAILURES = 8
        const val MAX_SKIPPED_SEGMENTS = 5
    }
}
