package com.letstv.app.ui.tv

import android.content.Context

/**
 * Persisted Android TV layout state: which playlists are collapsed in the "My list" panel and
 * the last playlist/group the guide was showing. Stored in SharedPreferences so it survives app
 * restarts and force stops.
 */
class TvUiPreferences(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun collapsedPlaylists(): Set<String> =
        prefs.getStringSet(KEY_COLLAPSED, null)?.toSet() ?: emptySet()

    fun saveCollapsedPlaylists(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_COLLAPSED, ids).commit()
    }

    fun lastViewPlaylistId(): String? =
        prefs.getString(KEY_LAST_PLAYLIST, null)?.takeIf { it.isNotBlank() }

    fun lastViewGroupKey(): String? =
        prefs.getString(KEY_LAST_GROUP, null)?.takeIf { it.isNotBlank() }

    fun saveLastView(playlistId: String, groupKey: String) {
        prefs.edit()
            .putString(KEY_LAST_PLAYLIST, playlistId)
            .putString(KEY_LAST_GROUP, groupKey)
            .commit()
    }

    fun clearLastView() {
        prefs.edit().remove(KEY_LAST_PLAYLIST).remove(KEY_LAST_GROUP).commit()
    }

    private companion object {
        const val PREFS_NAME = "letstv_tv_ui"
        const val KEY_COLLAPSED = "collapsed_playlists"
        const val KEY_LAST_PLAYLIST = "last_playlist"
        const val KEY_LAST_GROUP = "last_group"
    }
}
