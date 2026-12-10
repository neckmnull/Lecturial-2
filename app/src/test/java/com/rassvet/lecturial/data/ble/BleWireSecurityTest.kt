package com.rassvet.lecturial.data.ble

import com.rassvet.lecturial.data.supabase.SignedWeek
import com.rassvet.lecturial.data.supabase.openSignedWeek
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.zip.GZIPOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * Offensive & boundary security tests for [BleWire]: decompression bombs, malformed gzip/JSON
 * envelopes, signature/key-pinning bypasses, BLE fragmentation/reassembly overflows, unsigned
 * 16/32-bit wire integer edges, advertisement integrity, replay resistance, and HMAC domain
 * separation.
 */
class BleWireSecurityTest {
    private val spki =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAExS9rpmNNR4AAz4kaiGS/dHdTZ2sYrpqtrYf3qyMh5zqZgipo2pyLGxyk/OyeUWhkw2wkH5X33wjRZiCRskTMsA=="
    private val signature =
        "J7nHXoX/P7EF+1xPPfiPVPd+lORFfQK2YAQZFtcU5AoI1ODSMo6mBAarxkaDZ+VYJqxtlvPCB2jPTdPtb0NeiQ=="
    private val payload = String(
        Base64.getDecoder().decode(
            "eyJ2IjoxLCJncm91cCI6ItCY0J7Qny3QmNCiLTI2LzEiLCJ3ZWVrU3RhcnQiOiIyMDI2LTEyLTE0IiwiZmV0Y2hlZEF0IjoiMjAyNi0xMi0wOVQxODowMDowMC4wMDBaIiwiZGF0YSI6eyJldmVudHMiOnsiMCI6W3siZGF0ZSI6IjE0LjEyLjIwMjYiLCJkaXNjaXBsaW5lIjoi0JzQsNGC0LXQvNCw0YLQuNC60LAiLCJzdGFydFRpbWUiOiIwOTowMCIsImVuZFRpbWUiOiIxMDoyMCIsImdyb3VwVHlwZSI6InByYWN0aWNlIn1dfX0sIm92ZXJyaWRlcyI6W3siaWQiOiJvMSIsImdyb3VwX25hbWUiOiLQmNCe0J8t0JjQoi0yNi8xIiwiZGF0ZSI6IjIwMjYtMTItMTQiLCJzdGFydF90aW1lIjoiMDk6MDAiLCJhY3Rpb24iOiJjaGFuZ2UiLCJjbGFzc3Jvb20iOiLQmjkifV19",
        ),
        Charsets.UTF_8,
    )
    private val group = "ИОП-ИТ-26/1"
    private val weekStart = LocalDate.of(2026, 12, 14)
    private val week: SignedWeek = openSignedWeek(payload, signature, spki)!!

    private data class SigningKey(val privateKey: PrivateKey, val spkiBase64: String)

    private fun gzipBytes(raw: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(raw) }
    }.toByteArray()

    private fun gzipText(text: String): ByteArray = gzipBytes(text.toByteArray(Charsets.UTF_8))

    private fun gzipZeroBomb(uncompressedBytes: Int): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { gz ->
            val zeros = ByteArray(8192)
            var remaining = uncompressedBytes
            while (remaining > 0) {
                val step = minOf(remaining, zeros.size)
                gz.write(zeros, 0, step)
                remaining -= step
            }
        }
    }.toByteArray()

    private fun u16(value: Int): ByteArray = ByteBuffer.allocate(2).putShort(value.toShort()).array()

    private fun makePart(declaredCount: Int, body: ByteArray): ByteArray = u16(declaredCount) + body

    private fun generateP256Key(): SigningKey {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        return SigningKey(
            privateKey = pair.private,
            spkiBase64 = Base64.getEncoder().encodeToString(pair.public.encoded),
        )
    }

    private fun signDer(privateKey: PrivateKey, message: String): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message.toByteArray(Charsets.UTF_8))
            sign()
        }

    private fun derToRaw(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte()) { "Not a DER SEQUENCE" }
        var pos = 2
        if (der[1].toInt() and 0x80 != 0) {
            pos += der[1].toInt() and 0x7F
        }
        fun readFixed32(): ByteArray {
            require(der[pos] == 0x02.toByte()) { "Expected DER INTEGER at $pos" }
            val len = der[pos + 1].toInt() and 0xFF
            val src = der.copyOfRange(pos + 2, pos + 2 + len)
            pos += 2 + len
            var start = 0
            while (start < src.size && src[start] == 0.toByte()) start++
            val sigLen = src.size - start
            require(sigLen in 0..32) { "ECDSA integer exceeds 32 bytes: $sigLen" }
            val out = ByteArray(32)
            if (sigLen > 0) System.arraycopy(src, start, out, 32 - sigLen, sigLen)
            return out
        }
        return readFixed32() + readFixed32()
    }

    private fun signRaw(privateKey: PrivateKey, message: String): String =
        Base64.getEncoder().encodeToString(derToRaw(signDer(privateKey, message)))

    private fun buildSignedWeek(
        key: SigningKey,
        targetGroup: String = group,
        targetWeek: LocalDate = weekStart,
        fetchedAt: Instant = Instant.parse("2026-12-10T12:00:00Z"),
        randomPaddingBytes: Int = 0,
    ): SignedWeek {
        val payloadJson = buildJsonObject {
            put("v", 1)
            put("group", targetGroup)
            put("weekStart", targetWeek.toString())
            put("fetchedAt", fetchedAt.toString())
            put(
                "data",
                buildJsonObject {
                    put("events", JsonObject(emptyMap()))
                    if (randomPaddingBytes > 0) {
                        put("pad", Base64.getEncoder().encodeToString(Random(777).nextBytes(randomPaddingBytes)))
                    }
                },
            )
            put("overrides", JsonArray(emptyList()))
        }.toString()
        val sig = signRaw(key.privateKey, payloadJson)
        return openSignedWeek(payloadJson, sig, key.spkiBase64)!!
    }

    // --- 1. Gzip bomb, decompression DoS, and malformed wire envelopes ---

    @Test
    fun `unpack accepts valid signed week padded to exact MAX_PLAIN and rejects MAX_PLAIN plus 1`() {
        val compact = buildJsonObject {
            put("payload", payload)
            put("signature", signature)
        }.toString()
        assertTrue(compact.endsWith("}"))
        val prefixBytes = compact.dropLast(1).toByteArray(Charsets.UTF_8)
        val suffixBytes = "}".toByteArray(Charsets.UTF_8)
        val padLen = BleWire.MAX_PLAIN - prefixBytes.size - suffixBytes.size
        assertTrue(padLen > 0)

        val exactPlain = prefixBytes + ByteArray(padLen) { ' '.code.toByte() } + suffixBytes
        assertEquals(BleWire.MAX_PLAIN, exactPlain.size)
        val accepted = BleWire.unpack(gzipBytes(exactPlain), group, weekStart, spki)
        assertNotNull(accepted)
        assertEquals(payload, accepted!!.payload)

        val overPlain = prefixBytes + ByteArray(padLen + 1) { ' '.code.toByte() } + suffixBytes
        assertEquals(BleWire.MAX_PLAIN + 1, overPlain.size)
        val overPacked = gzipBytes(overPlain)
        val overStartNs = System.nanoTime()
        assertNull(BleWire.unpack(overPacked, group, weekStart, spki))
        val overElapsedMs = (System.nanoTime() - overStartNs) / 1_000_000L
        assertTrue("MAX_PLAIN + 1 rejection took too long: ${overElapsedMs}ms", overElapsedMs < 5_000L)

        // Binary (non-whitespace) MAX_PLAIN + 1 payload is also rejected rapidly.
        assertNull(BleWire.unpack(gzipZeroBomb(BleWire.MAX_PLAIN + 1), group, weekStart, spki))
    }

    @Test
    fun `unpack drops 10 MiB zero-filled gzip bomb rapidly without OOM`() {
        val bomb = gzipZeroBomb(10 * 1024 * 1024)
        assertTrue("Expected high-ratio gzip bomb under 15 KB, got ${bomb.size} bytes", bomb.size < 15_000)
        assertTrue("Bomb fits inside BLE MAX_BYTES transfer budget", bomb.size <= BleWire.MAX_BYTES)

        val startNs = System.nanoTime()
        val unpacked = BleWire.unpack(bomb, group, weekStart, spki)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertNull(unpacked)
        assertTrue("10 MiB gzip bomb should abort rapidly, took ${elapsedMs}ms", elapsedMs < 5_000L)
    }

    @Test
    fun `unpack drops concatenated multi-member gzip bomb exceeding MAX_PLAIN`() {
        val member = gzipZeroBomb(600 * 1024) // 600 KiB each (< MAX_PLAIN alone, 1.2 MiB combined)
        val multiMemberBomb = member + member
        assertTrue("Multi-member bomb should be compact, got ${multiMemberBomb.size}", multiMemberBomb.size < 5_000)

        assertNull(BleWire.unpack(multiMemberBomb, group, weekStart, spki))
    }

    @Test
    fun `unpack rejects truncated gzip header, body, and corrupted CRC or ISIZE trailer`() {
        val packed = BleWire.pack(week)
        assertTrue(packed.size > 32)
        assertNotNull(BleWire.unpack(packed, group, weekStart, spki))

        // Empty and truncated 10-byte gzip headers.
        assertNull(BleWire.unpack(ByteArray(0), group, weekStart, spki))
        for (len in listOf(1, 2, 5, 9, 10, packed.size / 2, packed.size - 8, packed.size - 4, packed.size - 1)) {
            assertNull("Truncated gzip of length $len must be rejected", BleWire.unpack(packed.copyOf(len), group, weekStart, spki))
        }

        // Flip a bit in each of the 4 CRC-32 trailer bytes (offset -8..-5).
        for (offset in 8 downTo 5) {
            val badCrc = packed.copyOf().also { it[it.size - offset] = (it[it.size - offset].toInt() xor 0x01).toByte() }
            assertNull("Corrupted CRC byte at -$offset must be rejected", BleWire.unpack(badCrc, group, weekStart, spki))
        }

        // Flip a bit in each of the 4 ISIZE trailer bytes (offset -4..-1).
        for (offset in 4 downTo 1) {
            val badIsize = packed.copyOf().also { it[it.size - offset] = (it[it.size - offset].toInt() xor 0x01).toByte() }
            assertNull("Corrupted ISIZE byte at -$offset must be rejected", BleWire.unpack(badIsize, group, weekStart, spki))
        }

        // Corrupt a compressed DEFLATE body byte.
        val badBody = packed.copyOf().also { it[packed.size / 2] = (it[packed.size / 2].toInt() xor 0xFF).toByte() }
        assertNull(BleWire.unpack(badBody, group, weekStart, spki))
    }

    @Test
    fun `unpack rejects non-gzip random bytes and uncompressed JSON`() {
        val rng = Random(42)
        for (size in listOf(1, 2, 10, 64, 512)) {
            val junk = rng.nextBytes(size)
            if (junk[0] == 0x1F.toByte()) junk[0] = 0x20
            assertNull("Random non-gzip bytes (size=$size) must be rejected", BleWire.unpack(junk, group, weekStart, spki))
        }

        val rawJson = buildJsonObject {
            put("payload", payload)
            put("signature", signature)
        }.toString().toByteArray(Charsets.UTF_8)
        assertNull("Uncompressed JSON must be rejected", BleWire.unpack(rawJson, group, weekStart, spki))
    }

    @Test
    fun `unpack rejects valid gzip containing non-JSON text, non-object JSON roots, or deeply nested JSON`() {
        val compactEnvelope = buildJsonObject {
            put("payload", payload)
            put("signature", signature)
        }.toString()

        val invalidBodies = listOf(
            "",
            "   \n\t  ",
            "not json at all",
            "{unclosed",
            "<html><body>error</body></html>",
            "$compactEnvelope trailing-garbage",
            "[]",
            """["payload","signature"]""",
            "[$compactEnvelope]",
            "null",
            "42",
            "true",
            "false",
            "\"plain string\"",
            "[".repeat(500) + "]".repeat(500),
        )
        for (body in invalidBodies) {
            assertNull("Body '${body.take(40)}' must be rejected", BleWire.unpack(gzipText(body), group, weekStart, spki))
        }
    }

    @Test
    fun `unpack rejects JSON envelopes with missing or non-string payload or signature`() {
        val malformedEnvelopes = listOf(
            "{}",
            buildJsonObject { put("payload", payload) }.toString(),
            buildJsonObject { put("signature", signature) }.toString(),
            buildJsonObject { put("Payload", payload); put("Signature", signature) }.toString(),
            // Non-string payload with valid signature.
            buildJsonObject { put("payload", JsonObject(emptyMap())); put("signature", signature) }.toString(),
            buildJsonObject { put("payload", JsonArray(emptyList())); put("signature", signature) }.toString(),
            buildJsonObject { put("payload", 12345); put("signature", signature) }.toString(),
            buildJsonObject { put("payload", true); put("signature", signature) }.toString(),
            buildJsonObject { put("payload", JsonNull); put("signature", signature) }.toString(),
            // Non-string signature with valid payload.
            buildJsonObject { put("payload", payload); put("signature", JsonObject(emptyMap())) }.toString(),
            buildJsonObject { put("payload", payload); put("signature", JsonArray(emptyList())) }.toString(),
            buildJsonObject { put("payload", payload); put("signature", 12345) }.toString(),
            buildJsonObject { put("payload", payload); put("signature", false) }.toString(),
            buildJsonObject { put("payload", payload); put("signature", JsonNull) }.toString(),
            // Both fields non-string.
            buildJsonObject { put("payload", JsonNull); put("signature", JsonNull) }.toString(),
            buildJsonObject { put("payload", 1); put("signature", 2) }.toString(),
            buildJsonObject { put("payload", JsonObject(emptyMap())); put("signature", JsonArray(emptyList())) }.toString(),
        )

        for (envelope in malformedEnvelopes) {
            assertNull("Envelope '${envelope.take(80)}' must be rejected", BleWire.unpack(gzipText(envelope), group, weekStart, spki))
        }
    }

    @Test
    fun `unpack rejects attacker-signed week, DER or malformed signatures, and invalid public keys`() {
        val attacker = generateP256Key()
        val forgedWeek = buildSignedWeek(
            key = attacker,
            targetGroup = group,
            targetWeek = weekStart,
            fetchedAt = Instant.parse("2030-01-01T00:00:00Z"),
        )
        val forgedPacked = BleWire.pack(forgedWeek)

        // Positive control: forged packet is structurally valid under attacker's own key.
        assertNotNull(BleWire.unpack(forgedPacked, group, weekStart, attacker.spkiBase64))
        // Pinned legitimate key MUST reject attacker-signed week.
        assertNull(BleWire.unpack(forgedPacked, group, weekStart, spki))

        // Valid DER-encoded ECDSA signature (70-72 bytes instead of raw 64-byte r||s) MUST be rejected.
        val derSigB64 = Base64.getEncoder().encodeToString(signDer(attacker.privateKey, forgedWeek.payload))
        val derEnvelope = buildJsonObject { put("payload", forgedWeek.payload); put("signature", derSigB64) }.toString()
        assertNull(BleWire.unpack(gzipText(derEnvelope), group, weekStart, attacker.spkiBase64))

        // Mutated/truncated/extended raw signatures on legitimate payload.
        val rawSig = Base64.getDecoder().decode(signature)
        assertEquals(64, rawSig.size)
        val badSignatures = listOf(
            "",
            "not-valid-base64!!!",
            Base64.getEncoder().encodeToString(rawSig.copyOf(63)),
            Base64.getEncoder().encodeToString(rawSig + byteArrayOf(0)),
            Base64.getEncoder().encodeToString(ByteArray(64)),
            Base64.getEncoder().encodeToString(rawSig.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }),
            Base64.getEncoder().encodeToString(rawSig.copyOf().also { it[63] = (it[63].toInt() xor 0x01).toByte() }),
        )
        for (badSig in badSignatures) {
            val env = buildJsonObject { put("payload", payload); put("signature", badSig) }.toString()
            assertNull("Bad signature '${badSig.take(24)}' must be rejected", BleWire.unpack(gzipText(env), group, weekStart, spki))
        }

        // Malformed or empty pinned public keys return null without throwing.
        val validPacked = BleWire.pack(week)
        for (badKey in listOf("", "not-base64!!!", Base64.getEncoder().encodeToString(ByteArray(16)), Base64.getEncoder().encodeToString(ByteArray(91)))) {
            assertNull(BleWire.unpack(validPacked, group, weekStart, badKey))
        }
    }

    // --- 2. Fragmentation & reassembly attacks ---

    @Test
    fun `split enforces empty lower bound and exact MAX_BYTES upper bound`() {
        assertNull(BleWire.split(ByteArray(0)))

        val singleByte = byteArrayOf(0x5A)
        val oneByteParts = BleWire.split(singleByte)!!
        assertEquals(1, oneByteParts.size)
        assertArrayEquals(byteArrayOf(0x00, 0x01, 0x5A), oneByteParts[0])
        assertArrayEquals(singleByte, BleWire.join(oneByteParts))

        val exactPart = ByteArray(BleWire.PART) { (it and 0xFF).toByte() }
        val exactPartSplit = BleWire.split(exactPart)!!
        assertEquals(1, exactPartSplit.size)
        assertEquals(BleWire.PART + 2, exactPartSplit[0].size)
        assertArrayEquals(exactPart, BleWire.join(exactPartSplit))

        val partPlusOne = ByteArray(BleWire.PART + 1) { (it and 0xFF).toByte() }
        val partPlusOneSplit = BleWire.split(partPlusOne)!!
        assertEquals(2, partPlusOneSplit.size)
        assertEquals(BleWire.PART + 2, partPlusOneSplit[0].size)
        assertEquals(3, partPlusOneSplit[1].size)
        assertArrayEquals(partPlusOne, BleWire.join(partPlusOneSplit))

        val maxPayload = Random(100).nextBytes(BleWire.MAX_BYTES)
        val maxParts = BleWire.split(maxPayload)
        assertNotNull(maxParts)
        assertEquals(BleWire.MAX_PARTS, maxParts!!.size)
        assertTrue(maxParts.all { it.size in 3..512 && BleWire.count(it) == BleWire.MAX_PARTS })
        assertArrayEquals(maxPayload, BleWire.join(maxParts))

        assertNull(BleWire.split(ByteArray(BleWire.MAX_BYTES + 1)))
    }

    @Test
    fun `count rejects short arrays and accepts strictly unsigned 1 through MAX_PARTS across full uint16 range`() {
        assertNull(BleWire.count(ByteArray(0)))
        assertNull(BleWire.count(byteArrayOf(0x01)))

        assertNull(BleWire.count(byteArrayOf(0x00, 0x00)))
        assertEquals(1, BleWire.count(byteArrayOf(0x00, 0x01)))
        assertEquals(BleWire.MAX_PARTS, BleWire.count(u16(BleWire.MAX_PARTS)))
        assertNull(BleWire.count(u16(BleWire.MAX_PARTS + 1)))
        assertNull(BleWire.count(byteArrayOf(0x7F, 0xFF.toByte())))
        assertNull(BleWire.count(byteArrayOf(0x80.toByte(), 0x00)))
        assertNull(BleWire.count(byteArrayOf(0xFF.toByte(), 0xFE.toByte())))
        assertNull(BleWire.count(byteArrayOf(0xFF.toByte(), 0xFF.toByte()))) // unsigned 65535, signed -1

        // Exhaustive check across all 65,536 possible big-endian 16-bit headers.
        val header = ByteArray(2)
        for (n in 0..0xFFFF) {
            header[0] = (n ushr 8).toByte()
            header[1] = (n and 0xFF).toByte()
            val expected = if (n in 1..BleWire.MAX_PARTS) n else null
            assertEquals("count($n)", expected, BleWire.count(header))
        }
    }

    @Test
    fun `join rejects MAX_PARTS oversized 510-byte chunks exceeding MAX_BYTES and enforces exact boundary`() {
        // 132 parts * 510 payload bytes = 67,320 > 65,536 (MAX_BYTES), yet every part fits in 512 bytes.
        val oversizedParts = List(BleWire.MAX_PARTS) { makePart(BleWire.MAX_PARTS, ByteArray(510) { 0x41 }) }
        assertTrue(oversizedParts.all { it.size == 512 && BleWire.count(it) == BleWire.MAX_PARTS })
        assertTrue(BleWire.MAX_PARTS * 510 > BleWire.MAX_BYTES)
        assertNull(BleWire.join(oversizedParts))

        // Tight boundary with MAX_PARTS parts: 64 * 497 + 68 * 496 == 65,536 == MAX_BYTES.
        val exactParts = List(BleWire.MAX_PARTS) { i ->
            val len = if (i < BleWire.MAX_BYTES % BleWire.MAX_PARTS) {
                BleWire.MAX_BYTES / BleWire.MAX_PARTS + 1
            } else {
                BleWire.MAX_BYTES / BleWire.MAX_PARTS
            }
            makePart(BleWire.MAX_PARTS, ByteArray(len) { (i and 0xFF).toByte() })
        }
        val joinedExact = BleWire.join(exactParts)
        assertNotNull(joinedExact)
        assertEquals(BleWire.MAX_BYTES, joinedExact!!.size)

        // Adding 1 single byte to the last chunk pushes joined size to MAX_BYTES + 1 -> MUST return null.
        val oneOverParts = exactParts.dropLast(1) + listOf(exactParts.last() + byteArrayOf(0x01))
        assertNull(BleWire.join(oneOverParts))

        // Single-part claim with payload > MAX_BYTES is also rejected.
        assertNull(BleWire.join(listOf(makePart(1, ByteArray(BleWire.MAX_BYTES + 1)))))
    }

    @Test
    fun `join handles 2-byte header-only empty chunks safely and unpack rejects resulting payload`() {
        val singleHeaderOnly = BleWire.join(listOf(u16(1)))
        assertTrue(singleHeaderOnly == null || singleHeaderOnly.isEmpty())
        assertNull(singleHeaderOnly?.let { BleWire.unpack(it, group, weekStart, spki) })

        val manyHeaderOnly = BleWire.join(List(BleWire.MAX_PARTS) { u16(BleWire.MAX_PARTS) })
        assertTrue(manyHeaderOnly == null || manyHeaderOnly.isEmpty())
        assertNull(manyHeaderOnly?.let { BleWire.unpack(it, group, weekStart, spki) })

        // Replacing one chunk of a real multi-part signed week with a 2-byte header-only chunk drops at unpack.
        val key = generateP256Key()
        val multiWeek = buildSignedWeek(key, randomPaddingBytes = 1200)
        val parts = BleWire.split(BleWire.pack(multiWeek))!!
        assertTrue(parts.size >= 3)
        val truncatedChunkParts = listOf(parts[0], u16(parts.size)) + parts.drop(2)
        val joined = BleWire.join(truncatedChunkParts)
        assertNull(joined?.let { BleWire.unpack(it, group, weekStart, key.spkiBase64) })
    }

    @Test
    fun `join and unpack defend against count mismatches, duplicate parts, and reordered chunks`() {
        // Count mismatches across parts.
        assertNull(BleWire.join(listOf(makePart(2, byteArrayOf(1)), makePart(1, byteArrayOf(2)))))
        assertNull(BleWire.join(listOf(makePart(2, byteArrayOf(1)), makePart(3, byteArrayOf(2)))))
        assertNull(BleWire.join(listOf(makePart(3, byteArrayOf(1)), makePart(2, byteArrayOf(2)), makePart(3, byteArrayOf(3)))))
        assertNull(BleWire.join(listOf(makePart(2, byteArrayOf(1)), byteArrayOf(0x00))))
        assertNull(BleWire.join(listOf(makePart(2, byteArrayOf(1)), ByteArray(0))))
        assertNull(BleWire.join(listOf(makePart(2, byteArrayOf(1)), makePart(0, byteArrayOf(2)))))
        assertNull(BleWire.join(listOf(makePart(2, byteArrayOf(1)), makePart(0xFFFF, byteArrayOf(2)))))

        // MAX_PARTS + 1 parts all agreeing on count = MAX_PARTS + 1 MUST fail count bounds.
        val tooManyAgreeing = List(BleWire.MAX_PARTS + 1) { makePart(BleWire.MAX_PARTS + 1, byteArrayOf(1)) }
        assertNull(BleWire.join(tooManyAgreeing))

        // Duplicate single-part week -> parts.size (2) != declared count (1).
        val singlePartWeek = BleWire.split(BleWire.pack(week))!!
        assertEquals(1, singlePartWeek.size)
        assertNull(BleWire.join(listOf(singlePartWeek[0], singlePartWeek[0])))

        // Real multi-part signed week: extra duplicates fail join; same-count duplicates & reorders fail unpack.
        val key = generateP256Key()
        val multiWeek = buildSignedWeek(key, randomPaddingBytes = 1200)
        val packed = BleWire.pack(multiWeek)
        val parts = BleWire.split(packed)!!
        assertTrue("Expected at least 3 parts for multi-part test, got ${parts.size}", parts.size >= 3)

        // Positive control.
        assertNotNull(BleWire.join(parts)?.let { BleWire.unpack(it, group, weekStart, key.spkiBase64) })

        // Extra duplicate prepended or appended -> join returns null.
        assertNull(BleWire.join(listOf(parts[0]) + parts))
        assertNull(BleWire.join(parts + listOf(parts[0])))

        // Same-count duplicate (malicious GATT server ignores index write and serves part 0 repeatedly).
        val repeatedFirst = List(parts.size) { parts[0] }
        assertNull(BleWire.join(repeatedFirst)?.let { BleWire.unpack(it, group, weekStart, key.spkiBase64) })

        // Same-count partial duplicate (part 1 replaced with copy of part 0).
        val substitutedDup = listOf(parts[0], parts[0]) + parts.drop(2)
        assertNull(BleWire.join(substitutedDup)?.let { BleWire.unpack(it, group, weekStart, key.spkiBase64) })

        // Reordered parts (reversed order).
        assertNull(BleWire.join(parts.reversed())?.let { BleWire.unpack(it, group, weekStart, key.spkiBase64) })
    }

    @Test
    fun `index encodes and decodes unsigned 16-bit big-endian values and rejects invalid lengths`() {
        assertArrayEquals(byteArrayOf(0x00, 0x00), BleWire.index(0))
        assertEquals(0, BleWire.index(BleWire.index(0)))

        assertArrayEquals(byteArrayOf(0x00, 0x01), BleWire.index(1))
        assertEquals(1, BleWire.index(BleWire.index(1)))

        assertArrayEquals(byteArrayOf(0x01, 0x02), BleWire.index(0x0102))
        assertEquals(0x0102, BleWire.index(BleWire.index(0x0102)))

        assertEquals(BleWire.MAX_PARTS - 1, BleWire.index(BleWire.index(BleWire.MAX_PARTS - 1)))

        assertArrayEquals(byteArrayOf(0x7F, 0xFF.toByte()), BleWire.index(0x7FFF))
        assertEquals(0x7FFF, BleWire.index(BleWire.index(0x7FFF)))

        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x00), BleWire.index(0x8000))
        assertEquals(0x8000, BleWire.index(BleWire.index(0x8000)))

        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte()), BleWire.index(0xFFFF))
        assertEquals(0xFFFF, BleWire.index(BleWire.index(0xFFFF)))

        assertNull(BleWire.index(null))
        assertNull(BleWire.index(ByteArray(0)))
        assertNull(BleWire.index(byteArrayOf(0x00)))
        assertNull(BleWire.index(byteArrayOf(0x00, 0x01, 0x02)))
        assertNull(BleWire.index(ByteArray(4)))
    }

    // --- 3. BLE advertisement integrity, timestamp boundaries, replay resistance & HMAC ---

    @Test
    fun `fetchedAt rejects null, wrong magic bytes, bit flips, and truncated or oversized adverts`() {
        val day = LocalDate.of(2026, 12, 10)
        val tag = BleWire.tag(group, day, weekStart)
        val ts = Instant.parse("2026-12-10T09:00:00Z")
        val valid = BleWire.advert(tag, ts)

        assertEquals(14, valid.size)
        assertEquals(ts, BleWire.fetchedAt(valid, tag))

        // Null, empty, truncated (13 bytes), and oversized (15 bytes).
        assertNull(BleWire.fetchedAt(null, tag))
        assertNull(BleWire.fetchedAt(ByteArray(0), tag))
        assertNull(BleWire.fetchedAt(valid.copyOf(13), tag))
        assertNull(BleWire.fetchedAt(valid + byteArrayOf(0x00), tag))

        // Wrong magic bytes ("L1", "L3", "l2", "2L").
        for (badMagic in listOf("L1", "L3", "l2", "2L")) {
            val mutated = badMagic.toByteArray(Charsets.US_ASCII) + valid.copyOfRange(2, valid.size)
            assertNull("Magic '$badMagic' must be rejected", BleWire.fetchedAt(mutated, tag))
        }

        // Single-bit flip in every byte of magic (0..1) and tag (2..9).
        for (i in 0 until BleWire.MAGIC.size + BleWire.TAG_SIZE) {
            val flipped = valid.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertNull("Bit flip at advert[$i] must be rejected", BleWire.fetchedAt(flipped, tag))
        }

        // Wrong-length expected tag passed by caller.
        assertNull(BleWire.fetchedAt(valid, ByteArray(0)))
        assertNull(BleWire.fetchedAt(valid, tag.copyOf(BleWire.TAG_SIZE - 1)))
        assertNull(BleWire.fetchedAt(valid, tag + byteArrayOf(0x00)))
    }

    @Test
    fun `advert and fetchedAt round-trip unsigned 32-bit epoch timestamps across Y2038 and Y2106 without sign extension`() {
        val tag = BleWire.tag(group, LocalDate.of(2026, 12, 10), weekStart)

        val epochZero = Instant.ofEpochSecond(0L)
        assertEquals(epochZero, BleWire.fetchedAt(BleWire.advert(tag, epochZero), tag))

        val maxSigned32 = Instant.ofEpochSecond(0x7FFFFFFFL) // 2038-01-19T03:14:07Z
        assertEquals(maxSigned32, BleWire.fetchedAt(BleWire.advert(tag, maxSigned32), tag))

        val y2038Unsigned = Instant.ofEpochSecond(0x80000000L) // 2038-01-19T03:14:08Z (signed Int.MIN_VALUE)
        val advert2038 = BleWire.advert(tag, y2038Unsigned)
        assertArrayEquals(
            byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x00),
            advert2038.copyOfRange(10, 14),
        )
        val decoded2038 = BleWire.fetchedAt(advert2038, tag)
        assertEquals(y2038Unsigned, decoded2038)
        assertTrue(decoded2038!!.epochSecond > 0L)

        val y2106Max = Instant.ofEpochSecond(0xFFFFFFFFL) // 2106-02-07T06:28:15Z (signed -1)
        val advert2106 = BleWire.advert(tag, y2106Max)
        assertArrayEquals(
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            advert2106.copyOfRange(10, 14),
        )
        val decoded2106 = BleWire.fetchedAt(advert2106, tag)
        assertEquals(y2106Max, decoded2106)
        assertEquals(4_294_967_295L, decoded2106!!.epochSecond)

        // Sub-second nanos truncate to whole seconds on the wire.
        val withNanos = Instant.ofEpochSecond(1_796_893_200L, 999_999_999L)
        assertEquals(Instant.ofEpochSecond(1_796_893_200L), BleWire.fetchedAt(BleWire.advert(tag, withNanos), tag))
    }

    @Test
    fun `isNewer enforces sub-second replay resistance and handles uint32 epoch boundaries`() {
        val theirs = Instant.parse("2026-12-10T09:00:00Z")
        val baseMillis = theirs.epochSecond * 1000L

        assertTrue(BleWire.isNewer(theirs, null))
        // 1 ms before theirs (previous second .999) -> peer's whole second is strictly newer.
        assertTrue(BleWire.isNewer(theirs, baseMillis - 1L))
        // Same second across entire [0..999] ms sub-second window -> must NOT treat peer as newer.
        assertFalse(BleWire.isNewer(theirs, baseMillis))
        assertFalse(BleWire.isNewer(theirs, baseMillis + 1L))
        assertFalse(BleWire.isNewer(theirs, baseMillis + 999L))
        assertFalse(BleWire.isNewer(theirs, baseMillis + 1000L))

        // Nanos on peer Instant cannot bypass whole-second comparison.
        val theirsWithNanos = Instant.ofEpochSecond(theirs.epochSecond, 999_999_999L)
        assertFalse(BleWire.isNewer(theirsWithNanos, baseMillis))

        // High uint32 epoch timestamps (Y2038 and Y2106) compare cleanly in 64-bit Long without overflow.
        for (epochSec in listOf(0x80000000L, 0xFFFFFFFFL)) {
            val high = Instant.ofEpochSecond(epochSec)
            assertTrue(BleWire.isNewer(high, epochSec * 1000L - 1L))
            assertFalse(BleWire.isNewer(high, epochSec * 1000L))
            assertFalse(BleWire.isNewer(high, epochSec * 1000L + 999L))
        }
    }

    @Test
    fun `tag enforces HMAC-SHA256 domain separation across groups, delimiters, dates, and weeks`() {
        val day = LocalDate.of(2026, 12, 10)
        val targetWeek = LocalDate.of(2026, 12, 14)

        val candidates = listOf(
            BleWire.tag("A", day, targetWeek),
            BleWire.tag("a", day, targetWeek),
            BleWire.tag("A|2026-12-10", day, targetWeek),
            BleWire.tag("A|2026-12-10", targetWeek, targetWeek),
            BleWire.tag("A|2026-12-10|2026-12-14", day, targetWeek),
            BleWire.tag("A", day.plusDays(1), targetWeek),
            BleWire.tag("A", day, targetWeek.plusWeeks(1)),
            BleWire.tag("A", targetWeek, day), // swapped day and weekStart
            BleWire.tag("B", day, targetWeek),
            BleWire.tag("ИОП-ИТ-26/1", day, targetWeek),
            BleWire.tag("ИОП-ИТ-26/2", day, targetWeek),
        )

        assertTrue(candidates.all { it.size == BleWire.TAG_SIZE })
        val encoded = candidates.map { Base64.getEncoder().encodeToString(it) }
        assertEquals("All domain-separated HMAC tags must be pairwise distinct", candidates.size, encoded.toSet().size)
    }

    @Test
    fun `tag is deterministic for Unicode Cyrillic and long group names and matches RFC 2104 HMAC-SHA256`() {
        val day = LocalDate.of(2026, 12, 10)
        val targetWeek = LocalDate.of(2026, 12, 14)

        val cyrillicGroup = "ИОП-ИТ-26/1"
        val first = BleWire.tag(cyrillicGroup, day, targetWeek)
        val second = BleWire.tag(cyrillicGroup, day, targetWeek)
        assertEquals(BleWire.TAG_SIZE, first.size)
        assertArrayEquals(first, second)

        // Independent RFC 2104 HMAC-SHA256 verification.
        val expected = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(cyrillicGroup.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            doFinal("lecturial-ble-v1|$day|$targetWeek".toByteArray(Charsets.UTF_8))
        }.copyOf(BleWire.TAG_SIZE)
        assertArrayEquals(expected, first)

        // Long Unicode group (> 64 UTF-8 bytes, triggering HMAC key pre-hashing) is deterministic and distinct from prefix.
        val longCyrillic = "ИОП-ИТ-26/1-".repeat(6) // 102 UTF-8 bytes
        assertTrue(longCyrillic.toByteArray(Charsets.UTF_8).size > 64)
        val longTag1 = BleWire.tag(longCyrillic, day, targetWeek)
        val longTag2 = BleWire.tag(longCyrillic, day, targetWeek)
        val prefixTag = BleWire.tag("ИОП-ИТ-26/1-".repeat(3), day, targetWeek)
        assertEquals(BleWire.TAG_SIZE, longTag1.size)
        assertArrayEquals(longTag1, longTag2)
        assertFalse(longTag1.contentEquals(prefixTag))
    }
}
