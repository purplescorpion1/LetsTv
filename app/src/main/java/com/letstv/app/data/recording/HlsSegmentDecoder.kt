package com.letstv.app.data.recording

import com.letstv.app.data.cast.CencDecryptor
import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.ClearKeys
import com.letstv.app.data.player.SampleAesKeyMaterial
import com.letstv.app.data.player.SampleAesKeys
import com.letstv.app.data.player.SampleAesSession
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Downloads and decrypts HLS segments for the recorder, covering the encryption shapes Media3 can
 * play:
 *  - `AES-128` full-segment encryption (key URI, `IV=` or media-sequence IV, PKCS#7 padding);
 *  - Apple `SAMPLE-AES` MPEG-TS / packed ADTS with static/FairPlay-keyform or identity keys;
 *  - fMP4 (`#EXT-X-MAP`) with Common Encryption (`cbcs`/`cenc`), using ClearKey material from the
 *    channel or a resolved SAMPLE-AES key against the init's `tenc` KID and sample boxes.
 *
 * Download failures return null so callers can retry or skip one segment; key/decryption problems
 * throw because they affect every following segment.
 */
internal class HlsSegmentDecoder(
    private val http: RecordingHttp,
    private val material: SampleAesKeyMaterial?,
    private val segmentHeaders: Map<String, String>,
    private val licenseUrl: String? = null,
    private val licenseKey: String? = null,
    private val licenseHeaders: Map<String, String> = emptyMap(),
) {

    data class Decoded(val bytes: ByteArray, val init: Fmp4Init? = null)

    class Fmp4Init(val clearInit: ByteArray, val protection: CencDecryptor.Protection?)

    private class ActiveKey(val key: ByteArray, val kid: ByteArray?, val fixedIv: ByteArray?)

    private val lock = Any()
    private val keyCache = HashMap<String, ByteArray>()
    private val initCache = HashMap<String, Fmp4Init>()

    /** Downloads and decrypts one segment; null means the segment download failed transiently. */
    fun decode(seg: HlsSegment): Decoded? {
        val raw = downloadSegment(seg) ?: return null
        return decodeBytes(seg, raw)
    }

    fun decodeBytes(seg: HlsSegment, raw: ByteArray): Decoded {
        if (seg.mapUrl != null) {
            val init = fmp4Init(seg.mapUrl, seg.key)
            val bytes = if (init.protection != null) {
                CencDecryptor.decryptSegment(raw, init.protection) ?: raw
            } else {
                raw
            }
            return Decoded(bytes, init)
        }
        return Decoded(decryptStream(seg, raw))
    }

    private fun downloadSegment(seg: HlsSegment): ByteArray? {
        repeat(2) { attempt ->
            http.get(seg.url, segmentHeaders, MAX_SEGMENT_BYTES, seg.byteRange)?.let { return it.bytes }
            if (attempt == 0) Thread.sleep(250)
        }
        return null
    }

    private fun decryptStream(seg: HlsSegment, raw: ByteArray): ByteArray {
        val spec = seg.key ?: return raw
        return when (spec.method.trim().uppercase()) {
            "", "NONE" -> raw
            "AES-128" -> {
                val key = aes128Key(spec.uri) ?: throw IOException("HLS AES-128 key could not be loaded.")
                val iv = SampleAesKeys.parseIv(spec.ivHex) ?: SampleAesKeys.sequenceIv(seg.sequence)
                decryptAes128(raw, key, iv)
            }
            "SAMPLE-AES" -> {
                val active = resolveSampleKey(spec)
                val iv = active.fixedIv ?: SampleAesKeys.sequenceIv(seg.sequence)
                SampleAesSession.decryptSegment(raw, active.key, iv)
            }
            "SAMPLE-AES-CTR", "SAMPLE-AES-CENC" -> {
                throw IOException("CENC/CTR HLS requires an fMP4 initialization segment (#EXT-X-MAP).")
            }
            else -> throw IOException("HLS encryption ${spec.method} can't be recorded.")
        }
    }

    private fun resolveSampleKey(spec: HlsKeySpec): ActiveKey {
        val keyFormat = spec.keyFormat
        val uri = spec.uri?.trim().orEmpty()
        val fairPlay = SampleAesKeys.isFairPlayKeyFormat(keyFormat, uri)
        val format = keyFormat?.lowercase().orEmpty()
        val drmFormat = format.contains("e2719d58") || format.contains("clearkey") ||
            format.contains("edef8ba9") || format.contains("widevine") ||
            format.contains("9a04f079") || format.contains("playready")
        val key: ByteArray
        val kid: ByteArray?
        if (!fairPlay && !drmFormat && uri.isNotEmpty() && !uri.startsWith("skd:", ignoreCase = true)) {
            key = identityKey(uri)
            kid = null
        } else {
            val resolved = material?.resolveKey(spec.uri)
                ?: throw IOException("No SAMPLE-AES key matches the stream's key id.")
            key = resolved.key
            kid = resolved.kid
        }
        if (key.size != 16) throw IOException("HLS key is not 16 bytes.")
        return ActiveKey(
            key = key,
            kid = kid,
            fixedIv = SampleAesKeys.parseIv(spec.ivHex) ?: material?.kiv,
        )
    }

    private fun identityKey(uri: String): ByteArray {
        if (uri.startsWith("data:", ignoreCase = true)) {
            return SampleAesKeys.decodeDataUri(uri)?.let(SampleAesSession::normalizeKeyBytes)
                ?: throw IOException("HLS identity key is invalid.")
        }
        synchronized(lock) { keyCache[uri] }?.let { return it }
        val fetched = http.get(uri, segmentHeaders, MAX_KEY_BYTES)?.bytes
            ?: throw IOException("HLS key file could not be downloaded.")
        val normalized = SampleAesSession.normalizeKeyBytes(fetched)
            ?: throw IOException("HLS key file is not a 16-byte key.")
        synchronized(lock) { keyCache[uri] = normalized }
        return normalized
    }

    private fun aes128Key(uri: String?): ByteArray? {
        val target = uri?.trim().orEmpty()
        if (target.isEmpty()) return null
        synchronized(lock) { keyCache["aes128|$target"] }?.let { return it }
        val raw = when {
            target.startsWith("data:", ignoreCase = true) -> SampleAesKeys.decodeDataUri(target)
            else -> http.get(target, segmentHeaders, MAX_KEY_BYTES)?.bytes
        } ?: return null
        val key = normalizeAes128Key(raw) ?: return null
        synchronized(lock) { keyCache["aes128|$target"] = key }
        return key
    }

    private fun normalizeAes128Key(raw: ByteArray): ByteArray? {
        if (raw.size == 16) return raw
        val hex = String(raw, Charsets.US_ASCII).trim()
        if (hex.length == 32) {
            ClearKeys.hexToBytes(hex)?.takeIf { it.size == 16 }?.let { return it }
        }
        return if (raw.size > 16) raw.copyOfRange(0, 16) else null
    }

    private fun decryptAes128(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray = try {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        cipher.doFinal(data)
    } catch (failure: Exception) {
        throw IOException("HLS AES-128 segment could not be decrypted.", failure)
    }

    private fun fmp4Init(mapUrl: String, keySpec: HlsKeySpec?): Fmp4Init = synchronized(lock) {
        initCache[mapUrl]?.let { return it }
        val raw = http.get(mapUrl, segmentHeaders, MAX_INIT_BYTES)?.bytes
            ?: throw IOException("HLS init segment could not be downloaded.")
        val encrypted = hasEncryptionBoxes(raw)
        val scheme = CencDecryptor.initScheme(raw) ?: CencDecryptor.Scheme.CBCS
        val candidates = ArrayList<ClearKey>()
        material?.keys?.let { candidates.addAll(it) }
        if (keySpec != null && keySpec.method.trim().equals("SAMPLE-AES", ignoreCase = true)) {
            val active = runCatching { resolveSampleKey(keySpec) }.getOrNull()
            if (active != null) {
                val kid = CencDecryptor.defaultKeyId(raw) ?: active.kid ?: ByteArray(16)
                candidates.add(0, ClearKey(kid, active.key))
            }
        }
        var protection = if (candidates.isNotEmpty()) {
            CencDecryptor.protection(raw, candidates, scheme)
        } else {
            null
        }
        if (encrypted && protection == null) {
            val kid = CencDecryptor.defaultKeyId(raw)
            val serverKeys = ClearKeyLicenseClient.fetch(
                http = http,
                licenseUrl = licenseUrl,
                licenseKey = licenseKey,
                segmentHeaders = segmentHeaders,
                licenseHeaders = licenseHeaders,
                kid = kid,
            )
            if (!serverKeys.isNullOrEmpty()) {
                protection = CencDecryptor.protection(raw, serverKeys, scheme)
            }
        }
        if (encrypted && protection == null) {
            throw IOException("Encrypted fMP4 HLS stream needs a matching clear key in license_key or licenseUrl.")
        }
        val clear = if (encrypted) CencDecryptor.decryptInit(raw) ?: raw else raw
        Fmp4Init(clear, protection).also { initCache[mapUrl] = it }
    }

    private fun hasEncryptionBoxes(init: ByteArray): Boolean {
        val text = String(init, Charsets.ISO_8859_1)
        return text.contains("tenc") || text.contains("encv") || text.contains("enca")
    }

    private companion object {
        const val MAX_SEGMENT_BYTES = 64 * 1024 * 1024
        const val MAX_INIT_BYTES = 16 * 1024 * 1024
        const val MAX_KEY_BYTES = 4 * 1024
    }
}
