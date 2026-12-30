package com.letstv.app.data.local

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgKind
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.LogoPreference
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.model.PlaylistLibraryOrder
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON round-trip for the persisted models. org.json ships with the Android runtime, so this
 * stays dependency-free and survives R8 (no reflective class names, unlike ObjectOutputStream).
 */
internal object JsonCodec {

    fun playlistToJson(p: Playlist): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("url", p.url)
        put("isLocal", p.isLocal)
        put("epgUrl", p.epgUrl ?: JSONObject.NULL)
        put("userAgent", p.userAgent ?: JSONObject.NULL)
        put("referrer", p.referrer ?: JSONObject.NULL)
        put("channelCount", p.channelCount)
        put("createdAt", p.createdAt)
        put("updatedAt", p.updatedAt)
        put("groupOrder", p.groupOrder.name)
        put("channelOrder", p.channelOrder.name)
        put("passwordSalt", p.passwordSalt ?: JSONObject.NULL)
        put("passwordHash", p.passwordHash ?: JSONObject.NULL)
        put("kind", p.kind.name)
        put("xtreamServer", p.xtreamServer ?: JSONObject.NULL)
        put("xtreamUsername", p.xtreamUsername ?: JSONObject.NULL)
        put("xtreamPassword", p.xtreamPassword ?: JSONObject.NULL)
        put("stalkerServer", p.stalkerServer ?: JSONObject.NULL)
        put("stalkerMac", p.stalkerMac ?: JSONObject.NULL)
        put("stalkerUsername", p.stalkerUsername ?: JSONObject.NULL)
        put("stalkerPassword", p.stalkerPassword ?: JSONObject.NULL)
        put("stalkerDeviceId", p.stalkerDeviceId ?: JSONObject.NULL)
        put("stalkerDeviceId2", p.stalkerDeviceId2 ?: JSONObject.NULL)
        put("stalkerSerial", p.stalkerSerial ?: JSONObject.NULL)
        put("stalkerEpg", p.stalkerEpg)
        put("groupChannelOrder", JSONObject(p.groupChannelOrder as Map<*, *>))
        put("hiddenGroups", JSONArray(p.hiddenGroups.toList()))
        put("logoPreference", p.logoPreference.name)
    }

    fun playlistFromJson(o: JSONObject): Playlist = Playlist(
        id = o.getString("id"),
        name = o.optString("name"),
        url = o.optString("url"),
        isLocal = o.optBoolean("isLocal", false),
        epgUrl = o.optNullableString("epgUrl"),
        userAgent = o.optNullableString("userAgent"),
        referrer = o.optNullableString("referrer"),
        channelCount = o.optInt("channelCount", 0),
        createdAt = o.optLong("createdAt", 0L),
        updatedAt = o.optLong("updatedAt", 0L),
        groupOrder = o.optString("groupOrder")
            .toPlaylistOrder(PlaylistOrder.ALPHABETICAL),
        channelOrder = o.optString("channelOrder")
            .toPlaylistOrder(PlaylistOrder.AS_PLAYLIST),
        passwordSalt = o.optNullableString("passwordSalt"),
        passwordHash = o.optNullableString("passwordHash"),
        kind = o.optString("kind").toPlaylistKind(PlaylistKind.M3U),
        xtreamServer = o.optNullableString("xtreamServer"),
        xtreamUsername = o.optNullableString("xtreamUsername"),
        xtreamPassword = o.optNullableString("xtreamPassword"),
        stalkerServer = o.optNullableString("stalkerServer"),
        stalkerMac = o.optNullableString("stalkerMac"),
        stalkerUsername = o.optNullableString("stalkerUsername"),
        stalkerPassword = o.optNullableString("stalkerPassword"),
        stalkerDeviceId = o.optNullableString("stalkerDeviceId"),
        stalkerDeviceId2 = o.optNullableString("stalkerDeviceId2"),
        stalkerSerial = o.optNullableString("stalkerSerial"),
        stalkerEpg = o.optBoolean("stalkerEpg", true),
        groupChannelOrder = o.optJSONObject("groupChannelOrder").toStringMap(),
        hiddenGroups = o.optJSONArray("hiddenGroups").toStringSet(),
        logoPreference = o.optString("logoPreference")
            .toLogoPreference(LogoPreference.PLAYLIST),
    )

    /** Unknown or missing names fall back to the playlist defaults; old files stay readable. */
    private fun String.toPlaylistOrder(fallback: PlaylistOrder): PlaylistOrder =
        PlaylistOrder.entries.firstOrNull { it.name == this } ?: fallback

    private fun String.toPlaylistOrder(fallback: PlaylistLibraryOrder): PlaylistLibraryOrder =
        PlaylistLibraryOrder.entries.firstOrNull { it.name == this } ?: fallback

    private fun String.toPlaylistKind(fallback: PlaylistKind): PlaylistKind =
        PlaylistKind.entries.firstOrNull { it.name == this } ?: fallback

    private fun String.toLogoPreference(fallback: LogoPreference): LogoPreference =
        LogoPreference.entries.firstOrNull { it.name == this } ?: fallback

    fun playlistLibraryOrderToJson(
        mode: PlaylistLibraryOrder,
        manualOrder: List<String>,
    ): JSONObject = JSONObject().apply {
        put("mode", mode.name)
        put("manualOrder", JSONArray(manualOrder))
    }

    fun playlistLibraryOrderFromJson(o: JSONObject): Pair<PlaylistLibraryOrder, List<String>> {
        val mode = o.optString("mode").toPlaylistOrder(PlaylistLibraryOrder.ALPHABETICAL)
        val array = o.optJSONArray("manualOrder")
        val ids = ArrayList<String>()
        if (array != null) {
            for (i in 0 until array.length()) {
                val id = array.optString(i, "")
                if (id.isNotBlank()) ids.add(id)
            }
        }
        return mode to ids
    }

    fun channelToJson(c: Channel): JSONObject = JSONObject().apply {
        put("id", c.id)
        put("playlistId", c.playlistId)
        put("name", c.name)
        put("url", c.url)
        put("logoUrl", c.logoUrl ?: JSONObject.NULL)
        put("groupTitle", c.groupTitle ?: JSONObject.NULL)
        put("tvgId", c.tvgId ?: JSONObject.NULL)
        put("tvgName", c.tvgName ?: JSONObject.NULL)
        put("channelNumber", c.channelNumber)
        put("favorite", c.favorite)
        put("headers", JSONObject(c.headers as Map<*, *>))
        put("manifestHeaders", JSONObject(c.manifestHeaders as Map<*, *>))
        put("streamHeaders", JSONObject(c.streamHeaders as Map<*, *>))
        put("licenseHeaders", JSONObject(c.licenseHeaders as Map<*, *>))
        put("manifestType", c.manifestType ?: JSONObject.NULL)
        put("licenseType", c.licenseType ?: JSONObject.NULL)
        put("licenseKey", c.licenseKey ?: JSONObject.NULL)
        put("licenseUrl", c.licenseUrl ?: JSONObject.NULL)
        put("epgOverride", c.epgOverride ?: JSONObject.NULL)
    }

    fun channelFromJson(o: JSONObject): Channel = Channel(
        id = o.getString("id"),
        playlistId = o.optString("playlistId"),
        name = o.optString("name"),
        url = o.optString("url"),
        logoUrl = o.optNullableString("logoUrl"),
        groupTitle = o.optNullableString("groupTitle"),
        tvgId = o.optNullableString("tvgId"),
        tvgName = o.optNullableString("tvgName"),
        channelNumber = o.optInt("channelNumber", 0),
        favorite = o.optBoolean("favorite", false),
        headers = o.optJSONObject("headers").toStringMap(),
        manifestHeaders = o.optJSONObject("manifestHeaders").toStringMap(),
        streamHeaders = o.optJSONObject("streamHeaders").toStringMap(),
        licenseHeaders = o.optJSONObject("licenseHeaders").toStringMap(),
        manifestType = o.optNullableString("manifestType"),
        licenseType = o.optNullableString("licenseType"),
        licenseKey = o.optNullableString("licenseKey"),
        licenseUrl = o.optNullableString("licenseUrl"),
        epgOverride = o.optNullableString("epgOverride"),
    )

    fun epgToJson(e: EpgSource): JSONObject = JSONObject().apply {
        put("id", e.id)
        put("name", e.name)
        put("url", e.url)
        put("playlistIds", JSONArray(e.playlistIds))
        put("isLocal", e.isLocal)
        put("lastRefresh", e.lastRefresh)
        put("lastAttempt", e.lastAttempt)
        put("programCount", e.programCount)
        put("lastError", e.lastError ?: JSONObject.NULL)
        put("kind", e.kind.name)
    }

    fun epgFromJson(o: JSONObject): EpgSource = EpgSource(
        id = o.getString("id"),
        name = o.optString("name"),
        url = o.optString("url"),
        playlistIds = o.optPlaylistIds(),
        isLocal = o.optBoolean("isLocal", false),
        lastRefresh = o.optLong("lastRefresh", 0L),
        lastAttempt = o.optLong("lastAttempt", 0L),
        programCount = o.optInt("programCount", 0),
        lastError = o.optNullableString("lastError"),
        kind = EpgKind.entries.firstOrNull { it.name == o.optString("kind") } ?: EpgKind.XMLTV,
    )

    fun programToJson(p: Program): JSONObject = JSONObject().apply {
        put("channelId", p.channelId)
        put("epgSourceId", p.epgSourceId)
        put("title", p.title)
        put("description", p.description ?: JSONObject.NULL)
        put("category", p.category ?: JSONObject.NULL)
        put("start", p.start)
        put("stop", p.stop)
        put("icon", p.icon ?: JSONObject.NULL)
    }

    fun programFromJson(o: JSONObject): Program = Program(
        channelId = o.getString("channelId"),
        epgSourceId = o.optString("epgSourceId"),
        title = o.optString("title"),
        description = o.optNullableString("description"),
        category = o.optNullableString("category"),
        start = o.optLong("start", 0L),
        stop = o.optLong("stop", 0L),
        icon = o.optNullableString("icon"),
    )

    fun playlistsToJson(list: List<Playlist>): JSONArray =
        JSONArray().apply { list.forEach { put(playlistToJson(it)) } }

    fun playlistsFromJson(a: JSONArray): List<Playlist> =
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::playlistFromJson) }

    fun channelsToJson(list: List<Channel>): JSONArray =
        JSONArray().apply { list.forEach { put(channelToJson(it)) } }

    fun channelsFromJson(a: JSONArray): List<Channel> =
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::channelFromJson) }

    fun epgsToJson(list: List<EpgSource>): JSONArray =
        JSONArray().apply { list.forEach { put(epgToJson(it)) } }

    fun epgsFromJson(a: JSONArray): List<EpgSource> =
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::epgFromJson) }

    fun programsToJson(list: List<Program>): JSONArray =
        JSONArray().apply { list.forEach { put(programToJson(it)) } }

    fun programsFromJson(a: JSONArray): List<Program> =
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::programFromJson) }

    fun recordingToJson(r: RecordingTask): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("playlistId", r.playlistId)
        put("channel", channelToJson(r.channel))
        put("title", r.title)
        put("programTitle", r.programTitle ?: JSONObject.NULL)
        put("programStartAt", r.programStartAt ?: JSONObject.NULL)
        put("startAt", r.startAt)
        put("stopAt", r.stopAt)
        put("createdAt", r.createdAt)
        put("status", r.status.name)
        put("fileName", r.fileName ?: JSONObject.NULL)
        put("fileUri", r.fileUri ?: JSONObject.NULL)
        put("bytesWritten", r.bytesWritten)
        put("error", r.error ?: JSONObject.NULL)
        put("completedAt", r.completedAt)
    }

    fun recordingFromJson(o: JSONObject): RecordingTask? {
        val channel = o.optJSONObject("channel")?.let { channelJson ->
            runCatching { channelFromJson(channelJson) }.getOrNull()
        } ?: return null
        return RecordingTask(
            id = o.optString("id"),
            playlistId = o.optString("playlistId"),
            channel = channel,
            title = o.optString("title"),
            programTitle = o.optNullableString("programTitle"),
            programStartAt = if (o.has("programStartAt") && !o.isNull("programStartAt")) o.optLong("programStartAt") else null,
            startAt = o.optLong("startAt", 0L),
            stopAt = o.optLong("stopAt", 0L),
            createdAt = o.optLong("createdAt", 0L),
            status = RecordingStatus.entries.firstOrNull { it.name == o.optString("status") }
                ?: RecordingStatus.SCHEDULED,
            fileName = o.optNullableString("fileName"),
            fileUri = o.optNullableString("fileUri"),
            bytesWritten = o.optLong("bytesWritten", 0L),
            error = o.optNullableString("error"),
            completedAt = o.optLong("completedAt", 0L),
        )
    }

    fun recordingsToJson(list: List<RecordingTask>): JSONArray =
        JSONArray().apply { list.forEach { put(recordingToJson(it)) } }

    fun recordingsFromJson(a: JSONArray): List<RecordingTask> =
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::recordingFromJson) }

    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val v = optString(key, "")
        return if (v.isEmpty()) null else v
    }

    /** `playlistIds` is the current shape; `playlistId` is the single-playlist shape from v1. */
    private fun JSONObject.optPlaylistIds(): List<String> {
        val array = optJSONArray("playlistIds")
        if (array != null) {
            val out = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                val id = array.optString(i, "")
                if (id.isNotBlank()) out.add(id)
            }
            if (out.isNotEmpty()) return out
        }
        val legacy = optNullableString("playlistId")
        return if (legacy != null) listOf(legacy) else emptyList()
    }

    private fun JSONObject?.toStringMap(): Map<String, String> {
        if (this == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        keys().forEach { k -> out[k] = optString(k) }
        return out
    }

    private fun JSONArray?.toStringSet(): Set<String> {
        if (this == null) return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until length()) {
            val value = optString(i, "")
            if (value.isNotEmpty()) out.add(value)
        }
        return out
    }
}
