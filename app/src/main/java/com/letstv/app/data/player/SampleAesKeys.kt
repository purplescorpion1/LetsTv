package com.letstv.app.data.player

import java.util.Base64

/**
 * The static key material an IPTV playlist can carry for Apple SAMPLE-AES.
 *
 * Kodi's `license_key` form is `kid:key`. A 32-byte key value is read the way Unified Streaming
 * defines a FairPlay presentation key: the content key followed by the key IV (`key || iv`). An
 * optional third colon-separated field (`kid:key:iv`) supplies the KIV explicitly — the piece the
 * FairPlay licence response would normally carry and Android has no CDM to request.
 */
internal data class SampleAesKeyMaterial(
    val keys: List<ClearKey>,
    /** Fixed key IV (KIV). When null, segments use the playlist IV or their media sequence. */
    val kiv: ByteArray? = null,
) {
    /** The key for a key tag URI: matched by `skd://` key id, or the single declared key. */
    fun resolveKey(uri: String?): ClearKey? {
        val kid = SampleAesKeys.kidFromUri(uri)
        if (kid != null) {
            return keys.firstOrNull { it.kid.contentEquals(kid) }
        }
        val explicit = SampleAesKeys.kidFromHex(uri)
        if (explicit != null) {
            return keys.firstOrNull { it.kid.contentEquals(explicit) }
        }
        return keys.firstOrNull()
    }
}

/** The SAMPLE-AES `#EXT-X-KEY` fields needed to decide whether the app can open a stream. */
internal data class SampleAesTag(
    val method: String,
    val keyFormat: String?,
    val uri: String?,
    val iv: String?,
    val hasMap: Boolean = false,
)

internal object SampleAesKeys {

    fun isSampleAesMethod(method: String?): Boolean =
        method?.trim()?.uppercase()?.startsWith("SAMPLE-AES") == true

    fun isFairPlayKeyFormat(keyFormat: String?, uri: String?): Boolean {
        val format = keyFormat?.trim()?.lowercase().orEmpty()
        return format.contains("streamingkeydelivery") ||
            format.contains("fairplay") ||
            (format.contains("apple") && format.contains("streaming")) ||
            uri?.trim()?.startsWith("skd:", ignoreCase = true) == true
    }

    /**
     * Reads the static key material out of a channel's `license_key`. Returns null for a licence
     * server URL or when the payload is not a key list.
     */
    fun materialFor(licenseType: String?, licenseKey: String?): SampleAesKeyMaterial? {
        val raw = licenseKey?.trim().orEmpty().substringBefore('|').trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) return null
        val declared = licenseType?.trim()?.lowercase().orEmpty()
        if (declared.isNotEmpty() &&
            !declared.contains("clearkey") &&
            !declared.contains("fairplay") &&
            !declared.contains("sample")
        ) {
            return null
        }
        return parse(raw)
    }

    /** Parses a `kid:key`, `kid:key:iv`, `kid:key||iv` list. */
    fun parse(raw: String): SampleAesKeyMaterial? {
        val body = raw.trim()
        if (body.isEmpty()) return null
        if (body.startsWith("{")) return ClearKeys.parse(body)?.let { SampleAesKeyMaterial(it) }
        val keys = ArrayList<ClearKey>()
        var kiv: ByteArray? = null
        body.split(',', ';').forEach { rawGroup ->
            val group = rawGroup.trim()
            if (group.isEmpty()) return@forEach
            val parts = group.split(':')
            if (parts.size < 2) return@forEach
            val keyBytes = ClearKeys.hexToBytes(parts[1]) ?: return@forEach
            val kid = if (parts[0].isBlank()) ByteArray(16) else ClearKeys.kidBytes(parts[0]) ?: return@forEach
            val key: ByteArray
            val groupKiv: ByteArray?
            when (keyBytes.size) {
                16 -> {
                    key = keyBytes
                    groupKiv = parts.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { parseIv(it) }
                }
                32 -> {
                    key = keyBytes.copyOfRange(0, 16)
                    groupKiv = keyBytes.copyOfRange(16, 32)
                }
                else -> return@forEach
            }
            keys.add(ClearKey(kid, key))
            if (kiv == null && groupKiv != null) kiv = groupKiv
        }
        return if (keys.isEmpty()) null else SampleAesKeyMaterial(keys, kiv)
    }

    /** A 16-byte key IV from a hexadecimal attribute or field, left-padded to 128 bits. */
    fun parseIv(raw: String?): ByteArray? {
        var clean = raw?.trim().orEmpty().trim('"')
        if (clean.startsWith("0x", ignoreCase = true)) clean = clean.substring(2)
        clean = clean.replace("-", "")
        if (clean.isEmpty() || clean.length > 32) return null
        if (clean.length % 2 != 0) clean = "0$clean"
        if (clean.length < 32) clean = "0".repeat(32 - clean.length) + clean
        val bytes = ClearKeys.hexToBytes(clean) ?: return null
        return if (bytes.size == 16) bytes else null
    }

    /** RFC 8216 §5.2: the media sequence number as a 128-bit big-endian integer. */
    fun sequenceIv(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        var value = sequence
        for (index in 15 downTo 8) {
            iv[index] = (value and 0xFF).toByte()
            value = value ushr 8
        }
        return iv
    }

    /** The 16-byte key id an `skd://` URI or KEYID attribute names, when it names one. */
    fun kidFromUri(uri: String?): ByteArray? {
        val value = uri?.trim().orEmpty()
        if (!value.startsWith("skd:", ignoreCase = true)) return null
        var id = value.substringAfter("skd://", "").ifEmpty { value.substringAfter("skd:", "") }
        id = id.substringBefore('?').substringBefore('#')
        val separator = maxOf(id.lastIndexOf('/'), id.lastIndexOf(':'))
        if (separator >= 0) id = id.substring(separator + 1)
        return kidFromHex(id)
    }

    fun kidFromHex(raw: String?): ByteArray? {
        var clean = raw?.trim().orEmpty()
        if (clean.startsWith("0x", ignoreCase = true)) clean = clean.substring(2)
        clean = clean.replace("-", "")
        if (clean.isEmpty() || clean.length > 32) return null
        if (clean.length % 2 != 0) clean = "0$clean"
        if (clean.length < 32) clean = "0".repeat(32 - clean.length) + clean
        val bytes = ClearKeys.hexToBytes(clean) ?: return null
        return if (bytes.size == 16) bytes else null
    }

    /**
     * True when the app can actually decrypt the stream this key tag describes.
     *
     * - FairPlay TS has no IV in the playlist: the FairPlay licence response carries the KIV, so a
     *   static key only opens it when the KIV or an explicit `IV=` attribute is supplied.
     * - FairPlay fMP4 (`#EXT-X-MAP`) is cbcs: its IVs live in the init/sample boxes, so the key
     *   alone is enough.
     * - Identity/other SAMPLE-AES tags can fetch the key from their URI and use the playlist IV or
     *   the media sequence number.
     */
    fun canDecrypt(tag: SampleAesTag, material: SampleAesKeyMaterial?): Boolean {
        if (!tag.method.trim().equals("SAMPLE-AES", ignoreCase = true)) return false
        val fairPlay = isFairPlayKeyFormat(tag.keyFormat, tag.uri)
        val fixedIv = parseIv(tag.iv) ?: material?.kiv
        val uri = tag.uri?.trim().orEmpty()
        if (fairPlay) {
            material?.resolveKey(tag.uri) ?: return false
            return fixedIv != null || tag.hasMap
        }
        if (uri.isNotEmpty() && !uri.startsWith("skd:", ignoreCase = true)) {
            return uri.startsWith("data:", ignoreCase = true) ||
                uri.startsWith("http://", ignoreCase = true) ||
                uri.startsWith("https://", ignoreCase = true) ||
                !uri.contains("://")
        }
        return material?.resolveKey(tag.uri) != null
    }

    /** Decodes a `data:` key URI (base64 or hex payload). */
    fun decodeDataUri(uri: String): ByteArray? {
        val comma = uri.indexOf(',')
        if (comma < 0) return null
        val metadata = uri.substring(0, comma)
        val payload = uri.substring(comma + 1).trim()
        if (metadata.contains(";base64", ignoreCase = true)) {
            return runCatching { Base64.getDecoder().decode(payload) }.getOrNull()
                ?: runCatching { Base64.getUrlDecoder().decode(payload) }.getOrNull()
        }
        return ClearKeys.hexToBytes(payload)
    }
}
