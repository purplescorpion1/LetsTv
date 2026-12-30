# LetsTv — IPTV Android App

## Disclaimer
LetsTv is an IPTV player only. It does not include, host, or endorse any streams.

## Install
1. Download and unzip the release archive from [Releases](https://github.com/purplescorpion1/LetsTv/releases).
2. Enable installation from unknown sources on Android (and disable restrictions such as Samsung Auto Blocker if enabled), then install the APK.

## Screenshots
### Android Mobile
<img src="/preview/1.png" alt="Home" width="200"/><img src="/preview/2.png" alt="Player" width="200"/><img src="/preview/3.png" alt="Guide" width="200"/>

### Android TV
<img src="/preview/4.png" alt="Playertv" width="500"/><img src="/preview/5.png" alt="Guidetv" width="500"/>

## Features
- **Sources & EPG:** M3U/M3U8 (URL or local file), Xtream Codes (auto-linked channels + XMLTV EPG), Stalker Portal (MAC + optional credentials), XMLTV (`.xml` / `.xml.gz`), and Kodi `#KODIPROP:inputstream.adaptive` properties/headers.
- **Playback:** Media3/ExoPlayer for HLS, DASH, SmoothStreaming, RTSP/RTSPS, and progressive HTTP streams, with automatic MIME detection for extension-less URLs and FFmpeg software decoding (NextLib) for audio, video, and bitmap subtitles.
- **DRM & Software Decryption:** Native Widevine/ClearKey license URLs plus static ClearKey (`kid:key`) and software Apple FairPlay/`SAMPLE-AES` decryption (TS H.264/`zavc`, TS/packed ADTS, `cbcs` fMP4, `identity` URI/`data:` keys, and companion clear manifest fallback).
- **Chromecast & DLNA:** Local LAN HTTP proxy origin that forwards channel headers, caches live segments, resolves Stalker streams, and decrypts/repackages DASH, ClearKey (`cenc`/`cbcs`/`cbc1`), and `SAMPLE-AES` HLS streams to clear HLS for Cast receivers. A second backend discovers UPnP/DLNA MediaRenderers over SSDP (including VIDAA TVs without Google Cast) and casts with AVTransport, reusing the same origin and republishing adaptive streams as progressive MPEG-TS when the TV does not advertise HLS. On Android 17+, DLNA discovery asks for Nearby devices (local network) access at runtime.
- **Background & Scheduled Recording:** Player-free stream capture running in parallel via a wake/Wi-Fi-locked foreground service; EPG programme scheduling (0–10 min start/end padding, exact-alarm & boot re-arm) and manual timer recording to a chosen SAF folder or app `Recordings` directory.
- **Android TV Layout:** Remote-friendly interface with a full-screen EPG guide, mini player, and side panels for playlists, groups, recordings, VOD and settings. The guide reopens on the last channel you played, pressing Back lands on that channel's group in the playlist list (or **All channels** if it has no group), expanding/collapsing keeps the selection on the row you toggled, and switching groups is instant because the playlist and guide stay in memory.
- **Android TV Multiscreen:** **Multiscreen** on the fullscreen player hands the running stream to the first cell of a live grid; **Add screen** picks another channel from the guide. Equal grids (2 side-by-side, 3+ in a centred grid), **Enlarge screen** / **Reduce screen**, **Move to corner** (two streams), per-screen **Pause** / **Resume**, **Change channel**, **Remove screen** and **Restore last screens**. Audio follows the highlighted screen unless **Keep sound on this screen** pins it. The D-pad moves the highlight, OK opens the screen menu, and Back backs out of the menu/guide — pressing Back twice exits multiscreen and keeps the highlighted stream fullscreen. Each screen is a separate live ExoPlayer decoding in parallel, so multiscreen is hardware dependent: every added stream costs more CPU, decoder sessions, RAM and network bandwidth, and how many play smoothly varies by device (a couple of screens is safe on most boxes, low-end hardware saturates sooner).
- **Mobile Player Gestures:** On the mobile player, once the control overlay hides, a one-finger vertical drag on the left half of the screen adjusts media volume and on the right half adjusts screen brightness — up increases, down decreases, drag across ~60% of the screen height for the full range. A bar HUD on the adjusted edge fills from empty (muted / the device's lowest safe brightness) to full (max volume / full brightness); the empty brightness end stops at the device's safe minimum backlight rather than going black. Brightness is applied per-window and the player hands back to system brightness when you leave it. A two-finger vertical swipe zaps to the previous/next channel, a single tap brings the controls back, and the shortcut row sits above the native seek bar instead of covering it.
- **Remembers Your Place:** Expanded/collapsed playlists, the last guide view, favorites, sorting, subtitle and recording choices all survive closing the app — even a force stop.
- **Backup & Restore:** Save playlists, channels, EPG sources and app settings to a zip file and restore them later. On Android TV you can also restore straight from the **Add playlist** screen — the confirmation button is focused automatically for the remote, so you can accept or cancel right away.
- **UI & Backup:** Jetpack Compose Material 3 dark theme (`com.letstv.app`), atomic JSON storage, and settings/playlist backup & restore.

## Protected HLS (Apple FairPlay / SAMPLE-AES)

Android has no FairPlay CDM, so LetsTv decrypts `METHOD=SAMPLE-AES` streams in software when static keys are provided via `#KODIPROP:inputstream.adaptive.license_type=clearkey` (or `fairplay`) and rewrites playlists/segments through a local resource layer for Media3, Chromecast, and recording.

| Stream shape | Handling |
| --- | --- |
| `SAMPLE-AES` MPEG-TS (H.264 NAL 1/5, `zavc`, ADTS) | Software-decrypted, PMT stream types normalised, PTS/DTS preserved |
| `SAMPLE-AES` packed ADTS (`.aac` with ID3 timestamps) | Decrypted in place with ID3 timestamp preserved |
| `SAMPLE-AES` fMP4 / CMAF (`#EXT-X-MAP`, `cbcs`) | Decrypted via CENC `cbcs` decryptor |
| `AES-128` full-segment | Native Media3 (playback) / AES-CBC (recording & Cast) |
| Widevine / PlayReady / `SAMPLE-AES-CTR` TS | Not software-decrypted (Widevine/PlayReady playback uses Android CDM) |

**`license_key` formats:**
- `<kid>:<key>` — content key (fMP4 `cbcs`, `identity` tags, or `SAMPLE-AES` with playlist `IV=`).
- `<kid>:<key>:<iv>` — content key + KIV (required for FairPlay `skd://` MPEG-TS when IV is absent from the playlist).
- `<kid>:<key><iv>` — 32-byte Unified Streaming presentation key (`key || KIV`).

KIDs match `skd://<uuid>` / `skd://…/<uuid>` URIs (single key fallback for non-hex asset IDs). IV precedence: playlist `IV=0x…`, then KIV, then RFC 8216 media sequence. `KEYFORMAT="identity"` keys load from `http(s)://`, relative URIs, or `data:`.

```m3u
#EXTINF:-1 tvg-name="Example Channel",Example Channel
#KODIPROP:inputstream.adaptive.manifest_type=hls
#KODIPROP:inputstream.adaptive.license_type=clearkey
#KODIPROP:inputstream.adaptive.license_key=00112233445566778899aabbccddeeff:ffeeddccbbaa99887766554433221100:0f1e2d3c4b5a69788796a5b4c3d2e1f0
https://stream.example/channel/master.m3u8
```

## Recording

Recordings fetch and decrypt streams directly over HTTP/RTSP inside a foreground service (`mediaPlayback`, wake + Wi-Fi locks) without needing the player UI or screen on. Multiple channels record concurrently and automatically resume appending if restarted mid-window.

- **Controls:** Long-press a channel (EPG popup → **Manual record** / **Record programme**) or a Guide programme; manage active, scheduled, and completed files under **Settings → Recording options → Show recordings** or from the ongoing notification (**Stop**).
- **Storage & Scheduling:** Save to any SAF folder or default external app `Recordings` directory; `padBefore`/`padAfter` default to 2 min (0–10 min, 1-min steps); scheduled starts use `AlarmManager` exact alarms. Exact timing needs no permission on Android 8–11, uses `SCHEDULE_EXACT_ALARM` on Android 12–12L and the auto-granted `USE_EXACT_ALARM` on Android 13+, so Android TV devices without an "Alarms & reminders" settings screen still record on time; if the system still withholds exact alarms the app falls back to a Doze-tolerant inexact alarm and the foreground recorder reconciles the persisted task list (re-armed on boot, after a permission change and whenever the app opens).

| Source | Output & Notes |
| --- | --- |
| **HLS** | Live polling by sequence (`.ts`, `.aac` for packed ADTS); fMP4 (`#EXT-X-MAP`) and separate TS/ADTS/fMP4 audio renditions are sequence/`PROGRAM-DATE-TIME`-aligned, A/V-interleaved, and muxed to `.ts`. Decryption covers `AES-128`, `SAMPLE-AES`/FairPlay, `identity` keys, and ClearKey (`kid:key` / licence URL). |
| **DASH** | VOD & live (`SegmentTemplate`, `SegmentList`, `SegmentBase` Range + `sidx`); H.264/HEVC (`avc1`/`avc3`/`hvc1`/`hev1`) + AAC/AC-3/E-AC-3/MP3 fMP4 decrypted (ClearKey `kid:key`/KIV/licence server) and interleaved into `.ts`; TS representations copied/muxed to `.ts`. |
| **SmoothStreaming** | H.264/HEVC + AAC/AC-3/E-AC-3 (`CodecPrivateData`) remuxed and interleaved into `.ts`. |
| **RTSP / RTSPS** | TCP-interleaved RTP (Basic/Digest auth): H.264, H.265, AAC-hbr, or MPEG-TS (`MP2T`) muxed to `.ts`. |
| **Progressive HTTP** | Continuous MPEG-TS / progressive streams copied byte-for-byte until stop time. |
| **Unsupported** | Widevine/PlayReady-only DASH or SmoothStreaming, non-fragmented single-file MP4 DASH, and non-H.264/H.265/AAC/MP2T RTSP (rejected with an error message). |

## Toolchain & Libraries
- **Toolchain:** Gradle 9.9.4 · AGP 9.5.3 · Kotlin 2.5.0 · `compileSdk` 37.1 · `targetSdk` 37 · `minSdk` 26 (Android 8.0) · JVM bytecode 17
- **Dependencies:** Jetpack Compose BOM `2026.12.00` · Activity Compose `1.13.1` · Lifecycle `2.11.1` · Navigation `2.10.2` · Core KTX `1.20.0` · Media3 / ExoPlayer `1.11.2` · NextLib Media3 Ext `1.12.0-rc02-0.21.0` · OkHttp `5.5.1` · Coroutines Android `1.11.0` · MediaRouter `1.9.1` · Play Services Cast `23.0.0`

## Build & Tests
Open in Android Studio with **Android SDK Platform 37.1**, or build/test from the CLI:

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest
```

## Licence
GPL-3.0 — see [`LICENSE`](LICENSE) and [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
