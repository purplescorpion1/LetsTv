# LetsTv — IPTV Android app

## Disclaimer
LetsTv is purely an IPTV player and does not include or provide any streams nor is it associated with any provider that does.

## How To Install
Download zip from [Releases](https://github.com/purplescorpion1/LetsTv/releases) section <br>
Unzip <br>
Install APK on android mobile device (enable install from unknown sources in your device settings and disable any blocks eg auto block on Samsung Devices to allow install of 3rd party apps)

## Screenshots
<img src="/preview/1.png" alt="drawing" width="200"/><img src="/preview/2.png" alt="drawing" width="200"/><img src="/preview/3.png" alt="drawing" width="200"/>

## Features
- Add M3U playlists from a URL or a local file (.m3u / .m3u8)
- Add Xtream Codes accounts (server + username + password); live channels and the account XMLTV EPG are fetched and linked automatically
- Add Stalker server via Mac address and additional credentials if required
- EPG via XMLTV (.xml or .gz gzip-compressed)
- ExoPlayer playback: HLS, DASH, SmoothStreaming, RTSP, and progressive media
- DRM: Widevine and ClearKey (license URL from playlist)
- Software SAMPLE-AES decryption for Apple FairPlay-keyformat HLS: MPEG-TS H.264/ADTS, packed ADTS audio, and fMP4 cbcs, keyed from a static `license_key` — see [Protected HLS (Apple FairPlay / SAMPLE-AES)](#protected-hls-apple-fairplay--sample-aes)
- Adaptive-manifest MIME detection for extension-less streams
- Protected-HLS companion discovery for incompatible SAMPLE-AES/FairPlay manifests
- Scheduled recordings from the EPG guide or per-channel manual recording, with configurable padding around programme start/end (default 2 min each side, 1-minute steps up to 10 min)
- Background recording without playback: multiple channels at once, screen off or app closed, streams recorded straight through their decryption to a chosen folder
- FFmpeg software-decoder fallback for audio, video, and bitmap subtitles
- Kodi inputstream property compatibility, including request headers and forced manifest types
- Atomic JSON-backed playlists/channels/EPG storage
- Dark phone UI (Jetpack Compose Material 3)
- Backup and Restore app settings to/from exported file
- Cast support for majority of stream types

## Protected HLS (Apple FairPlay / SAMPLE-AES)

Android has no Apple FairPlay CDM, so a FairPlay licence exchange cannot run in the app. What LetsTv can do is decrypt **Apple SAMPLE-AES** in software when the playlist supplies the raw key material — the shape used by IPTV lists that pair `METHOD=SAMPLE-AES` / `KEYFORMAT="com.apple.streamingkeydelivery"` (`skd://…`) with a Kodi `license_key`.

### What is handled

| HLS media shape | Support |
| --- | --- |
| `METHOD=SAMPLE-AES` MPEG-TS — H.264 NAL units (type 1/5), including Unified Streaming private `zavc` video streams | Decrypted and repacketised, PTS/DTS and continuity preserved; PMT types normalised for Media3 |
| `METHOD=SAMPLE-AES` MPEG-TS with ADTS audio in the transport stream | Decrypted |
| `METHOD=SAMPLE-AES` packed ADTS `.aac` audio renditions (ID3-timestamped) | Decrypted in place, ID3 prefix preserved |
| `METHOD=SAMPLE-AES` fMP4 / CMAF HLS (`#EXT-X-MAP`, cbcs) | Decrypted via the existing cbcs sample decrypter |
| `METHOD=AES-128` full-segment encryption | Handled natively by Media3, untouched |
| Widevine / PlayReady / `SAMPLE-AES-CTR` | Not software-decrypted |

Master playlists, audio/subtitle renditions, `#EXT-X-MAP` init segments, key URIs and live playlist reloads are all rewritten through an internal resource layer, so Media3 only ever sees clear playlists and clear segments. Live media playlists are re-fetched on each reload, keeping `#EXT-X-MEDIA-SEQUENCE` (and therefore the sequence-derived IV) in step with the segment window.

### `license_key` formats

Set `#KODIPROP:inputstream.adaptive.license_type=clearkey` (or `fairplay`) with one of:

| Format | Meaning |
| --- | --- |
| `<kid>:<key>` | Content key for that KID. Works on its own for fMP4 cbcs, identity-key tags, and SAMPLE-AES with a playlist `IV=` attribute. |
| `<kid>:<key>:<iv>` | Content key plus the KIV — needed for FairPlay `skd://` **MPEG-TS**, whose IV comes from the FairPlay licence response and not the playlist. |
| `<kid>:<key><iv>` | 32-byte presentation key (first 16 bytes content key, last 16 bytes KIV) — the Unified Streaming FairPlay form. |

- KIDs are matched against `skd://<uuid>` / `skd://…/<uuid>` URIs (hyphens accepted); a non-hex `skd://` asset id falls back to the single declared key.
- If the key tag carries `IV=0x…` that value is used; otherwise the KIV, otherwise the media sequence number per RFC 8216.
- `KEYFORMAT="identity"` tags fetch the key from their URI (relative, `http(s)://`, or `data:` base64/hex).
- When the playlist is FairPlay TS with no IV anywhere, the app says so and tells you to supply the KIV instead of failing silently; with no usable static key it still tries the existing companion clear DASH/HLS discovery.

### Example playlist entry

```m3u
#EXTINF:-1 tvg-name="Example Channel",Example Channel
#KODIPROP:inputstream.adaptive.manifest_type=hls
#KODIPROP:inputstream.adaptive.license_type=clearkey
#KODIPROP:inputstream.adaptive.license_key=00112233445566778899aabbccddeeff:ffeeddccbbaa99887766554433221100:0f1e2d3c4b5a69788796a5b4c3d2e1f0
https://stream.example/channel/master.m3u8
```

## Recording

LetsTv records channels straight from the stream bytes — never the screen. A recording opens its own connection to the channel, runs the same headers/key/decryption pipeline as playback, and writes the decrypted media to disk; the player does not have to be open and the stream does not have to be on screen.

### Settings → Recording options

- **Recording location** — pick any folder with the system folder picker (SAF); the app keeps read/write access across reboots. Without a chosen folder, recordings go to the app's own `Recordings` folder under external app storage.
- **Record before programme start** / **Record after programme end** — 0–10 minutes in 1-minute steps, default **2 minutes** each.
- **Exact alarms** — opens the system permission screen; when exact alarms are allowed, scheduled recordings start on time while the app is closed. Without it, Android may defer a start to the next maintenance window.
- **Show recordings** — opens a separate screen with every active task (Scheduled / Recording with live size, **Stop** or **Cancel**) and every finished file (Completed + filename + size, Failed + reason, Cancelled, **Remove**).

### Starting and stopping a recording

- **Channel list (playlist screen)** — long-pressing a channel opens its full-day EPG popup. The popup's top-right button is **Manual record** (date, start time, end time); while a manual recording for that channel is active it reads **Stop recording** and stops it. Long-pressing a programme in that popup offers **Record programme** — or **Stop recording** when that programme already has an active task.
- **Guide** — long-pressing a programme (or the hero programme at the top) opens **Record programme** / **Manual record**; an active programme recording turns the action into **Stop recording**.
- **Record programme** captures `programme start − padBefore` through `programme stop + padAfter`. If the programme has already started (or its padded lead-in has passed), recording starts immediately and runs until `programme stop + padAfter`. A programme that has already finished is rejected with a message.
- **Manual record** uses the chosen date/start/end times; a start time in the past begins immediately until the end time, and an end that would cross midnight rolls to the next day.
- A recording can also be stopped at any time from the notification's **Stop** action or from **Settings → Recording options → Show recordings**.

### Running without the screen or the app

- A foreground service (`mediaPlayback` type, ongoing notification with a **Stop** action) runs all active recordings. Each task gets its own coroutine and recorder, so several channels can record in parallel while one plays (or while none plays).
- While anything is recording the service holds a partial wake lock and a low-latency Wi-Fi lock, so the CPU and stream continue with the screen off, the app in the background, or the task swiped away. When nothing is recording both locks are released and the service stops — idle time costs no battery.
- Scheduled recordings are started by `AlarmManager` (`setExactAndAllowWhileIdle`, falling back to `setAndAllowWhileIdle` without the exact-alarm permission). A boot receiver re-arms future alarms; a recording still inside its window after a process restart resumes and appends to the same file when the folder allows it.
- Stopping a running recording keeps the file and marks it completed; cancelling a scheduled task marks it cancelled.

### What can be recorded

- **HLS** — highest-bandwidth variant; live playlists are polled and each new segment (by media sequence) is decrypted and appended. MPEG-TS streams record as `.ts`; packed ADTS audio as `.aac`; fMP4 (CMAF) streams write their init then decrypted segments as `.mp4`. HLS `EXT-X-ENDLIST` playlists record all segments and finish early.
- **DASH** — highest-bandwidth video representation plus its main audio representation. fMP4 segments (SegmentTemplate `$Number$`/`$Time$`/SegmentTimeline, SegmentList and SegmentBase) are decrypted and remuxed into one MPEG-TS file (H.264/HEVC video, AAC/AC-3/E-AC-3/MP3 audio). SegmentBase single-file VOD reads the initialization range and the `sidx` index with HTTP Range requests and fetches each indexed subsegment by range, so the whole file is never downloaded at once (without `indexRange` the whole fragmented file is fetched once up to 256 MB). DASH with MPEG-TS segments is copied directly, joining separate video/audio TS representations into one program. VOD manifests (`type="static"`) record every segment and finish early; live manifests poll the MPD, start on the newest complete segment, and keep recording new segments (a live SegmentBase polls its index range for new references).
- **SmoothStreaming (MS-SSTR)** — highest-quality H.264/HEVC video and AAC/AC-3/E-AC-3 audio QualityLevels, with codec config taken from `CodecPrivateData`; VOD records every chunk, live starts on the newest chunk and polls the manifest. PlayReady-protected manifests are rejected with a message.
- **RTSP** — a direct RTSP/1.0 client (RTSP and RTSPS, Basic/Digest auth, DESCRIBE/SETUP/PLAY/TEARDOWN, keepalive) records TCP-interleaved RTP: H.264 (single NAL, STAP-A, FU-A) and H.265 (single NAL, AP, FU) with parameter sets from SDP `sprop-*` or learned in-band, AAC (`MPEG4-GENERIC`, AAC-hbr AU headers) wrapped into ADTS, and MPEG-TS over RTP (`MP2T`, payload type 33) copied as TS packets. Everything is written as one MPEG-TS file.
- **Decryption** — segment decryption matches playback: `AES-128` full-segment (key URI, `IV=` or media-sequence IV), Apple `SAMPLE-AES`/FairPlay-keyformat (`skd://`) with the static `license_key` material and KIV, identity key URIs/`data:` keys, and ClearKey/cbcs/cenc fMP4 via the existing CENC decrypter. For DASH ClearKey, keys come from `license_key` (`kid:key` pairs / JWK JSON) or a ClearKey licence server (POST of the MPD key id returning a JWK set). Widevine/PlayReady streams cannot be recorded because Android's CDM does not expose decoded stream bytes; those tasks fail with an explanatory message in the recordings list.
- **Separate HLS audio renditions** — when a master playlist delivers audio separately from the video variant, the recorder combines both into one output: TS video + TS audio and TS video + packed ADTS audio use a combined PAT/PMT transport stream (PIDs remapped, ADTS wrapped into PES with the ID3 timestamp); fMP4 video + fMP4 audio renditions are remuxed together into one MPEG-TS file.
- **Progressive streams** — continuous MPEG-TS (and other progressive HTTP media) are copied byte for byte to `.ts`/matching extension until the stop time.
- **Not recordable** — Widevine/PlayReady-only DASH, PlayReady SmoothStreaming, DASH SegmentBase files that are plain non-fragmented MP4, and RTSP streams that carry neither H.264/H.265/AAC nor MPEG-TS. Those tasks fail with an explanatory message in the recordings list.

## Toolchain (pinned)
- Gradle 9.9.4
- Gradle daemon JVM toolchain 25
- Android Gradle Plugin 9.5.3
- Kotlin 2.5.0
- compileSdk: API 37.1 (minor API level 1)
- targetSdk: API 37
- minSdk: API 31 (Android 12)
- Java / Kotlin bytecode target: 17

## Libraries
- Jetpack Compose BOM 2026.12.00
- Activity Compose 1.13.1
- Lifecycle Runtime / ViewModel Compose 2.11.1
- Navigation Compose 2.10.2
- Core KTX 1.20.0
- Media3 / ExoPlayer 1.11.2
- NextLib Media3 Extensions 1.11.1-0.19.0
- OkHttp 5.5.1
- kotlinx-coroutines-android 1.11.0
- MediaRouter 1.9.1
- Play Services Cast Framework 23.0.0

## Build
Open the folder in Android Studio, then:
1. Tools > SDK Manager → install Android SDK Platform 37.1
2. Sync project with Gradle files
3. Run on an Android 12+ device/emulator

Command line:

```powershell
.\gradlew.bat :app:assembleDebug
```

## Package
`com.letstv.app`

## Licence
GPL-3.0. See [`LICENSE`](LICENSE) and [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
