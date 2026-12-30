package com.letstv.app.ui.tv

import android.content.Context
import com.letstv.app.data.model.Channel
import org.json.JSONArray
import org.json.JSONObject

/** One entry in the TV player's last-played channel history. */
data class TvRecentChannel(
    val playlistId: String,
    val channelId: String,
    val name: String,
    val logoUrl: String?,
    val groupTitle: String?,
    /** Guide key (tvg-id / override / name) so recent tiles can resolve an EPG fallback logo. */
    val guideKey: String? = null,
)

/**
 * Small persistent last-played list for the TV fullscreen overlay. The player resolves the stored
 * playlist/channel id back through PlaylistRepository before tuning so fresh portal tokens and
 * current headers are always used.
 */
class TvRecentChannels(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun list(): List<TvRecentChannel> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val playlistId = item.optString("playlistId").takeIf { it.isNotBlank() } ?: continue
                    val channelId = item.optString("channelId").takeIf { it.isNotBlank() } ?: continue
                    add(
                        TvRecentChannel(
                            playlistId = playlistId,
                            channelId = channelId,
                            name = item.optString("name"),
                            logoUrl = item.optString("logoUrl").takeIf { it.isNotBlank() },
                            groupTitle = item.optString("groupTitle").takeIf { it.isNotBlank() },
                            guideKey = item.optString("guideKey").takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun record(playlistId: String, channel: Channel) {
        val entry = TvRecentChannel(
            playlistId = playlistId,
            channelId = channel.id,
            name = channel.name,
            logoUrl = channel.logoUrl,
            groupTitle = channel.groupTitle,
            guideKey = channel.guideKey,
        )
        val updated = buildList {
            add(entry)
            list().forEach { existing ->
                val same = existing.playlistId == playlistId && existing.channelId == channel.id
                if (!same && size < MAX_ENTRIES) add(existing)
            }
        }
        save(updated)
    }

    fun remove(playlistId: String, channelId: String) {
        save(list().filterNot { it.playlistId == playlistId && it.channelId == channelId })
    }

    /** Replaces the whole history (used when a backup is restored). */
    fun replaceAll(entries: List<TvRecentChannel>) {
        save(entries.take(MAX_ENTRIES))
    }

    fun clear() {
        prefs.edit().remove(KEY_ENTRIES).apply()
    }

    private fun save(entries: List<TvRecentChannel>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject().apply {
                    put("playlistId", entry.playlistId)
                    put("channelId", entry.channelId)
                    put("name", entry.name)
                    put("logoUrl", entry.logoUrl ?: "")
                    put("groupTitle", entry.groupTitle ?: "")
                    put("guideKey", entry.guideKey ?: "")
                },
            )
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    private companion object {
        const val PREFS_NAME = "letstv_tv_recent"
        const val KEY_ENTRIES = "entries"
        const val MAX_ENTRIES = 12
    }
}
