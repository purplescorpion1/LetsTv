package com.letstv.app.data.player

import java.util.Base64
import org.json.JSONObject

/**
 * A ClearKey pair: the key id a stream asks for and the key that opens it.
 */
data class ClearKey(val kid: ByteArray, val key: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is ClearKey && kid.contentEquals(other.kid) && key.contentEquals(other.key)

    override fun hashCode(): Int = 31 * kid.contentHashCode() + key.contentHashCode()
}

/**
 * The ClearKey pairs a playlist declares.
 *
 * Kodi writes them as `kid:key` (comma- or semicolon-separated when a stream uses several keys),
 * or as a ClearKey JWK JSON object `{"keys":[...]}` / hex key map `{"kid":"key"}`. KIDs shorter
 * than 16 bytes are left-padded; the Android ClearKey CDM matches on the full 16 byte value.
 */
object ClearKeys {

    /** The pairs in a `license_key` payload, or null when the payload is not a key list. */
    fun parse(raw: String): List<ClearKey>? {
        val body = raw.substringBefore('|').trim()
        if (body.isEmpty()) return null
        if (body.startsWith("http://", true) || body.startsWith("https://", true)) return null
        if (body.startsWith("{")) return parseJson(body)
        val pairs = ArrayList<ClearKey>()
        body.split(',', ';').forEach { rawGroup ->
            val group = rawGroup.trim()
            if (group.isEmpty()) return@forEach
            val parts = group.split(':')
            if (parts.size != 2) return null
            val kid = kidBytes(parts[0]) ?: return null
            val key = hexToBytes(parts[1]) ?: return null
            if (key.size != 16) return null
            pairs.add(ClearKey(kid, key))
        }
        return pairs.takeIf { it.isNotEmpty() }
    }

    /** Parses a W3C EME ClearKey JWK Set or a `{"kidHex":"keyHex"}` JSON object. */
    fun parseJson(raw: String): List<ClearKey>? = runCatching {
        val json = JSONObject(raw.trim())
        val keysArray = json.optJSONArray("keys")
        val pairs = ArrayList<ClearKey>()
        if (keysArray != null) {
            for (i in 0 until keysArray.length()) {
                val entry = keysArray.optJSONObject(i) ?: continue
                val kty = entry.optString("kty")
                if (kty.isNotEmpty() && !kty.equals("oct", ignoreCase = true)) continue
                val kid = decodeKeyBytes(entry.optString("kid"), isKid = true) ?: continue
                val key = decodeKeyBytes(entry.optString("k"), isKid = false) ?: continue
                if (key.size != 16) continue
                pairs.add(ClearKey(kid, key))
            }
        } else {
            val iter = json.keys()
            while (iter.hasNext()) {
                val k = iter.next()
                val v = json.optString(k)
                if (v.isBlank()) continue
                val kid = decodeKeyBytes(k, isKid = true) ?: continue
                val key = decodeKeyBytes(v, isKid = false) ?: continue
                if (key.size != 16) continue
                pairs.add(ClearKey(kid, key))
            }
        }
        pairs.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun decodeKeyBytes(value: String, isKid: Boolean): ByteArray? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        val hexCandidate = if (isKid) kidBytes(trimmed) else hexToBytes(trimmed)
        if (hexCandidate != null) return hexCandidate
        return runCatching {
            val decoded = Base64.getUrlDecoder().decode(trimmed.trimEnd('='))
            if (decoded.size == 16) decoded
            else if (isKid && decoded.size in 1..15) ByteArray(16 - decoded.size) + decoded
            else null
        }.getOrNull()
    }

    /** A key id as the full 16 bytes the CDM matches on. */
    fun kidBytes(hex: String): ByteArray? {
        var clean = hex.trim().removePrefix("0x").removePrefix("0X").replace("-", "")
        if (clean.isEmpty() || clean.length > 32) return null
        if (clean.length % 2 == 1) clean = "0$clean"
        if (clean.length < 32) clean = "0".repeat(32 - clean.length) + clean
        return hexToBytes(clean)
    }

    /** A hexadecimal string as bytes. */
    fun hexToBytes(value: String): ByteArray? {
        val clean = value.trim().removePrefix("0x").removePrefix("0X").replace("-", "")
        if (clean.length % 2 != 0 || clean.isEmpty()) return null
        return runCatching {
            ByteArray(clean.length / 2) { index ->
                clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}
