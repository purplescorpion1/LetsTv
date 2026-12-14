package com.letstv.app.data.model

/**
 * A single XMLTV <programme>. Times are epoch millis, already normalised out of the
 * `yyyyMMddHHmmss +ZZZZ` XMLTV format.
 */
data class Program(
    val channelId: String,
    val epgSourceId: String,
    val title: String,
    val description: String? = null,
    val category: String? = null,
    val start: Long,
    val stop: Long,
    val icon: String? = null,
) {
    val durationMinutes: Int get() = ((stop - start) / 60_000L).toInt()
    fun isLiveAt(now: Long): Boolean = start <= now && now < stop
}
