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
- FFmpeg software-decoder fallback for audio, video, and bitmap subtitles
- Kodi inputstream property compatibility, including request headers and forced manifest types
- Atomic JSON-backed playlists/channels/EPG storage
- Dark phone UI (Jetpack Compose Material 3)
- Backup and Restore app settings to/from exported file
- Cast support for non drm streams and limited support for clearkey streams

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

Software SAMPLE-AES decryption applies to local playback; casting still uses the existing non-DRM/ClearKey paths.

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
