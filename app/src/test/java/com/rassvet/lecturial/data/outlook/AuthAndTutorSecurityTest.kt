package com.rassvet.lecturial.data.outlook

import com.rassvet.lecturial.model.TutorAccess
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Security tests for OAuth 2.0 PKCE ([Pkce], [MicrosoftAuth]) and PBKDF2 tutor access ([TutorAccess]).
 */
class AuthAndTutorSecurityTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun auth(
        clientId: String = "public-client-id",
        http: OkHttpClient = OkHttpClient(),
        now: () -> Long = { 1_000_000L },
    ): MicrosoftAuth = MicrosoftAuth(
        clientId = clientId,
        http = http,
        authority = server.url("/oauth").toString().trimEnd('/'),
        now = now,
    )

    // --- Pkce (RFC 7636) security ---

    @Test
    fun `PKCE challenge matches RFC 7636 Appendix B test vector`() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"

        val challenge = Pkce.challenge(verifier)

        assertEquals(expectedChallenge, challenge)
        assertEquals("Challenge must be deterministic", expectedChallenge, Pkce.challenge(verifier))
        assertNotEquals("Challenge must not equal plaintext verifier", verifier, challenge)
        assertTrue(BASE64URL_43.matches(challenge))
    }

    @Test
    fun `PKCE verifier produces 43-char unpadded URL-safe base64 and distinct random values`() {
        val verifiers = List(32) { Pkce.verifier() }

        for (verifier in verifiers) {
            assertEquals(43, verifier.length)
            assertTrue("Verifier must match unpadded base64url: $verifier", BASE64URL_43.matches(verifier))
            assertFalse('=' in verifier || '+' in verifier || '/' in verifier)
        }
        assertEquals("Verifiers must be distinct across calls", verifiers.size, verifiers.toSet().size)

        val challenges = verifiers.map(Pkce::challenge)
        assertTrue(challenges.all { BASE64URL_43.matches(it) })
        assertEquals("Distinct verifiers must yield distinct challenges", challenges.size, challenges.toSet().size)

        // Force 6-bit values 62 and 63 (0xFB / 0xFF) to prove URL-safe '-' and '_' are emitted without padding.
        val highBitRandom = object : SecureRandom() {
            override fun nextBytes(bytes: ByteArray) {
                for (i in bytes.indices) {
                    bytes[i] = if (i % 2 == 0) 0xFB.toByte() else 0xFF.toByte()
                }
            }
        }
        val deterministic = Pkce.verifier(highBitRandom)
        assertTrue(BASE64URL_43.matches(deterministic))
        assertTrue('-' in deterministic && '_' in deterministic)
    }

    // --- MicrosoftAuth OAuth 2.0 security ---

    @Test
    fun `authorizeUrl enforces PKCE S256 authorization code flow parameters`() {
        assertTrue(
            "Default OAuth authority must use HTTPS",
            MicrosoftAuth.AUTHORITY.startsWith("https://"),
        )

        val challenge = Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        val url = auth(clientId = "app-client-123").authorizeUrl(
            redirectUri = "com.rassvet.lecturial2://oauth",
            state = "opaque-csrf-state",
            codeChallenge = challenge,
        )
        val parsed = url.toHttpUrl()

        assertEquals("/oauth/authorize", parsed.encodedPath)
        assertNull(parsed.fragment)
        assertEquals(EXPECTED_AUTHORIZE_PARAMS, parsed.queryParameterNames)
        assertEquals("app-client-123", parsed.queryParameter("client_id"))
        assertEquals("code", parsed.queryParameter("response_type"))
        assertEquals("com.rassvet.lecturial2://oauth", parsed.queryParameter("redirect_uri"))
        assertEquals("query", parsed.queryParameter("response_mode"))
        assertEquals(MicrosoftAuth.SCOPES, parsed.queryParameter("scope"))
        assertEquals("opaque-csrf-state", parsed.queryParameter("state"))
        assertEquals(challenge, parsed.queryParameter("code_challenge"))
        assertEquals("S256", parsed.queryParameter("code_challenge_method"))
        assertEquals("select_account", parsed.queryParameter("prompt"))
    }

    @Test
    fun `authorizeUrl URL-encodes parameters to prevent OAuth parameter and fragment injection`() {
        val evilClientId = """cid&scope=Mail.ReadWrite#frag "q" 's'"""
        val evilRedirect = """com.rassvet.lecturial2://oauth?x=1&scope=Mail.ReadWrite#frag "q" 's'"""
        val evilState = """st&scope=Mail.ReadWrite#fragment space "double" 'single'"""
        val evilChallenge = """cc&code_challenge_method=plain&scope=Mail.ReadWrite#frag "q" 's'"""

        val url = auth(clientId = evilClientId).authorizeUrl(
            redirectUri = evilRedirect,
            state = evilState,
            codeChallenge = evilChallenge,
        )

        assertFalse("Raw '#' must be percent-encoded", '#' in url)
        assertFalse("Raw spaces must be encoded", ' ' in url)
        assertFalse("Raw double quotes must be percent-encoded", '"' in url)
        assertFalse("Raw single quotes must be percent-encoded", '\'' in url)
        assertFalse("Injected scope must not appear raw in query string", "&scope=Mail.ReadWrite" in url)
        assertFalse("Injected PKCE method must not appear raw", "&code_challenge_method=plain" in url)

        val parsed = url.toHttpUrl()
        assertNull("Encoded '#' must not create a URL fragment", parsed.fragment)
        assertEquals("No extra query parameters may be injected", EXPECTED_AUTHORIZE_PARAMS, parsed.queryParameterNames)
        for (name in EXPECTED_AUTHORIZE_PARAMS) {
            assertEquals("Parameter '$name' must appear exactly once", 1, parsed.queryParameterValues(name).size)
        }
        assertEquals(MicrosoftAuth.SCOPES, parsed.queryParameter("scope"))
        assertEquals("code", parsed.queryParameter("response_type"))
        assertEquals("S256", parsed.queryParameter("code_challenge_method"))
        assertEquals("select_account", parsed.queryParameter("prompt"))
        assertEquals(evilClientId, parsed.queryParameter("client_id"))
        assertEquals(evilRedirect, parsed.queryParameter("redirect_uri"))
        assertEquals(evilState, parsed.queryParameter("state"))
        assertEquals(evilChallenge, parsed.queryParameter("code_challenge"))
    }

    @Test
    fun `exchangeCode sends PKCE code_verifier in POST form body without client_secret`(): Unit = runBlocking {
        val verifier = Pkce.verifier()
        server.enqueue(
            MockResponse.Builder()
                .body("""{"access_token":"acc-1","refresh_token":"ref-1","expires_in":3600}""")
                .build(),
        )

        val tokens = auth(now = { 50_000L }).exchangeCode(
            code = "auth-code-xyz",
            redirectUri = "com.rassvet.lecturial2://oauth",
            codeVerifier = verifier,
        )

        val request = server.takeRequest()
        val rawBody = request.body!!.utf8()
        val params = parseFormBody(rawBody)

        assertEquals("POST", request.method)
        assertEquals("/oauth/token", request.url.encodedPath)
        assertTrue(
            "Token request must use form URL encoding",
            request.headers["Content-Type"].orEmpty().startsWith("application/x-www-form-urlencoded"),
        )
        assertFalse("Public PKCE client must never send client_secret", "client_secret" in params)
        assertFalse("client_secret must not appear anywhere in POST body", "client_secret" in rawBody)
        assertEquals(
            setOf("client_id", "scope", "grant_type", "code", "redirect_uri", "code_verifier"),
            params.keys,
        )
        assertEquals(listOf("public-client-id"), params["client_id"])
        assertEquals(listOf(MicrosoftAuth.SCOPES), params["scope"])
        assertEquals(listOf("authorization_code"), params["grant_type"])
        assertEquals(listOf("auth-code-xyz"), params["code"])
        assertEquals(listOf("com.rassvet.lecturial2://oauth"), params["redirect_uri"])
        assertEquals(listOf(verifier), params["code_verifier"])

        assertEquals(MicrosoftTokens("acc-1", "ref-1", 50_000L + (3600L - 60L) * 1000L), tokens)
    }

    @Test
    fun `exchangeCode form-encodes inputs to prevent token body parameter injection`(): Unit = runBlocking {
        val injectedCode = "c&client_secret=leaked&scope=Mail.ReadWrite"
        val injectedVerifier = "v&grant_type=client_credentials"
        server.enqueue(
            MockResponse.Builder()
                .body("""{"access_token":"acc","refresh_token":"ref","expires_in":3600}""")
                .build(),
        )

        auth().exchangeCode(injectedCode, "com.rassvet.lecturial2://oauth", injectedVerifier)

        val params = parseFormBody(server.takeRequest().body!!.utf8())
        assertFalse("client_secret" in params)
        assertEquals(listOf("authorization_code"), params["grant_type"])
        assertEquals(listOf(MicrosoftAuth.SCOPES), params["scope"])
        assertEquals(listOf(injectedCode), params["code"])
        assertEquals(listOf(injectedVerifier), params["code_verifier"])
    }

    @Test
    fun `refresh preserves existing refreshToken when omitted or blank and rotates when provided`(): Unit = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"access_token":"new-1","expires_in":1800}""").build())
        val keptWhenOmitted = auth(now = { 10_000L }).refresh("existing-refresh")

        val request = server.takeRequest()
        val rawBody = request.body!!.utf8()
        val params = parseFormBody(rawBody)
        assertEquals("POST", request.method)
        assertEquals("/oauth/token", request.url.encodedPath)
        assertFalse("client_secret" in params)
        assertFalse("code_verifier" in params)
        assertEquals(listOf("refresh_token"), params["grant_type"])
        assertEquals(listOf("existing-refresh"), params["refresh_token"])
        assertEquals("new-1", keptWhenOmitted.accessToken)
        assertEquals("existing-refresh", keptWhenOmitted.refreshToken)

        server.enqueue(
            MockResponse.Builder()
                .body("""{"access_token":"new-2","refresh_token":"","expires_in":1800}""")
                .build(),
        )
        val keptWhenEmpty = auth(now = { 10_000L }).refresh("existing-refresh")
        assertEquals("existing-refresh", keptWhenEmpty.refreshToken)

        server.enqueue(
            MockResponse.Builder()
                .body("""{"access_token":"new-3","refresh_token":"rotated-refresh","expires_in":1800}""")
                .build(),
        )
        val rotated = auth(now = { 10_000L }).refresh("existing-refresh")
        assertEquals("rotated-refresh", rotated.refreshToken)
    }

    @Test
    fun `token expiry applies 60-second early-expiry safety buffer and defaults expires_in to 3600`(): Unit = runBlocking {
        val nowMillis = 1_700_000_000_000L

        server.enqueue(MockResponse.Builder().body("""{"access_token":"a1","expires_in":900}""").build())
        val explicit = auth(now = { nowMillis }).exchangeCode("c", "com.rassvet.lecturial2://oauth", "v")
        assertEquals(nowMillis + (900L - 60L) * 1000L, explicit.expiresAtMillis)

        server.enqueue(MockResponse.Builder().body("""{"access_token":"a2"}""").build())
        val defaulted = auth(now = { nowMillis }).exchangeCode("c", "com.rassvet.lecturial2://oauth", "v")
        assertEquals(nowMillis + (3600L - 60L) * 1000L, defaulted.expiresAtMillis)

        server.enqueue(MockResponse.Builder().body("""{"access_token":"a3","expires_in":120}""").build())
        val refreshed = auth(now = { nowMillis }).refresh("r")
        assertEquals(nowMillis + (120L - 60L) * 1000L, refreshed.expiresAtMillis)
    }

    @Test
    fun `token errors throw MicrosoftAuthException with multiline error_description sanitized to first line`(): Unit = runBlocking {
        server.enqueue(
            MockResponse.Builder()
                .code(400)
                .body(
                    """{"error":"invalid_grant","error_description":"AADSTS70000: The provided grant is expired.\nTrace ID: secret-trace-123\nCorrelation ID: corr-456"}""",
                )
                .build(),
        )
        val lfFailure = runCatching {
            auth().exchangeCode("bad", "com.rassvet.lecturial2://oauth", "v")
        }.exceptionOrNull()
        assertTrue("Expected MicrosoftAuthException, got $lfFailure", lfFailure is MicrosoftAuthException)
        val authLf = lfFailure as MicrosoftAuthException
        assertEquals("invalid_grant", authLf.code)
        assertEquals("AADSTS70000: The provided grant is expired.", authLf.message)
        assertFalse('\n' in authLf.message.orEmpty() || "Trace ID" in authLf.message.orEmpty())

        server.enqueue(
            MockResponse.Builder()
                .code(400)
                .body(
                    """{"error":"interaction_required","error_description":"AADSTS50173: Fresh token needed.\r\nTrace ID: t-999\r\nTimestamp: 2026-12-10"}""",
                )
                .build(),
        )
        val crlfFailure = runCatching { auth().refresh("expired") }.exceptionOrNull()
        assertTrue("Expected MicrosoftAuthException, got $crlfFailure", crlfFailure is MicrosoftAuthException)
        val authCrlf = crlfFailure as MicrosoftAuthException
        assertEquals("interaction_required", authCrlf.code)
        assertEquals("AADSTS50173: Fresh token needed.", authCrlf.message)
        assertFalse('\r' in authCrlf.message.orEmpty() || '\n' in authCrlf.message.orEmpty())

        server.enqueue(MockResponse.Builder().code(400).body("""{"error":"access_denied"}""").build())
        val fallbackFailure = runCatching { auth().refresh("denied") }.exceptionOrNull()
        assertTrue(fallbackFailure is MicrosoftAuthException)
        val authFallback = fallbackFailure as MicrosoftAuthException
        assertEquals("access_denied", authFallback.code)
        assertTrue(authFallback.message.orEmpty().contains("access_denied"))
    }

    @Test
    fun `token endpoint throws IOException on invalid non-JSON response bodies`(): Unit = runBlocking {
        for (body in listOf("<html><body>502 Bad Gateway</body></html>", "", """["not-an-object"]""")) {
            server.enqueue(MockResponse.Builder().code(502).body(body).build())
            val failure = runCatching {
                auth().exchangeCode("c", "com.rassvet.lecturial2://oauth", "v")
            }.exceptionOrNull()
            assertTrue("Expected IOException for non-JSON body '$body', got $failure", failure is IOException)
            assertFalse("Non-JSON failure must not be treated as OAuth revocation", failure is MicrosoftAuthException)
        }
    }

    @Test
    fun `token endpoint without access_token fails with IOException`(): Unit = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"token_type":"Bearer","refresh_token":"R","expires_in":3600}""").build())
        val exchangeFailure = runCatching { auth().exchangeCode("c", "com.rassvet.lecturial2://oauth", "v") }.exceptionOrNull()
        assertTrue("got $exchangeFailure", exchangeFailure is IOException)
        server.enqueue(MockResponse.Builder().body("""{}""").build())
        val refreshFailure = runCatching { auth().refresh("R") }.exceptionOrNull()
        assertTrue("got $refreshFailure", refreshFailure is IOException)
    }

    @Test
    fun `token endpoint refuses empty or whitespace-only access_token`(): Unit = runBlocking {
        for (blank in listOf("", "   ")) {
            server.enqueue(MockResponse.Builder().body("""{"access_token":"$blank","refresh_token":"R"}""").build())
            val failure = runCatching { auth().exchangeCode("c", "com.rassvet.lecturial2://oauth", "v") }.exceptionOrNull()
            assertTrue("got $failure for <$blank>", failure is IOException)
        }
    }

    @Test
    fun `token endpoint wraps transport errors in IOException without triggering OAuth sign-out`(): Unit = runBlocking {
        val failingHttp = OkHttpClient.Builder()
            .addInterceptor { throw IOException("simulated offline") }
            .build()

        val failure = runCatching {
            auth(http = failingHttp).refresh("R")
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertFalse(failure is MicrosoftAuthException)
        assertTrue(failure?.cause is IOException)
    }

    // --- TutorAccess PBKDF2-HMAC-SHA256 security ---

    @Test
    fun `TutorAccess XOR masking matches SHA-256 of Lecturial 2 tutors domain string`() {
        val mask = MessageDigest.getInstance("SHA-256").digest("Lecturial 2 / tutors".toByteArray(Charsets.UTF_8))
        assertEquals(32, mask.size)

        val unmaskedSalt = ByteArray(MASKED_SECRET_SALT.size) { i ->
            (MASKED_SECRET_SALT[i].toInt() xor mask[16 + i].toInt()).toByte()
        }
        val unmaskedHash = ByteArray(MASKED_SECRET_HASH.size) { i ->
            (MASKED_SECRET_HASH[i].toInt() xor mask[i].toInt()).toByte()
        }

        assertArrayEquals("Salt must be masked with mask bytes 16..31", TEST_SALT, unmaskedSalt)
        assertEquals("Hash must be masked with mask bytes 0..31", EXPECTED_SECRET_HASH_HEX, unmaskedHash.toHex())
        assertFalse("Masked salt must not equal raw salt", MASKED_SECRET_SALT.contentEquals(TEST_SALT))
        assertFalse("Masked hash must not equal raw hash", MASKED_SECRET_HASH.contentEquals(unmaskedHash))
    }

    @Test
    fun `TutorAccess derive matches PBKDF2-HMAC-SHA256 vectors and separates UTF-8, NUL, and salt`() {
        val rfc7914 = TutorAccess.derive("passwd", "salt".toByteArray(Charsets.UTF_8), 1)
        assertEquals(32, rfc7914.size)
        assertEquals("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc", rfc7914.toHex())

        val secret = TutorAccess.derive("secret", TEST_SALT, 1)
        val unicode = TutorAccess.derive("секрет", TEST_SALT, 1)
        val empty = TutorAccess.derive("", TEST_SALT, 1)
        val nulOnly = TutorAccess.derive("\u0000", TEST_SALT, 1)
        val interiorNul = TutorAccess.derive("sec\u0000ret", TEST_SALT, 1)
        val trailingNulPayload = TutorAccess.derive("secret\u0000x", TEST_SALT, 1)
        val differentSalt = TutorAccess.derive("secret", ByteArray(16) { (0x20 + it).toByte() }, 1)

        assertEquals("3559e7d78221a5f3cb2c5526b369e472083a8847cef957893f4d04826fa0da21", unicode.toHex())
        assertEquals("6964738d6192de01d18236318e6b6c175b5cdadbb9a1f113daa1bb3e5496a3a9", empty.toHex())
        assertFalse(secret.contentEquals(unicode))
        assertFalse(secret.contentEquals(empty))
        assertFalse(secret.contentEquals(nulOnly))
        assertFalse("Interior NUL must not match secret", secret.contentEquals(interiorNul))
        assertFalse("NUL-terminated payload must not truncate to secret", secret.contentEquals(trailingNulPayload))
        assertFalse("Different salts must yield different keys", secret.contentEquals(differentSalt))
    }

    @Test
    fun `TutorAccess check verifies masked PBKDF2 entry and trims surrounding whitespace`() {
        val entries = listOf(secretTutorFixture())

        assertEquals("t-sec", TutorAccess.check("secret", entries))
        assertEquals("t-sec", TutorAccess.check("  secret  ", entries))
        assertNull(TutorAccess.check("secret", emptyList()))
    }

    @Test
    fun `TutorAccess check trims Unicode NBSP consistently with Python strip`() {
        // EMPIRICAL CHARACTERIZATION (v1.15.2 untouched engine): TutorAccess.kt:42 calls Kotlin's
        // CharSequence.trim() (Character.isWhitespace || Character.isSpaceChar, unlike Java String.trim()),
        // so surrounding NBSP (U+00A0) is stripped, matching tools/tutor_code.py's Python str.strip().
        val entries = listOf(secretTutorFixture())

        assertEquals("t-sec", TutorAccess.check("\u00a0secret\u00a0", entries))
    }

    @Test
    fun `TutorAccess check rejects wrong, empty, NUL-byte, and Unicode non-ASCII codes`() {
        val entries = listOf(secretTutorFixture())

        assertNull("Wrong code must be rejected", TutorAccess.check("wrong-secret", entries))
        assertNull("Empty string must be rejected", TutorAccess.check("", entries))
        // Note: in RFC 2104 HMAC-SHA256, keys < 64 bytes are zero-padded, so a trailing bare NUL equals the key;
        // "secret\u0000x" verifies NUL is handled safely without C-style string truncation back to "secret".
        assertNull("NUL-byte payload must be rejected", TutorAccess.check("secret\u0000x", entries))
        assertNull("Unicode non-ASCII code must be rejected", TutorAccess.check("секрет-код", entries))
    }

    @Test
    fun `TutorAccess isActive keeps listed tutor active and permanently revokes shared and unknown IDs`() {
        assertEquals("shared", TutorAccess.SHARED)
        assertFalse("Old shared tutor code must remain permanently revoked", TutorAccess.isActive(TutorAccess.SHARED))
        assertTrue("Active tutor entry 't1' must be recognized", TutorAccess.isActive("t1"))
        assertFalse("Unknown tutor ID must not be active", TutorAccess.isActive("nonexistent"))
        assertFalse("Empty tutor ID must not be active", TutorAccess.isActive(""))
        assertFalse("Whitespace-padded tutor ID must not match", TutorAccess.isActive(" t1 "))
    }

    private fun secretTutorFixture() = TutorAccess.Tutor(
        id = "t-sec",
        maskedHash = MASKED_SECRET_HASH.copyOf(),
        maskedSalt = MASKED_SECRET_SALT.copyOf(),
    )

    private fun parseFormBody(raw: String): Map<String, List<String>> {
        if (raw.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, MutableList<String>>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            val key = URLDecoder.decode(if (eq >= 0) pair.substring(0, eq) else pair, "UTF-8")
            val value = URLDecoder.decode(if (eq >= 0) pair.substring(eq + 1) else "", "UTF-8")
            result.getOrPut(key) { mutableListOf() }.add(value)
        }
        return result
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        val BASE64URL_43 = Regex("^[A-Za-z0-9_-]{43}$")
        val EXPECTED_AUTHORIZE_PARAMS = setOf(
            "client_id",
            "response_type",
            "redirect_uri",
            "response_mode",
            "scope",
            "state",
            "code_challenge",
            "code_challenge_method",
            "prompt",
        )

        // Independent PBKDF2-HMAC-SHA256("secret", salt=0x10..0x1f, iterations=210_000, dkLen=32)
        // masked with SHA-256("Lecturial 2 / tutors") (hash XOR mask[0..31], salt XOR mask[16..31]).
        val TEST_SALT = ByteArray(16) { (0x10 + it).toByte() }
        const val EXPECTED_SECRET_HASH_HEX = "7357dfc7868cce04c94c5fdf3e80c12ecb31c1772db6d718ac640e66df8e8a81"
        val MASKED_SECRET_HASH = byteArrayOf(
            -120, -94, -72, -30, -41, 42, -102, 34,
            -100, 98, -90, -55, 1, 67, 72, -101,
            -77, 79, 26, -33, -46, 78, -71, 22,
            -79, 49, -73, -119, 29, -63, -66, 53,
        )
        val MASKED_SECRET_SALT = byteArrayOf(
            104, 111, -55, -69, -21, -19, 120, 25,
            5, 76, -93, -12, -34, 82, 42, -85,
        )
    }
}
