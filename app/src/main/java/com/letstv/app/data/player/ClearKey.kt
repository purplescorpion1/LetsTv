package com.letstv.app.data.player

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
 * Kodi writes them as `kid:key`, comma separated when a stream uses several keys. KIDs shorter
 * than 16 bytes are left-padded; the Android ClearKey CDM matches on the full 16 byte value.
 */
object ClearKeys {

    /** The pairs in a `license_key` payload, or null when the payload is not a key list. */
    fun parse(raw: String): List<ClearKey>? {
        val body = raw.substringBefore('|').trim()
        if (body.isEmpty()) return null
        if (body.startsWith("http://", true) || body.startsWith("https://", true)) return null
        val pairs = ArrayList<ClearKey>()
        body.split(',').forEach { group ->
            val parts = group.trim().split(':')
            if (parts.size != 2) return null
            val kid = kidBytes(parts[0]) ?: return null
            val key = hexToBytes(parts[1]) ?: return null
            if (key.size != 16) return null
            pairs.add(ClearKey(kid, key))
        }
        return pairs.takeIf { it.isNotEmpty() }
    }

    /** A key id as the full 16 bytes the CDM matches on. */
    fun kidBytes(hex: String): ByteArray? {
        var clean = hex.trim().removePrefix("0x").removePrefix("0X")
        if (clean.isEmpty() || clean.length > 32) return null
        if (clean.length % 2 == 1) clean = "0$clean"
        if (clean.length < 32) clean = "0".repeat(32 - clean.length) + clean
        return hexToBytes(clean)
    }

    /** A hexadecimal string as bytes. */
    fun hexToBytes(value: String): ByteArray? {
        val clean = value.trim().removePrefix("0x").removePrefix("0X")
        if (clean.length % 2 != 0 || clean.isEmpty()) return null
        return runCatching {
            ByteArray(clean.length / 2) { index ->
                clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}
