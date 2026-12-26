package com.letstv.app.data.local

import android.content.Context

/** Snapshot of all persisted player and recording preferences for backup and restore. */
data class PlayerSettingsSnapshot(
    val subtitlesEnabled: Boolean = false,
    val preferredSubtitleLanguage: String? = null,
    val preferredSubtitleLabel: String? = null,
    val recordingPadBeforeMinutes: Int = 2,
    val recordingPadAfterMinutes: Int = 2,
    val recordingLocationUri: String? = null,
)

/**
 * Player-wide choices that must survive moving from one channel to the next.
 *
 * Subtitles are intentionally global: turning them on for one stream also turns them on for the
 * next stream. The last selected language and label are kept so a stream with the same track can
 * restore exactly what the viewer chose; streams without that language fall back to their first
 * available subtitle track.
 */
class PlayerPreferences(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("letstv_player", Context.MODE_PRIVATE)

    var subtitlesEnabled: Boolean
        get() = prefs.getBoolean(KEY_SUBTITLES_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SUBTITLES_ENABLED, value).apply()
        }

    val preferredSubtitleLanguage: String?
        get() = prefs.getString(KEY_SUBTITLE_LANGUAGE, null)?.takeIf { it.isNotBlank() }

    val preferredSubtitleLabel: String?
        get() = prefs.getString(KEY_SUBTITLE_LABEL, null)?.takeIf { it.isNotBlank() }

    /** Enables subtitles globally and remembers the chosen track for the next stream. */
    fun rememberSubtitle(language: String?, label: String?) {
        prefs.edit()
            .putBoolean(KEY_SUBTITLES_ENABLED, true)
            .putOrRemove(KEY_SUBTITLE_LANGUAGE, language)
            .putOrRemove(KEY_SUBTITLE_LABEL, label)
            .apply()
    }

    /** Disables subtitles globally without forgetting the last preferred track. */
    fun disableSubtitles() {
        prefs.edit().putBoolean(KEY_SUBTITLES_ENABLED, false).apply()
    }

    fun snapshot(): PlayerSettingsSnapshot = PlayerSettingsSnapshot(
        subtitlesEnabled = subtitlesEnabled,
        preferredSubtitleLanguage = preferredSubtitleLanguage,
        preferredSubtitleLabel = preferredSubtitleLabel,
    )

    fun restore(snapshot: PlayerSettingsSnapshot) {
        prefs.edit()
            .putBoolean(KEY_SUBTITLES_ENABLED, snapshot.subtitlesEnabled)
            .putOrRemove(KEY_SUBTITLE_LANGUAGE, snapshot.preferredSubtitleLanguage)
            .putOrRemove(KEY_SUBTITLE_LABEL, snapshot.preferredSubtitleLabel)
            .apply()
    }

    private fun android.content.SharedPreferences.Editor.putOrRemove(key: String, value: String?) =
        if (value.isNullOrBlank()) remove(key) else putString(key, value)

    private companion object {
        const val KEY_SUBTITLES_ENABLED = "subtitles_enabled"
        const val KEY_SUBTITLE_LANGUAGE = "subtitle_language"
        const val KEY_SUBTITLE_LABEL = "subtitle_label"
    }
}
