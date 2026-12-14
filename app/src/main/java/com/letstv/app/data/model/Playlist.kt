package com.letstv.app.data.model

/**
 * A single M3U/M3U8 playlist the operator has added.
 *
 * [url] is either an http(s) URL or a content:// / file:// URI picked through SAF.
 * [epgUrl] is a convenience default; named EPG sources live in [EpgSource].
 */
data class Playlist(
    val id: String,
    val name: String,
    val url: String,
    val isLocal: Boolean = false,
    val epgUrl: String? = null,
    val userAgent: String? = null,
    val referrer: String? = null,
    val channelCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = 0L,
)
