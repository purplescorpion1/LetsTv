package com.letstv.app.ui.components

/** About-app section copy shared by the mobile and Android TV settings screens. */
object AboutAppInfo {
    val playback: List<String> = listOf(
        "HLS · DASH · SmoothStreaming · RTSP · progressive MP4/WebM",
        "Widevine and ClearKey DRM via inputstream.adaptive properties",
        "Per-channel referrer, origin and user-agent headers",
    )

    val openSourceLicences: List<String> = listOf(
        "LetsTv is licensed under GPL-3.0.",
        "The full licence and NextLib native-dependency notices are bundled in the app.",
    )

    val storage: List<String> = listOf(
        "Playlists, channels and guides are stored on this device only.",
        "Guide programmes live in a local SQLite database; nothing is uploaded anywhere.",
    )
}
