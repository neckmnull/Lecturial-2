package com.rassvet.lecturial.data.navigator

import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cryptographic and security tests for [NavigatorPack.decrypt].
 *
 * Exercises AES-256-GCM round-trips, bit-level tamper resistance across nonce/ciphertext/tag,
 * AAD binding, key separation, truncated blobs, malformed Base64 keys, and AES key-length
 * downgrade prevention without requiring Android runtime APIs.
 */
class NavigatorPackSecurityTest {
    private val aad = "lecturial-navi-pack-v1".toByteArray(Charsets.UTF_8)

    // Deterministic 32-byte key whose Base64 encoding exercises '+', '/', and '='.
    private val validKeyBytes: ByteArray = ByteArray(32) { i ->
        when (i) {
            0 -> 0xFB.toByte()
            1 -> 0xEF.toByte()
            2 -> 0xFF.toByte()
            else -> ((i * 37 + 13) and 0xFF).toByte()
        }
    }

    private val validKeyBase64: String = Base64.getEncoder().encodeToString(validKeyBytes)

    private val defaultNonce: ByteArray = ByteArray(12) { i -> (0xA0 + i).toByte() }

    private fun encrypt(
        plaintext: ByteArray,
        keyBytes: ByteArray = validKeyBytes,
        nonce: ByteArray = defaultNonce,
        associatedData: ByteArray? = aad,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
        if (associatedData != null) {
            cipher.updateAAD(associatedData)
        }
        return nonce + cipher.doFinal(plaintext)
    }

    private fun ByteArray.flipBit(index: Int, mask: Int = 0x01): ByteArray =
        copyOf().also { it[index] = (it[index].toInt() xor mask).toByte() }

    private fun buildZipLikePayload(minBytes: Int): ByteArray {
        val rawGrid = ByteArray(minBytes)
        Random(0x5EED1234L).nextBytes(rawGrid)
        val out = ByteArrayOutputStream(minBytes + 1024)
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("radio/wifi.json"))
            zip.write("""{"floors":[1,2,3],"version":1}""".toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("map/grid.u16"))
            zip.write(rawGrid)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    // --- Round-trip encryption / decryption ---

    @Test
    fun roundTripEmptyPayloadDecryptsToEmptyByteArray() {
        val plaintext = ByteArray(0)
        val blob = encrypt(plaintext)

        assertEquals(12 + 16, blob.size)
        assertArrayEquals(plaintext, NavigatorPack.decrypt(blob, validKeyBase64))
    }

    @Test
    fun roundTripSmallPayloadDecryptsIdenticallyWithoutMutatingBlob() {
        val plaintext = "Карта корпуса Сириус\u0000\u0001\u00FF".toByteArray(Charsets.UTF_8)
        val blob = encrypt(plaintext)
        val snapshot = blob.copyOf()

        val decrypted = NavigatorPack.decrypt(blob, validKeyBase64)

        assertArrayEquals(plaintext, decrypted)
        assertArrayEquals(snapshot, blob)
    }

    @Test
    fun roundTrip256KbZipLikePayloadDecryptsIdentically() {
        val payload = buildZipLikePayload(256 * 1024)
        assertTrue("Expected payload >= 256 KB, got ${payload.size}", payload.size >= 256 * 1024)
        assertArrayEquals(
            byteArrayOf(0x50, 0x4B, 0x03, 0x04),
            payload.copyOf(4),
        )

        val blob = encrypt(payload)
        val decrypted = NavigatorPack.decrypt(blob, validKeyBase64)

        assertArrayEquals(payload, decrypted)
    }

    @Test
    fun roundTripKeyWithLeadingAndTrailingWhitespaceAndNewlinesSucceeds() {
        val plaintext = "whitespace-trimmed-key-check".toByteArray(Charsets.UTF_8)
        val blob = encrypt(plaintext)
        val wrappedKeys = listOf(
            "  $validKeyBase64  ",
            "\n$validKeyBase64\n",
            "\r\n\t  $validKeyBase64  \t\r\n",
        )

        for (wrappedKey in wrappedKeys) {
            assertArrayEquals(plaintext, NavigatorPack.decrypt(blob, wrappedKey))
        }
    }

    @Test
    fun roundTripDistinctNoncesProduceDistinctBlobsAndBothDecrypt() {
        val plaintext = "same-plaintext-different-nonces".toByteArray(Charsets.UTF_8)
        val nonceA = ByteArray(12) { i -> (i + 1).toByte() }
        val nonceB = ByteArray(12) { i -> (i + 101).toByte() }

        val blobA = encrypt(plaintext, nonce = nonceA)
        val blobB = encrypt(plaintext, nonce = nonceB)

        assertFalse(blobA.contentEquals(blobB))
        assertArrayEquals(plaintext, NavigatorPack.decrypt(blobA, validKeyBase64))
        assertArrayEquals(plaintext, NavigatorPack.decrypt(blobB, validKeyBase64))
    }

    // --- Tamper resistance ---

    @Test
    fun tamperedNonceByte0ThrowsGeneralSecurityException() {
        val blob = encrypt("nonce-tamper-byte-0".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob.flipBit(0, 0x01), validKeyBase64)
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob.flipBit(0, 0x80), validKeyBase64)
        }
    }

    @Test
    fun tamperedNonceByte6ThrowsGeneralSecurityException() {
        val blob = encrypt("nonce-tamper-byte-6".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob.flipBit(6, 0x01), validKeyBase64)
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob.flipBit(6, 0x40), validKeyBase64)
        }
    }

    @Test
    fun tamperedNonceByte11ThrowsGeneralSecurityException() {
        val blob = encrypt("nonce-tamper-byte-11".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob.flipBit(11, 0x01), validKeyBase64)
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob.flipBit(11, 0x80), validKeyBase64)
        }
    }

    @Test
    fun tamperedCiphertextBodyThrowsGeneralSecurityException() {
        val plaintext = ByteArray(64) { i -> (i * 3).toByte() }
        val blob = encrypt(plaintext)
        val firstCiphertextByte = 12
        val middleCiphertextByte = 12 + plaintext.size / 2
        val lastCiphertextByte = blob.size - 17

        for (index in listOf(firstCiphertextByte, middleCiphertextByte, lastCiphertextByte)) {
            assertThrows(
                "Expected GeneralSecurityException when flipping ciphertext byte $index",
                GeneralSecurityException::class.java,
            ) {
                NavigatorPack.decrypt(blob.flipBit(index, 0x01), validKeyBase64)
            }
        }
    }

    @Test
    fun tamperedAuthTagFirstAndLastBytesThrowGeneralSecurityException() {
        val nonEmptyBlob = encrypt("authenticated-tag-check".toByteArray(Charsets.UTF_8))
        val emptyPayloadBlob = encrypt(ByteArray(0))

        for (blob in listOf(nonEmptyBlob, emptyPayloadBlob)) {
            val firstTagByte = blob.size - 16
            val lastTagByte = blob.size - 1
            assertThrows(GeneralSecurityException::class.java) {
                NavigatorPack.decrypt(blob.flipBit(firstTagByte, 0x01), validKeyBase64)
            }
            assertThrows(GeneralSecurityException::class.java) {
                NavigatorPack.decrypt(blob.flipBit(lastTagByte, 0x80), validKeyBase64)
            }
        }
    }

    @Test
    fun appendedOrDroppedByteInValidBlobThrowsGeneralSecurityException() {
        val blob = encrypt("exact-length-authenticated".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob + byteArrayOf(0x00), validKeyBase64)
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob.copyOf(blob.size - 1), validKeyBase64)
        }
    }

    // --- AAD mismatch ---

    @Test
    fun wrongAadVersionThrowsGeneralSecurityException() {
        val wrongVersionBlob = encrypt(
            plaintext = "aad-version-check".toByteArray(Charsets.UTF_8),
            associatedData = "lecturial-navi-pack-v2".toByteArray(Charsets.UTF_8),
        )
        val trailingSpaceAadBlob = encrypt(
            plaintext = "aad-trailing-space".toByteArray(Charsets.UTF_8),
            associatedData = "lecturial-navi-pack-v1 ".toByteArray(Charsets.UTF_8),
        )

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(wrongVersionBlob, validKeyBase64)
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(trailingSpaceAadBlob, validKeyBase64)
        }
    }

    @Test
    fun emptyAadThrowsGeneralSecurityException() {
        val blob = encrypt(
            plaintext = "empty-aad-check".toByteArray(Charsets.UTF_8),
            associatedData = ByteArray(0),
        )

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob, validKeyBase64)
        }
    }

    @Test
    fun noAadThrowsGeneralSecurityException() {
        val blob = encrypt(
            plaintext = "no-aad-check".toByteArray(Charsets.UTF_8),
            associatedData = null,
        )

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob, validKeyBase64)
        }
    }

    // --- Wrong key ---

    @Test
    fun wrong32ByteKeyThrowsGeneralSecurityException() {
        val blob = encrypt("key-separation-check".toByteArray(Charsets.UTF_8))
        val distinctKey = Base64.getEncoder().encodeToString(ByteArray(32) { i -> (0x55 xor i).toByte() })
        val oneBitOffFirstByte = Base64.getEncoder().encodeToString(validKeyBytes.flipBit(0, 0x01))
        val oneBitOffLastByte = Base64.getEncoder().encodeToString(validKeyBytes.flipBit(31, 0x80))

        for (wrongKey in listOf(distinctKey, oneBitOffFirstByte, oneBitOffLastByte)) {
            assertThrows(GeneralSecurityException::class.java) {
                NavigatorPack.decrypt(blob, wrongKey)
            }
        }
    }

    // --- Truncated / malformed blobs (empirical characterization of v1.15.2 untouched engine) ---

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 passes ByteArray(0)
    // directly to GCMParameterSpec(128, blob, 0, 12), throwing IllegalArgumentException
    // ("Invalid buffer arguments") which bypasses NavigatorPack.load()'s GeneralSecurityException catch (L89).
    @Test
    fun emptyBlobThrowsGeneralSecurityException() {
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(ByteArray(0), validKeyBase64)
        }
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 passes a 1-byte blob
    // directly to GCMParameterSpec(128, blob, 0, 12), throwing IllegalArgumentException
    // ("Invalid buffer arguments") which bypasses NavigatorPack.load()'s GeneralSecurityException catch (L89).
    @Test
    fun truncatedNonce1ByteThrowsGeneralSecurityException() {
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(ByteArray(1), validKeyBase64)
        }
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 passes an 11-byte blob
    // directly to GCMParameterSpec(128, blob, 0, 12), throwing IllegalArgumentException
    // ("Invalid buffer arguments") which bypasses NavigatorPack.load()'s GeneralSecurityException catch (L89).
    @Test
    fun truncatedNonce11BytesThrowsGeneralSecurityException() {
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(ByteArray(11), validKeyBase64)
        }
    }

    @Test
    fun nonceOnly12BytesThrowsGeneralSecurityException() {
        val validBlob = encrypt("nonce-only-truncation".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(ByteArray(12), validKeyBase64)
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(validBlob.copyOf(12), validKeyBase64)
        }
    }

    @Test
    fun incompleteTag27BytesThrowsGeneralSecurityException() {
        val emptyPayloadBlob = encrypt(ByteArray(0))
        assertEquals(28, emptyPayloadBlob.size)

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(ByteArray(27), validKeyBase64)
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(emptyPayloadBlob.copyOf(27), validKeyBase64)
        }
    }

    // --- Invalid Base64 keys & wrong AES key lengths (empirical characterization of v1.15.2 untouched engine) ---

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 calls Base64.getDecoder().decode(...)
    // without catching IllegalArgumentException, bypassing NavigatorPack.load()'s GeneralSecurityException catch (L89).
    @Test
    fun invalidBase64KeyThrowsGeneralSecurityException() {
        val blob = encrypt("invalid-base64-key".toByteArray(Charsets.UTF_8))
        val malformedKeys = listOf(
            "not-valid-base64!!!",
            "A",
            "====",
            "_".repeat(43) + "=",
            "-".repeat(43) + "=",
        )

        for (badKey in malformedKeys) {
            assertThrows(
                "Expected GeneralSecurityException for malformed Base64 key '$badKey'",
                GeneralSecurityException::class.java,
            ) {
                NavigatorPack.decrypt(blob, badKey)
            }
        }
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 decodes "" / whitespace-only key
    // to ByteArray(0) and passes it to SecretKeySpec(..., "AES"), throwing IllegalArgumentException("Empty key")
    // which bypasses NavigatorPack.load()'s GeneralSecurityException catch (L89).
    @Test
    fun emptyAndWhitespaceOnlyKeyThrowsGeneralSecurityException() {
        val blob = encrypt("empty-key-string".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob, "")
        }
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob, "   \t\r\n   ")
        }
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 passes a 0-byte decoded key
    // to SecretKeySpec(..., "AES"), throwing IllegalArgumentException("Empty key")
    // which bypasses NavigatorPack.load()'s GeneralSecurityException catch (L89).
    @Test
    fun zeroByteKeyThrowsGeneralSecurityException() {
        val blob = encrypt("zero-byte-key".toByteArray(Charsets.UTF_8))
        val zeroByteKeyBase64 = Base64.getEncoder().encodeToString(ByteArray(0))

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob, zeroByteKeyBase64)
        }
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 does not enforce a 32-byte
    // AES-256 key length; a 16-byte AES-128 key silently decrypts a matching AES-128-GCM blob
    // instead of throwing GeneralSecurityException (mismatched AES-256 blobs still fail GCM tag verification).
    @Test
    fun aes128KeyIsRefused() {
        val plaintext128 = "aes-128-downgrade-payload".toByteArray(Charsets.UTF_8)
        val key16Bytes = ByteArray(16) { i -> (i + 1).toByte() }
        val key16Base64 = Base64.getEncoder().encodeToString(key16Bytes)
        val blobEncryptedWithAes128 = encrypt(
            plaintext = plaintext128,
            keyBytes = key16Bytes,
        )
        val blobEncryptedWithAes256 = encrypt("aes-256-payload".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) { NavigatorPack.decrypt(blobEncryptedWithAes128, key16Base64) }  // AES-256 only
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blobEncryptedWithAes256, key16Base64)
        }
    }

    // EMPIRICAL FINDING (v1.15.2 untouched engine): NavigatorPack.kt:156 does not enforce a 32-byte
    // AES-256 key length; a 24-byte AES-192 key silently decrypts a matching AES-192-GCM blob
    // instead of throwing GeneralSecurityException (mismatched AES-256 blobs still fail GCM tag verification).
    @Test
    fun aes192KeyIsRefused() {
        val plaintext192 = "aes-192-downgrade-payload".toByteArray(Charsets.UTF_8)
        val key24Bytes = ByteArray(24) { i -> (i + 1).toByte() }
        val key24Base64 = Base64.getEncoder().encodeToString(key24Bytes)
        val blobEncryptedWithAes192 = encrypt(
            plaintext = plaintext192,
            keyBytes = key24Bytes,
        )
        val blobEncryptedWithAes256 = encrypt("aes-256-payload".toByteArray(Charsets.UTF_8))

        assertThrows(GeneralSecurityException::class.java) { NavigatorPack.decrypt(blobEncryptedWithAes192, key24Base64) }  // AES-256 only
        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blobEncryptedWithAes256, key24Base64)
        }
    }

    @Test
    fun invalidAesKeyLength31BytesThrowsGeneralSecurityException() {
        val blob = encrypt("key-len-31".toByteArray(Charsets.UTF_8))
        val key31Base64 = Base64.getEncoder().encodeToString(ByteArray(31) { it.toByte() })

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob, key31Base64)
        }
    }

    @Test
    fun invalidAesKeyLength33BytesThrowsGeneralSecurityException() {
        val blob = encrypt("key-len-33".toByteArray(Charsets.UTF_8))
        val key33Base64 = Base64.getEncoder().encodeToString(ByteArray(33) { it.toByte() })

        assertThrows(GeneralSecurityException::class.java) {
            NavigatorPack.decrypt(blob, key33Base64)
        }
    }
}
