package com.letstv.app.data.remote

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/**
 * Small process-memory cookie store used by playlist and stream requests.
 *
 * Flask applications commonly create a session cookie and then redirect to the actual playlist or
 * media route. OkHttp only forwards that cookie when the client has a [CookieJar]; without one the
 * redirect loses the session and the server can return its login page instead of the playlist.
 * Cookies retain OkHttp's own domain/path rules, so a cookie for one host is never sent to an
 * unrelated host.
 */
internal class InMemoryCookieJar : CookieJar {

    private data class Key(val name: String, val domain: String, val path: String)

    private val cookieStore = LinkedHashMap<Key, Cookie>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val now = System.currentTimeMillis()
        cookieStore.entries.removeAll { it.value.expiresAt <= now }
        cookies.forEach { cookie ->
            cookieStore[Key(cookie.name, cookie.domain, cookie.path)] = cookie
        }
        while (cookieStore.size > MAX_COOKIES) {
            val oldest = cookieStore.entries.minByOrNull { it.value.expiresAt }
            if (oldest == null) break
            cookieStore.remove(oldest.key)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        cookieStore.entries.removeAll { it.value.expiresAt <= now }
        return cookieStore.values.filter { it.matches(url) }
    }

    private companion object {
        const val MAX_COOKIES = 256
    }
}
