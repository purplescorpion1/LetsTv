package com.letstv.app.data.player

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Apple SAMPLE-AES audio decryption, per "MPEG-2 Stream Encryption Format for HTTP Live
 * Streaming": an AAC protected block is one ADTS frame. The ADTS header plus the first 16 bytes
 * after it stay clear, the following whole 16-byte blocks are AES-128-CBC (IV reset per frame),
 * and the frame ends with 0-15 clear bytes. Decryption keeps every byte in place.
 */
internal object SampleAesAdtsDecryptor {

    fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (key.size != 16 || iv.size != 16 || data.isEmpty()) return data
        val out = data.copyOf()
        var changed = false
        var index = skipId3(out, 0)
        while (index + 6 < out.size) {
            if (isAdtsSync(out, index)) {
                val headerLength = if ((out[index + 1].toInt() and 0x01) == 1) 7 else 9
                val frameLength = ((out[index + 3].toInt() and 0x03) shl 11) or
                    ((out[index + 4].toInt() and 0xFF) shl 3) or
                    ((out[index + 5].toInt() and 0xE0) ushr 5)
                if (frameLength >= headerLength + 16 && index + frameLength <= out.size) {
                    val encryptedBytes = ((frameLength - headerLength - 16) / 16) * 16
                    if (encryptedBytes > 0) {
                        val start = index + headerLength + 16
                        decryptCbc(out, start, encryptedBytes, key, iv)?.let { plain ->
                            System.arraycopy(plain, 0, out, start, encryptedBytes)
                            changed = true
                        }
                    }
                    index += frameLength
                    continue
                }
            }
            index++
        }
        return if (changed) out else data
    }

    /** AES-128-CBC without padding; the SAMPLE-AES blocks carry no PKCS#7 padding. */
    internal fun decryptCbc(
        input: ByteArray,
        offset: Int,
        length: Int,
        key: ByteArray,
        iv: ByteArray,
    ): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        cipher.doFinal(input, offset, length)
    } catch (_: Exception) {
        null
    }

    internal fun skipId3(data: ByteArray, from: Int): Int {
        var offset = from
        while (offset + 10 <= data.size &&
            data[offset] == 'I'.code.toByte() &&
            data[offset + 1] == 'D'.code.toByte() &&
            data[offset + 2] == '3'.code.toByte()
        ) {
            val size = ((data[offset + 6].toInt() and 0x7F) shl 21) or
                ((data[offset + 7].toInt() and 0x7F) shl 14) or
                ((data[offset + 8].toInt() and 0x7F) shl 7) or
                (data[offset + 9].toInt() and 0x7F)
            val footer = if ((data[offset + 5].toInt() and 0x10) != 0) 10 else 0
            val next = offset + 10 + size + footer
            if (next <= offset || next > data.size) break
            offset = next
        }
        return offset
    }

    fun isAdtsSync(data: ByteArray, index: Int): Boolean {
        if (index + 1 >= data.size) return false
        return (data[index].toInt() and 0xFF) == 0xFF &&
            (data[index + 1].toInt() and 0xF6) == 0xF0
    }
}
