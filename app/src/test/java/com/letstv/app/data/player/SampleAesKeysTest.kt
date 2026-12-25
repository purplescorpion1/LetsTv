package com.letstv.app.data.player

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SampleAesKeysTest {

    private val kid = "df1633821dddfdd5bec9822c1ec0f052"
    private val key = "b6324f76d2bb4dfe63e4272f803274f4"

    @Test
    fun parsesKodiKidKeyPair() {
        val material = SampleAesKeys.materialFor("clearkey", "$kid:$key")
        assertNotNull(material)
        assertEquals(1, material!!.keys.size)
        assertArrayEquals(hex(kid), material.keys[0].kid)
        assertArrayEquals(hex(key), material.keys[0].key)
        assertNull(material.kiv)
    }

    @Test
    fun parsesFairplayPresentationKeyAsKeyThenKiv() {
        val kiv = "00112233445566778899aabbccddeeff"
        val material = SampleAesKeys.materialFor("clearkey", "$kid:$key$kiv")
        assertNotNull(material)
        assertArrayEquals(hex(key), material!!.keys[0].key)
        assertArrayEquals(hex(kiv), material.kiv)
    }

    @Test
    fun parsesThreeFieldKidKeyIv() {
        val kiv = "0102030405060708090a0b0c0d0e0f10"
        val material = SampleAesKeys.materialFor("clearkey", "$kid:$key:$kiv")
        assertNotNull(material)
        assertArrayEquals(hex(key), material!!.keys[0].key)
        assertArrayEquals(hex(kiv), material.kiv)
    }

    @Test
    fun licenceServerUrlYieldsNoStaticMaterial() {
        assertNull(SampleAesKeys.materialFor("clearkey", "https://license.example/clearkey"))
        assertNotNull(SampleAesKeys.materialFor("clearkey", "$kid:$key|Authorization=Bearer x"))
        assertNull(SampleAesKeys.materialFor("widevine", "$kid:$key"))
    }

    @Test
    fun skdUriKeyIdMatchesDeclaredKid() {
        val material = SampleAesKeys.materialFor("clearkey", "$kid:$key")!!
        assertArrayEquals(hex(kid), SampleAesKeys.kidFromUri("skd://df163382-1ddd-fdd5-bec9-822c1ec0f052"))
        assertArrayEquals(hex(kid), SampleAesKeys.kidFromUri("skd://linear/df163382-1ddd-fdd5-bec9-822c1ec0f052?mt=FOUR_K_H"))
        assertNull(SampleAesKeys.kidFromUri("skd://asset-key"))
        assertNotNull(material.resolveKey("skd://df163382-1ddd-fdd5-bec9-822c1ec0f052"))
        // A non-hex asset id still falls back to the single declared key.
        assertNotNull(material.resolveKey("skd://asset-key"))
        // A different key id must not silently use the declared key.
        assertNull(material.resolveKey("skd://00112233445566778899aabbccddeeff"))
    }

    @Test
    fun ivParsingAndSequenceDerivation() {
        assertArrayEquals(
            hex("000102030405060708090a0b0c0d0e0f"),
            SampleAesKeys.parseIv("0x000102030405060708090a0b0c0d0e0f"),
        )
        assertArrayEquals(
            hex("00000000000000000000000000000005"),
            SampleAesKeys.parseIv("0x5"),
        )
        val iv = SampleAesKeys.sequenceIv(0x0102030405060708L)
        assertEquals(16, iv.size)
        assertArrayEquals(hex("00000000000000000102030405060708"), iv)
    }

    @Test
    fun fairPlayTsNeedsKivOrExplicitIv() {
        val material = SampleAesKeys.materialFor("clearkey", "$kid:$key")
        val tag = SampleAesTag(
            method = "SAMPLE-AES",
            keyFormat = "com.apple.streamingkeydelivery",
            uri = "skd://df163382-1ddd-fdd5-bec9-822c1ec0f052",
            iv = null,
        )
        assertFalse(SampleAesKeys.canDecrypt(tag, material))
        assertFalse(SampleAesKeys.canDecrypt(tag, null))

        val withKiv = SampleAesKeyMaterial(material!!.keys, ByteArray(16) { 7 })
        assertTrue(SampleAesKeys.canDecrypt(tag, withKiv))

        val withIv = tag.copy(iv = "0x000102030405060708090a0b0c0d0e0f")
        assertTrue(SampleAesKeys.canDecrypt(withIv, material))
    }

    @Test
    fun fairPlayFmp4WorksFromTheKeyAlone() {
        val material = SampleAesKeys.materialFor("clearkey", "$kid:$key")
        val tag = SampleAesTag(
            method = "SAMPLE-AES",
            keyFormat = "com.apple.streamingkeydelivery",
            uri = "skd://df163382-1ddd-fdd5-bec9-822c1ec0f052",
            iv = null,
            hasMap = true,
        )
        assertTrue(SampleAesKeys.canDecrypt(tag, material))
    }

    @Test
    fun identityKeyUriWorksWithoutStaticKeys() {
        val identity = SampleAesTag(
            method = "SAMPLE-AES",
            keyFormat = "identity",
            uri = "https://keys.example/key.bin",
            iv = "0x000102030405060708090a0b0c0d0e0f",
        )
        assertTrue(SampleAesKeys.canDecrypt(identity, null))

        val dataUri = "data:application/octet-stream;base64," +
            Base64.getEncoder().encodeToString(ByteArray(16) { 3 })
        assertTrue(SampleAesKeys.canDecrypt(identity.copy(uri = dataUri), null))
    }

    @Test
    fun sampleAesCtrIsNotClaimed() {
        val ctr = SampleAesTag(
            method = "SAMPLE-AES-CTR",
            keyFormat = "identity",
            uri = "https://keys.example/key.bin",
            iv = null,
        )
        assertFalse(SampleAesKeys.canDecrypt(ctr, null))
    }

    private fun hex(value: String): ByteArray = ClearKeys.hexToBytes(value)!!
}
