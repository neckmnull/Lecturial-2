package com.rassvet.lecturial.data.supabase

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.InvalidKeySpecException
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.TimeUnit

class SharedScheduleSecurityTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // -------------------------------------------------------------------------
    // Dynamic ECDSA P-256 (secp256r1) cryptographic verification tests
    // -------------------------------------------------------------------------

    @Test
    fun `fresh P-256 keypair signs valid payload and openSignedWeek verifies it`() {
        val kp = generateEcKeyPair("secp256r1")
        val payload = validPayloadJson()
        val derSig = signDer(payload, kp.private)
        val rawSig = derToRaw(derSig, componentBytes = 32)
        val spki = kp.public.encoded

        assertEquals(64, rawSig.size)
        assertArrayEquals("rawToDer must round-trip Java DER signatures", derSig, rawToDer(rawSig))
        assertTrue(verifySignature(spki, payload, rawSig))

        val opened = openSignedWeek(payload, b64(rawSig), b64(spki))
        assertNotNull(opened)
        opened!!
        assertEquals(GROUP_A, opened.group)
        assertEquals(WEEK_START, opened.weekStart)
        assertEquals(Instant.parse(FETCHED_AT), opened.fetchedAt)
        assertTrue(opened.siteData.contains("Математика"))
        assertEquals(1, opened.overrides.size)
        assertEquals("К9", opened.overrides.single().classroom)
        assertEquals(payload, opened.payload)
        assertEquals(b64(rawSig), opened.signature)
    }

    @Test
    fun `1-bit flip in signed payload is rejected even when JSON remains schema-valid`() {
        val kp = generateEcKeyPair()
        val payload = validPayloadJson()
        val rawSig = signRaw64(payload, kp.private)
        val spki = kp.public.encoded

        // '0' (0x30) xor 0x01 == '1' (0x31): exact 1-bit change while keeping valid JSON schema.
        val tampered = payload.replaceFirst("\"0\":[", "\"1\":[")
        val origBytes = payload.toByteArray(Charsets.UTF_8)
        val tamperedBytes = tampered.toByteArray(Charsets.UTF_8)
        assertEquals(origBytes.size, tamperedBytes.size)
        val bitDiff = origBytes.indices.sumOf { i ->
            Integer.bitCount((origBytes[i].toInt() xor tamperedBytes[i].toInt()) and 0xFF)
        }
        assertEquals(1, bitDiff)

        assertFalse(verifySignature(spki, tampered, rawSig))
        assertNull(openSignedWeek(tampered, b64(rawSig), b64(spki)))
    }

    @Test
    fun `1-bit flip in r component of raw signature is rejected`() {
        val kp = generateEcKeyPair()
        val payload = validPayloadJson()
        val rawSig = signRaw64(payload, kp.private)
        val spki = kp.public.encoded

        for (index in listOf(0, 15, 31)) {
            val flipped = rawSig.copyOf().apply { this[index] = (this[index].toInt() xor 0x01).toByte() }
            assertFalse("1-bit flip in r at byte $index must fail", verifySignature(spki, payload, flipped))
            assertNull("1-bit flip in r at byte $index must fail openSignedWeek", openSignedWeek(payload, b64(flipped), b64(spki)))
        }
    }

    @Test
    fun `1-bit flip in s component of raw signature is rejected`() {
        val kp = generateEcKeyPair()
        val payload = validPayloadJson()
        val rawSig = signRaw64(payload, kp.private)
        val spki = kp.public.encoded

        for (index in listOf(32, 47, 63)) {
            val flipped = rawSig.copyOf().apply { this[index] = (this[index].toInt() xor 0x01).toByte() }
            assertFalse("1-bit flip in s at byte $index must fail", verifySignature(spki, payload, flipped))
            assertNull("1-bit flip in s at byte $index must fail openSignedWeek", openSignedWeek(payload, b64(flipped), b64(spki)))
        }
    }

    @Test
    fun `non-64-byte raw signature lengths 0, 63, and 65 are rejected`() {
        val kp = generateEcKeyPair()
        val payload = validPayloadJson()
        val rawSig = signRaw64(payload, kp.private)
        val spki = kp.public.encoded

        val badLengths = listOf(
            ByteArray(0),
            rawSig.copyOf(63),
            rawSig + byteArrayOf(0x00),
        )
        for (sig in badLengths) {
            assertFalse("Signature of size ${sig.size} must fail", verifySignature(spki, payload, sig))
            assertNull("Signature of size ${sig.size} must fail openSignedWeek", openSignedWeek(payload, b64(sig), b64(spki)))
        }
    }

    @Test
    fun `DER signature passed directly instead of 64-byte raw is rejected`() {
        val kp = generateEcKeyPair()
        val payload = validPayloadJson()
        val derSig = signDer(payload, kp.private)
        val spki = kp.public.encoded

        assertFalse(verifySignature(spki, payload, derSig))
        assertNull(openSignedWeek(payload, b64(derSig), b64(spki)))
    }

    @Test
    fun `all-zero and all-0xFF 64-byte forged signatures are rejected`() {
        val kp = generateEcKeyPair()
        val payload = validPayloadJson()
        val spki = kp.public.encoded

        val allZero = ByteArray(64)
        val allFF = ByteArray(64) { 0xFF.toByte() }

        assertFalse(verifySignature(spki, payload, allZero))
        assertNull(openSignedWeek(payload, b64(allZero), b64(spki)))

        assertFalse(verifySignature(spki, payload, allFF))
        assertNull(openSignedWeek(payload, b64(allFF), b64(spki)))
    }

    @Test
    fun `signature from another P-256 keypair is rejected`() {
        val signer = generateEcKeyPair("secp256r1")
        val other = generateEcKeyPair("secp256r1")
        val payload = validPayloadJson()
        val rawSig = signRaw64(payload, signer.private)

        assertFalse(verifySignature(other.public.encoded, payload, rawSig))
        assertNull(openSignedWeek(payload, b64(rawSig), b64(other.public.encoded)))
    }

    @Test
    fun `wrong curve secp384r1 key is rejected for P-256 and P-384 signatures`() {
        val p256 = generateEcKeyPair("secp256r1")
        val p384 = generateEcKeyPair("secp384r1")
        val payload = validPayloadJson()

        // P-256 signature verified against P-384 public key
        val p256Raw = signRaw64(payload, p256.private)
        assertFalse(verifySignature(p384.public.encoded, payload, p256Raw))
        assertNull(openSignedWeek(payload, b64(p256Raw), b64(p384.public.encoded)))

        // P-384 signature (DER, 96-byte raw, and 64-byte truncated) verified against its own P-384 public key
        val p384Der = signDer(payload, p384.private)
        val p384Raw96 = derToRaw(p384Der, componentBytes = 48)
        assertEquals(96, p384Raw96.size)
        val p384Truncated64 = p384Raw96.copyOf(64)

        for (sig in listOf(p384Der, p384Raw96, p384Truncated64)) {
            assertFalse(verifySignature(p384.public.encoded, payload, sig))
            assertNull(openSignedWeek(payload, b64(sig), b64(p384.public.encoded)))
        }
    }

    @Test
    fun `RSA public key SPKI is rejected cleanly`() {
        val p256 = generateEcKeyPair("secp256r1")
        val rsa = generateRsaKeyPair()
        val payload = validPayloadJson()
        val rawSig = signRaw64(payload, p256.private)
        val rsaSpki = rsa.public.encoded

        assertThrows(InvalidKeySpecException::class.java) {
            verifySignature(rsaSpki, payload, rawSig)
        }
        assertNull(openSignedWeek(payload, b64(rawSig), b64(rsaSpki)))
    }

    @Test
    fun `invalid Base64 signature or publicKey returns null from openSignedWeek`() {
        val kp = generateEcKeyPair()
        val payload = validPayloadJson()
        val validSigB64 = b64(signRaw64(payload, kp.private))
        val validKeyB64 = b64(kp.public.encoded)

        val invalidBase64Values = listOf("not!valid@base64===", "abc", "====", "a\nb", "")
        for (badSig in invalidBase64Values) {
            assertNull("Bad Base64 signature '$badSig' must be rejected", openSignedWeek(payload, badSig, validKeyB64))
        }
        for (badKey in invalidBase64Values) {
            assertNull("Bad Base64 publicKey '$badKey' must be rejected", openSignedWeek(payload, validSigB64, badKey))
        }
        // Valid Base64, but garbage non-SPKI key bytes
        assertNull(openSignedWeek(payload, validSigB64, b64(ByteArray(32) { 0x42 })))
    }

    // -------------------------------------------------------------------------
    // rawToDer ASN.1 DER encoding security tests
    // -------------------------------------------------------------------------

    @Test
    fun `rawToDer encodes all-zero 32-byte components as 0x02 0x01 0x00`() {
        val bothZero = ByteArray(64)
        assertArrayEquals(
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x00),
            rawToDer(bothZero),
        )

        val rZeroSOne = ByteArray(64).apply { this[63] = 0x01 }
        assertArrayEquals(
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x01),
            rawToDer(rZeroSOne),
        )
    }

    @Test
    fun `rawToDer encodes 31 zero bytes plus 0x01 as 0x02 0x01 0x01`() {
        val raw = ByteArray(64).apply {
            this[31] = 0x01
            this[63] = 0x01
        }
        assertArrayEquals(
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01),
            rawToDer(raw),
        )
    }

    @Test
    fun `rawToDer prepends 0x00 when high bit 0x80 is set making integer length 33`() {
        val raw = ByteArray(64).apply {
            this[0] = 0x80.toByte()
            this[31] = 0x05
            this[63] = 0x01
        }
        val der = rawToDer(raw)

        // SEQUENCE len = (2 + 33) + (2 + 1) = 38; total DER size = 40
        assertEquals(40, der.size)
        assertEquals(0x30, der[0].toInt() and 0xFF)
        assertEquals(38, der[1].toInt() and 0xFF)
        assertEquals(0x02, der[2].toInt() and 0xFF)
        assertEquals(33, der[3].toInt() and 0xFF)
        assertEquals(0x00, der[4].toInt() and 0xFF)
        assertEquals(0x80, der[5].toInt() and 0xFF)
        assertEquals(0x05, der[36].toInt() and 0xFF)
        assertEquals(0x02, der[37].toInt() and 0xFF)
        assertEquals(1, der[38].toInt() and 0xFF)
        assertEquals(0x01, der[39].toInt() and 0xFF)

        // Leading zero followed by 0x80 strips the redundant zero then re-adds sign padding (len = 32)
        val trimmedHighBit = ByteArray(64).apply {
            this[1] = 0x80.toByte()
            this[63] = 0x01
        }
        val derTrimmed = rawToDer(trimmedHighBit)
        assertEquals(0x02, derTrimmed[2].toInt() and 0xFF)
        assertEquals(32, derTrimmed[3].toInt() and 0xFF)
        assertEquals(0x00, derTrimmed[4].toInt() and 0xFF)
        assertEquals(0x80, derTrimmed[5].toInt() and 0xFF)
    }

    @Test
    fun `rawToDer does not prepend 0x00 when top byte is 0x7F keeping integer length 32`() {
        val raw = ByteArray(64).apply {
            this[0] = 0x7F.toByte()
            this[31] = 0x09
            this[63] = 0x01
        }
        val der = rawToDer(raw)

        // SEQUENCE len = (2 + 32) + (2 + 1) = 37; total DER size = 39
        assertEquals(39, der.size)
        assertEquals(0x30, der[0].toInt() and 0xFF)
        assertEquals(37, der[1].toInt() and 0xFF)
        assertEquals(0x02, der[2].toInt() and 0xFF)
        assertEquals(32, der[3].toInt() and 0xFF)
        assertEquals(0x7F, der[4].toInt() and 0xFF)
        assertEquals(0x09, der[35].toInt() and 0xFF)
        assertEquals(0x02, der[36].toInt() and 0xFF)
        assertEquals(1, der[37].toInt() and 0xFF)
        assertEquals(0x01, der[38].toInt() and 0xFF)

        // Leading zero followed by 0x7F trims to length 31 with no sign padding
        val trimmedLowBit = ByteArray(64).apply {
            this[1] = 0x7F.toByte()
            this[63] = 0x01
        }
        val derTrimmed = rawToDer(trimmedLowBit)
        assertEquals(0x02, derTrimmed[2].toInt() and 0xFF)
        assertEquals(31, derTrimmed[3].toInt() and 0xFF)
        assertEquals(0x7F, derTrimmed[4].toInt() and 0xFF)
    }

    @Test
    fun `rawToDer with both r and s high bits set produces sequence length 70`() {
        val raw = ByteArray(64).apply {
            this[0] = 0x80.toByte()
            this[31] = 0xAA.toByte()
            this[32] = 0xFF.toByte()
            this[63] = 0x55.toByte()
        }
        val der = rawToDer(raw)

        // r TLV = 2 + 33 = 35 bytes, s TLV = 2 + 33 = 35 bytes => SEQUENCE body length = 70, total = 72
        assertEquals(72, der.size)
        assertEquals(0x30, der[0].toInt() and 0xFF)
        assertEquals(70, der[1].toInt() and 0xFF)

        // r starts at offset 2
        assertEquals(0x02, der[2].toInt() and 0xFF)
        assertEquals(33, der[3].toInt() and 0xFF)
        assertEquals(0x00, der[4].toInt() and 0xFF)
        assertEquals(0x80, der[5].toInt() and 0xFF)
        assertEquals(0xAA, der[36].toInt() and 0xFF)

        // s starts at offset 2 + 35 = 37
        assertEquals(0x02, der[37].toInt() and 0xFF)
        assertEquals(33, der[38].toInt() and 0xFF)
        assertEquals(0x00, der[39].toInt() and 0xFF)
        assertEquals(0xFF, der[40].toInt() and 0xFF)
        assertEquals(0x55, der[71].toInt() and 0xFF)
    }

    // -------------------------------------------------------------------------
    // Signed payload schema validation & XSS / malicious URI tests
    // -------------------------------------------------------------------------

    @Test
    fun `signed payloads with bad or missing schema version v are rejected`() {
        val kp = generateEcKeyPair()
        val payloads = listOf(
            """{"v":0,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"v":2,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"v":null,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"v":[1],"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
        )

        for (payload in payloads) {
            val sig = signRaw64(payload, kp.private)
            assertTrue("Signature itself must be valid for $payload", verifySignature(kp.public.encoded, payload, sig))
            assertNull("Schema version check must reject $payload", openSignedWeek(payload, b64(sig), b64(kp.public.encoded)))
        }
    }

    @Test
    fun `signed payloads with missing or non-primitive group are rejected`() {
        val kp = generateEcKeyPair()
        val payloads = listOf(
            """{"v":1,"weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"v":1,"group":[],"weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"v":1,"group":{},"weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
        )

        for (payload in payloads) {
            val sig = signRaw64(payload, kp.private)
            assertTrue(verifySignature(kp.public.encoded, payload, sig))
            assertNull("Invalid group must be rejected: $payload", openSignedWeek(payload, b64(sig), b64(kp.public.encoded)))
        }
    }

    @Test
    fun `signed payloads with null, blank, or non-string group are refused`() {
        val kp = generateEcKeyPair()
        for (group in listOf("null", "\"\"", "\"   \"", "123", "true")) {
            val payload = """{"v":1,"group":$group,"weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}"""
            val sig = signRaw64(payload, kp.private)
            assertNull(payload, openSignedWeek(payload, b64(sig), b64(kp.public.encoded)))
        }
    }

    @Test
    fun `signed payload with string version v opens and a non-object override is skipped`() {
        val kp = generateEcKeyPair()
        val stringVersionPayload =
            """{"v":"1","group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}"""
        val sig1 = signRaw64(stringVersionPayload, kp.private)
        assertEquals(GROUP_A, openSignedWeek(stringVersionPayload, b64(sig1), b64(kp.public.encoded))!!.group)

        val nullOverridePayload = validPayloadJson(overridesJson = "[null,${overrideJsonObject(id = "valid-1", classroom = "К5")}]")
        val sig2 = signRaw64(nullOverridePayload, kp.private)
        assertEquals("valid-1", openSignedWeek(nullOverridePayload, b64(sig2), b64(kp.public.encoded))!!.overrides.single().id)
    }

    @Test
    fun `signed payloads with invalid or missing weekStart are rejected`() {
        val kp = generateEcKeyPair()
        val payloads = listOf(
            """{"v":1,"group":"$GROUP_A","weekStart":"not-a-date","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-02-30","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
            """{"v":1,"group":"$GROUP_A","fetchedAt":"$FETCHED_AT","data":{"events":{}}}""",
        )

        for (payload in payloads) {
            val sig = signRaw64(payload, kp.private)
            assertTrue(verifySignature(kp.public.encoded, payload, sig))
            assertNull("Invalid weekStart must be rejected: $payload", openSignedWeek(payload, b64(sig), b64(kp.public.encoded)))
        }
    }

    @Test
    fun `signed payloads with invalid or missing fetchedAt are rejected`() {
        val kp = generateEcKeyPair()
        val payloads = listOf(
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"not-an-instant","data":{"events":{}}}""",
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"2026-12-14","data":{"events":{}}}""",
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","data":{"events":{}}}""",
        )

        for (payload in payloads) {
            val sig = signRaw64(payload, kp.private)
            assertTrue(verifySignature(kp.public.encoded, payload, sig))
            assertNull("Invalid fetchedAt must be rejected: $payload", openSignedWeek(payload, b64(sig), b64(kp.public.encoded)))
        }
    }

    @Test
    fun `signed payloads with non-object data or non-object root are rejected`() {
        val kp = generateEcKeyPair()
        val payloads = listOf(
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":[]}""",
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":"string"}""",
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":null}""",
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT"}""",
            """[]""",
            """not valid json""",
        )

        for (payload in payloads) {
            val sig = signRaw64(payload, kp.private)
            assertTrue(verifySignature(kp.public.encoded, payload, sig))
            assertNull("Invalid data/root must be rejected: $payload", openSignedWeek(payload, b64(sig), b64(kp.public.encoded)))
        }
    }

    @Test
    fun `signed overrides strip unsafe online_url schemes and userinfo spoofing to null`() {
        val kp = generateEcKeyPair()
        val maliciousUrls = listOf(
            "javascript:alert(1)",
            "intent://scan",
            "file:///etc/passwd",
            "http://sirius.ru",
            "https://good.ru@evil.ru",
            "https://user:pass@evil.ru/call",
            "https://:secret@evil.ru/call",
            "data:text/html,<script>alert(1)</script>",
        )
        val safeUrl = "https://conf.siriusuniversity.ru/room/42"

        val overrides = buildJsonArray {
            maliciousUrls.forEachIndexed { i, url ->
                add(overrideJsonObject(id = "bad-$i", onlineUrl = url))
            }
            add(overrideJsonObject(id = "good", onlineUrl = safeUrl))
        }
        val payload = validPayloadJson(overridesJson = overrides.toString())
        val sig = signRaw64(payload, kp.private)

        val opened = openSignedWeek(payload, b64(sig), b64(kp.public.encoded))
        assertNotNull(opened)
        val byId = opened!!.overrides.associateBy { it.id }
        assertEquals(maliciousUrls.size + 1, byId.size)

        maliciousUrls.forEachIndexed { i, url ->
            assertNull("Unsafe online_url '$url' must be stripped to null", byId.getValue("bad-$i").onlineUrl)
        }
        assertEquals(safeUrl, byId.getValue("good").onlineUrl)
    }

    @Test
    fun `signed payload without overrides opens empty and skips unknown override actions`() {
        val kp = generateEcKeyPair()
        val noOverridesPayload =
            """{"v":1,"group":"$GROUP_A","weekStart":"2026-12-14","fetchedAt":"$FETCHED_AT","data":{"events":{}}}"""
        val sig1 = signRaw64(noOverridesPayload, kp.private)
        val opened1 = openSignedWeek(noOverridesPayload, b64(sig1), b64(kp.public.encoded))
        assertNotNull(opened1)
        assertTrue(opened1!!.overrides.isEmpty())

        val mixedOverrides = buildJsonArray {
            add(overrideJsonObject(id = "valid-1", action = "change", classroom = "К5"))
            add(overrideJsonObject(id = "unknown-action", action = "exec"))
        }
        val mixedPayload = validPayloadJson(overridesJson = mixedOverrides.toString())
        val sig2 = signRaw64(mixedPayload, kp.private)
        val opened2 = openSignedWeek(mixedPayload, b64(sig2), b64(kp.public.encoded))
        assertNotNull(opened2)
        assertEquals(listOf("valid-1"), opened2!!.overrides.map { it.id })
    }

    // -------------------------------------------------------------------------
    // SupabaseSchedule network, caching, resilience & path traversal tests
    // -------------------------------------------------------------------------

    @Test
    fun `SupabaseSchedule fetches via POST schedule_changes with apikey header and caches per group`(): Unit = runBlocking {
        val cacheDir = Files.createTempDirectory("supabase-fetch-test").toFile()
        try {
            val client = supabase(cacheDir = cacheDir)
            val bodyA = buildJsonArray {
                add(overrideJsonObject(id = "a-1", group = GROUP_A, date = "2026-12-14", classroom = "К9", onlineUrl = "javascript:alert(1)"))
                add(overrideJsonObject(id = "a-out-of-range", group = GROUP_A, date = "2026-12-21", classroom = "К1"))
            }.toString()
            val bodyB = buildJsonArray {
                add(overrideJsonObject(id = "b-1", group = GROUP_B, date = "2026-12-15", classroom = "Б2", onlineUrl = "https://conf.siriusuniversity.ru/b"))
            }.toString()

            server.enqueue(MockResponse().setBody(bodyA))
            server.enqueue(MockResponse().setBody(bodyB))

            val overridesA = client.overrides(GROUP_A, WEEK_START, WEEK_END)
            val overridesB = client.overrides(GROUP_B, WEEK_START, WEEK_END)

            val reqA = server.takeRequest()
            assertEquals("POST", reqA.method)
            assertEquals("/rest/v1/rpc/schedule_changes", reqA.path)
            assertEquals(TEST_API_KEY, reqA.getHeader("apikey"))
            val reqBodyA = Json.parseToJsonElement(reqA.body.readUtf8()).jsonObject
            assertEquals(listOf(GROUP_A), reqBodyA.getValue("p_groups").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(WEEK_START.toString(), reqBodyA.getValue("p_from").jsonPrimitive.content)
            assertEquals(WEEK_END.toString(), reqBodyA.getValue("p_to").jsonPrimitive.content)

            val reqB = server.takeRequest()
            assertEquals("POST", reqB.method)
            assertEquals("/rest/v1/rpc/schedule_changes", reqB.path)
            assertEquals(TEST_API_KEY, reqB.getHeader("apikey"))

            assertEquals(listOf("a-1"), overridesA.map { it.id })
            assertNull(overridesA.single().onlineUrl)
            assertEquals(listOf("b-1"), overridesB.map { it.id })
            assertEquals("https://conf.siriusuniversity.ru/b", overridesB.single().onlineUrl)

            // Distinct cache file per group
            val fileA = File(cacheDir, URLEncoder.encode(GROUP_A, "UTF-8") + ".json")
            val fileB = File(cacheDir, URLEncoder.encode(GROUP_B, "UTF-8") + ".json")
            assertTrue(fileA.exists())
            assertTrue(fileB.exists())
            assertEquals(2, cacheDir.listFiles().orEmpty().size)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `SupabaseSchedule falls back to cache on HTTP 500 and throws when uncached`(): Unit = runBlocking {
        val cacheDir = Files.createTempDirectory("supabase-500-test").toFile()
        try {
            val client = supabase(cacheDir = cacheDir)
            server.enqueue(MockResponse().setBody(buildJsonArray {
                add(overrideJsonObject(id = "cached-a", group = GROUP_A, date = "2026-12-14", classroom = "К7"))
            }.toString()))
            assertEquals(listOf("cached-a"), client.overrides(GROUP_A, WEEK_START, WEEK_END).map { it.id })

            // Server now fails with HTTP 500 -> cached group falls back cleanly
            server.enqueue(MockResponse().setResponseCode(500).setBody("internal error"))
            val fallback = client.overrides(GROUP_A, WEEK_START, WEEK_END)
            assertEquals(listOf("cached-a"), fallback.map { it.id })
            assertEquals("К7", fallback.single().classroom)

            // Uncached group on HTTP 500 -> propagates failure
            server.enqueue(MockResponse().setResponseCode(500).setBody("internal error"))
            val ex = assertThrows(IllegalStateException::class.java) {
                runBlocking { client.overrides(GROUP_B, WEEK_START, WEEK_END) }
            }
            assertTrue(ex.message.orEmpty().contains("500"))
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `SupabaseSchedule falls back to cache when server is unreachable`(): Unit = runBlocking {
        val transientServer = MockWebServer()
        transientServer.start()
        val baseUrl = transientServer.url("").toString().trimEnd('/')
        val cacheDir = Files.createTempDirectory("supabase-unreachable-test").toFile()
        try {
            val client = supabase(baseUrl = baseUrl, cacheDir = cacheDir)
            transientServer.enqueue(MockResponse().setBody(buildJsonArray {
                add(overrideJsonObject(id = "offline-1", group = GROUP_A, date = "2026-12-16", classroom = "А3"))
            }.toString()))
            assertEquals(listOf("offline-1"), client.overrides(GROUP_A, WEEK_START, WEEK_END).map { it.id })

            // Shut down server to simulate unreachable host / connection refused
            transientServer.shutdown()

            val cached = client.overrides(GROUP_A, WEEK_START, WEEK_END)
            assertEquals(listOf("offline-1"), cached.map { it.id })
            assertEquals("А3", cached.single().classroom)

            assertThrows(IOException::class.java) {
                runBlocking { client.overrides(GROUP_B, WEEK_START, WEEK_END) }
            }
        } finally {
            runCatching { transientServer.shutdown() }
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `SupabaseSchedule recovers cleanly when local cache file contains corrupt JSON`(): Unit = runBlocking {
        val cacheDir = Files.createTempDirectory("supabase-corrupt-cache-test").toFile()
        try {
            val client = supabase(cacheDir = cacheDir)
            val fileA = File(cacheDir, URLEncoder.encode(GROUP_A, "UTF-8") + ".json")
            val fileB = File(cacheDir, URLEncoder.encode(GROUP_B, "UTF-8") + ".json")
            val fileC = File(cacheDir, URLEncoder.encode("ИОП-ИТ-26/3", "UTF-8") + ".json")

            fileA.writeText("{corrupt json [[[")
            fileB.writeText("""{"not":"a json array"}""")
            fileC.writeText("<<<broken>>>")

            server.enqueue(MockResponse().setBody(buildJsonArray {
                add(overrideJsonObject(id = "fresh-a", group = GROUP_A, date = "2026-12-14", classroom = "К1"))
            }.toString()))
            server.enqueue(MockResponse().setBody(buildJsonArray {
                add(overrideJsonObject(id = "fresh-b", group = GROUP_B, date = "2026-12-15", classroom = "К2"))
            }.toString()))

            assertEquals(listOf("fresh-a"), client.overrides(GROUP_A, WEEK_START, WEEK_END).map { it.id })
            assertEquals(listOf("fresh-b"), client.overrides(GROUP_B, WEEK_START, WEEK_END).map { it.id })

            // Repaired cache for GROUP_A now survives a subsequent HTTP 500
            server.enqueue(MockResponse().setResponseCode(500).setBody("down"))
            assertEquals(listOf("fresh-a"), client.overrides(GROUP_A, WEEK_START, WEEK_END).map { it.id })

            // Corrupt cache + HTTP 500 fails cleanly with HTTP error instead of JSON parse crash
            server.enqueue(MockResponse().setResponseCode(500).setBody("down"))
            val ex = assertThrows(IllegalStateException::class.java) {
                runBlocking { client.overrides("ИОП-ИТ-26/3", WEEK_START, WEEK_END) }
            }
            assertTrue(ex.message.orEmpty().contains("500"))
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `SupabaseSchedule evicts deleted overrides in fetched range while preserving other weeks`(): Unit = runBlocking {
        val cacheDir = Files.createTempDirectory("supabase-evict-test").toFile()
        val prevWeekStart = WEEK_START.minusWeeks(1)
        val prevWeekEnd = prevWeekStart.plusDays(6)
        try {
            val client = supabase(cacheDir = cacheDir)

            // 1. Fetch previous week (2026-12-07..2026-12-13)
            server.enqueue(MockResponse().setBody(buildJsonArray {
                add(overrideJsonObject(id = "w1-keep", group = GROUP_A, date = "2026-12-08", classroom = "К1"))
            }.toString()))
            assertEquals(listOf("w1-keep"), client.overrides(GROUP_A, prevWeekStart, prevWeekEnd).map { it.id })

            // 2. Fetch current week (2026-12-14..2026-12-20) with two overrides
            server.enqueue(MockResponse().setBody(buildJsonArray {
                add(overrideJsonObject(id = "w2-keep", group = GROUP_A, date = "2026-12-14", classroom = "К2"))
                add(overrideJsonObject(id = "w2-deleted", group = GROUP_A, date = "2026-12-15", classroom = "К3"))
            }.toString()))
            assertEquals(listOf("w2-keep", "w2-deleted"), client.overrides(GROUP_A, WEEK_START, WEEK_END).map { it.id })

            // 3. Re-fetch current week after curator deleted w2-deleted on server
            server.enqueue(MockResponse().setBody(buildJsonArray {
                add(overrideJsonObject(id = "w2-keep", group = GROUP_A, date = "2026-12-14", classroom = "К2"))
            }.toString()))
            assertEquals(listOf("w2-keep"), client.overrides(GROUP_A, WEEK_START, WEEK_END).map { it.id })

            // 4. Force cache fallback (HTTP 500) for both weeks to prove cache contents directly
            server.enqueue(MockResponse().setResponseCode(500).setBody("down"))
            assertEquals(listOf("w2-keep"), client.overrides(GROUP_A, WEEK_START, WEEK_END).map { it.id })

            server.enqueue(MockResponse().setResponseCode(500).setBody("down"))
            assertEquals(listOf("w1-keep"), client.overrides(GROUP_A, prevWeekStart, prevWeekEnd).map { it.id })
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `SupabaseSchedule encodes path-traversal group names strictly inside cache directory`(): Unit = runBlocking {
        val rootDir = Files.createTempDirectory("supabase-traversal-test").toFile()
        val cacheDir = File(rootDir, "nested/sub/cache").apply { mkdirs() }
        try {
            val client = supabase(cacheDir = cacheDir)
            val maliciousGroups = listOf(
                "../../evil/group",
                "..\\..\\evil\\group",
                "/etc/passwd",
                "group\u0000evil",
            )

            for ((i, malicious) in maliciousGroups.withIndex()) {
                server.enqueue(MockResponse().setBody(buildJsonArray {
                    add(overrideJsonObject(id = "trav-$i", group = malicious, date = "2026-12-14"))
                }.toString()))

                val overrides = client.overrides(malicious, WEEK_START, WEEK_END)
                assertEquals(listOf("trav-$i"), overrides.map { it.id })

                val expectedFile = File(cacheDir, URLEncoder.encode(malicious, "UTF-8") + ".json")
                assertTrue("Expected URLEncoder-encoded file for '$malicious'", expectedFile.exists())
                assertEquals(cacheDir.canonicalFile, expectedFile.parentFile?.canonicalFile)
                assertTrue(expectedFile.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator))
            }

            assertFalse(File(rootDir, "evil").exists())
            val allFilesUnderRoot = rootDir.walkTopDown().filter { it.isFile }.toList()
            assertEquals(maliciousGroups.size, allFilesUnderRoot.size)
            assertTrue(allFilesUnderRoot.all { it.parentFile?.canonicalFile == cacheDir.canonicalFile })
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun `SupabaseSchedule overridesOf skips network for empty groups and caps request at 20 groups`(): Unit = runBlocking {
        val client = supabase(cacheDir = null)
        assertTrue(client.overridesOf(emptyList(), WEEK_START, WEEK_END).isEmpty())
        assertEquals(0, server.requestCount)

        val twentyFiveGroups = (1..25).map { "GROUP-$it" }
        server.enqueue(MockResponse().setBody("[]"))
        assertTrue(client.overridesOf(twentyFiveGroups, WEEK_START, WEEK_END).isEmpty())

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/rest/v1/rpc/schedule_changes", req.path)
        assertEquals(TEST_API_KEY, req.getHeader("apikey"))
        val sentGroups = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
            .getValue("p_groups").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(20, sentGroups.size)
        assertEquals(twentyFiveGroups.take(20), sentGroups)
    }

    @Test
    fun `SupabaseSchedule enabled requires non-empty url and key`() {
        assertTrue(SupabaseSchedule(url = "https://example.supabase.co", key = "sb_publishable_123").enabled)
        assertFalse(SupabaseSchedule(url = "", key = "sb_publishable_123").enabled)
        assertFalse(SupabaseSchedule(url = "https://example.supabase.co", key = "").enabled)
        assertFalse(SupabaseSchedule(url = "", key = "").enabled)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun supabase(
        baseUrl: String = server.url("").toString().trimEnd('/'),
        key: String = TEST_API_KEY,
        cacheDir: File? = null,
    ) = SupabaseSchedule(
        url = baseUrl,
        key = key,
        http = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build(),
        cache = cacheDir,
    )

    private fun generateEcKeyPair(curve: String = "secp256r1"): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    private fun generateRsaKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun signDer(payload: String, privateKey: PrivateKey): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(payload.toByteArray(Charsets.UTF_8))
            sign()
        }

    private fun signRaw64(payload: String, privateKey: PrivateKey): ByteArray =
        derToRaw(signDer(payload, privateKey), componentBytes = 32)

    private fun derToRaw(der: ByteArray, componentBytes: Int): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte()) { "Not a DER SEQUENCE" }
        val seqLen = der[1].toInt() and 0xFF
        require(der.size == 2 + seqLen) { "Unexpected DER length: ${der.size} != ${2 + seqLen}" }

        var pos = 2
        fun readComponent(): ByteArray {
            require(der[pos] == 0x02.toByte()) { "Expected INTEGER tag at $pos" }
            val len = der[pos + 1].toInt() and 0xFF
            val start = pos + 2
            val end = start + len
            pos = end
            val trimmed = der.copyOfRange(start, end).dropWhile { it == 0.toByte() }.toByteArray()
            require(trimmed.size <= componentBytes) { "Component exceeds $componentBytes bytes: ${trimmed.size}" }
            val out = ByteArray(componentBytes)
            trimmed.copyInto(out, destinationOffset = componentBytes - trimmed.size)
            return out
        }

        val r = readComponent()
        val s = readComponent()
        require(pos == der.size) { "Trailing bytes in DER signature" }
        return r + s
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun validPayloadJson(
        group: String = GROUP_A,
        weekStart: String = WEEK_START.toString(),
        fetchedAt: String = FETCHED_AT,
        overridesJson: String = buildJsonArray {
            add(overrideJsonObject(id = "o1", group = group, date = weekStart, classroom = "К9"))
        }.toString(),
    ): String =
        """{"v":1,"group":"$group","weekStart":"$weekStart","fetchedAt":"$fetchedAt","data":{"events":{"0":[{"date":"14.12.2026","discipline":"Математика","startTime":"09:00","endTime":"10:20","groupType":"practice"}]}},"overrides":$overridesJson}"""

    private fun overrideJsonObject(
        id: String,
        group: String = GROUP_A,
        date: String = WEEK_START.toString(),
        startTime: String = "09:00",
        action: String = "change",
        classroom: String? = "К9",
        onlineUrl: String? = null,
    ) = buildJsonObject {
        put("id", id)
        put("group_name", group)
        put("date", date)
        put("start_time", startTime)
        put("action", action)
        if (classroom != null) put("classroom", classroom)
        if (onlineUrl != null) put("online_url", onlineUrl)
    }

    private companion object {
        const val GROUP_A = "ИОП-ИТ-26/1"
        const val GROUP_B = "ИОП-ИТ-26/2"
        const val FETCHED_AT = "2026-12-09T18:00:00.000Z"
        const val TEST_API_KEY = "sb_publishable_test_key"
        val WEEK_START: LocalDate = LocalDate.of(2026, 12, 14)
        val WEEK_END: LocalDate = WEEK_START.plusDays(6)
    }
}
