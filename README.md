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
- Software SAMPLE-AES decryption for HLS (`license_type=clearkey`/`fairplay` with a static `license_key=kid:key`, `kid:key:iv`, or 32-byte `key||iv` presentation key): MPEG-TS H.264/AAC, packed ADTS audio, and fMP4 cbcs — including FairPlay `skd://` key ids mapped onto the supplied static key (TS FairPlay also needs its licence IV, supplied as KIV or an `IV=` attribute)
- Adaptive-manifest MIME detection for extension-less streams
- Protected-HLS companion discovery for incompatible SAMPLE-AES/FairPlay manifests
- FFmpeg software-decoder fallback for audio, video, and bitmap subtitles
- Kodi inputstream property compatibility, including request headers and forced manifest types
- Atomic JSON-backed playlists/channels/EPG storage
- Dark phone UI (Jetpack Compose Material 3)
- Backup and Restore app settings to/from exported file
- Cast support for non drm streams and limited support for clearkey streams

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
