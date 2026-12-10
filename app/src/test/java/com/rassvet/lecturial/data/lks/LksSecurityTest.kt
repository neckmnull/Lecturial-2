package com.rassvet.lecturial.data.lks

import com.rassvet.lecturial.model.LksDiscipline
import com.rassvet.lecturial.model.LksMark
import com.rassvet.lecturial.model.LksNews
import com.rassvet.lecturial.model.LksNotification
import com.rassvet.lecturial.model.LksSemester
import com.rassvet.lecturial.model.LksSnapshot
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.security.Principal
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Security and adversarial hardening tests for [LksClient], its `SessionJar`,
 * [LksThrottledException], [lksRefreshWaitMillis], and [LksSnapshot] JSON serialization.
 */
class LksSecurityTest {

    // --------------------------------------------------------- SessionJar cookie defenses

    @Test
    fun `request to lks origin sends session and xsrf cookies`() = withLoopbackServer { server, baseClient, observed ->
        server.enqueue(htmlResponse(validDashboardHtml()))
        server.enqueue(htmlResponse(validJournalHtml()))
        server.enqueue(htmlResponse(validTrajectoryHtml()))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        val snapshot = runBlocking { client.snapshot(nowMillis = 100L) }

        assertEquals(100L, snapshot.loadedAtMillis)
        assertEquals(3, observed.size)
        assertEquals("https://lks.siriusuniversity.ru/dashboard", observed[0].url)
        assertTrue(observed[0].cookie.orEmpty().contains("session=TOPSECRET"))
        assertTrue(observed[0].cookie.orEmpty().contains("xsrf=TOKEN"))

        val dashboardReq = server.takeRequest()
        assertEquals("/dashboard", dashboardReq.target)
        assertTrue(dashboardReq.headers["Cookie"].orEmpty().contains("session=TOPSECRET"))
        assertTrue(dashboardReq.headers["Cookie"].orEmpty().contains("xsrf=TOKEN"))

        observed.drop(1).forEach { req ->
            assertTrue(req.cookie.orEmpty().contains("session=TOPSECRET"))
            assertTrue(req.cookie.orEmpty().contains("xsrf=TOKEN"))
        }
    }

    @Test
    fun `302 redirect to foreign https host strips all cookies`() = withLoopbackServer { server, baseClient, observed ->
        server.enqueue(redirectResponse("https://evil.example.com/steal"))
        server.enqueue(htmlResponse("<html><body>attacker page</body></html>"))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        assertThrows(IOException::class.java) {
            runBlocking { client.snapshot() }
        }

        assertEquals(2, observed.size)
        assertEquals("https://lks.siriusuniversity.ru/dashboard", observed[0].url)
        assertTrue(observed[0].cookie.orEmpty().contains("session=TOPSECRET"))

        val redirected = observed[1]
        assertEquals("https://evil.example.com/steal", redirected.url)
        assertNull("Foreign host must not receive any Cookie header", redirected.cookie)
        assertFalse(redirected.cookie.orEmpty().contains("TOPSECRET"))
        assertFalse(redirected.cookie.orEmpty().contains("TOKEN"))

        server.takeRequest() // initial /dashboard
        val wireRedirect = server.takeRequest()
        assertEquals("/steal", wireRedirect.target)
        assertEquals("evil.example.com", wireRedirect.headers["Host"])
        assertNull("Wire request to foreign host must not carry Cookie header", wireRedirect.headers["Cookie"])
    }

    @Test
    fun `302 redirect to subdomain strips all cookies`() = withLoopbackServer { server, baseClient, observed ->
        server.enqueue(redirectResponse("https://sub.lks.siriusuniversity.ru/steal"))
        server.enqueue(htmlResponse("<html><body>subdomain</body></html>"))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        assertThrows(IOException::class.java) {
            runBlocking { client.snapshot() }
        }

        assertEquals(2, observed.size)
        assertEquals("https://sub.lks.siriusuniversity.ru/steal", observed[1].url)
        assertNull("Host-only cookies must never be sent to subdomains", observed[1].cookie)
    }

    @Test
    fun `302 redirect to suffix-spoofed host strips all cookies`() = withLoopbackServer { server, baseClient, observed ->
        server.enqueue(redirectResponse("https://lks.siriusuniversity.ru.evil.com/steal"))
        server.enqueue(htmlResponse("<html><body>spoof</body></html>"))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        assertThrows(IOException::class.java) {
            runBlocking { client.snapshot() }
        }

        assertEquals(2, observed.size)
        assertEquals("https://lks.siriusuniversity.ru.evil.com/steal", observed[1].url)
        assertNull("Suffix-spoofed host must not receive cookies", observed[1].cookie)
    }

    @Test
    fun `302 redirect downgrading https to http on same host strips all cookies`() = withLoopbackServer { server, baseClient, observed ->
        server.enqueue(redirectResponse("http://lks.siriusuniversity.ru/downgrade"))
        server.enqueue(htmlResponse("<html><body>plaintext</body></html>"))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        assertThrows(IOException::class.java) {
            runBlocking { client.snapshot() }
        }

        assertEquals(2, observed.size)
        assertEquals("https://lks.siriusuniversity.ru/dashboard", observed[0].url)
        assertTrue(observed[0].cookie.orEmpty().contains("session=TOPSECRET"))

        val downgraded = observed[1]
        assertEquals("http://lks.siriusuniversity.ru/downgrade", downgraded.url)
        assertNull("Secure cookies must never be sent over plaintext HTTP downgrade", downgraded.cookie)
        assertFalse(downgraded.cookie.orEmpty().contains("TOPSECRET"))
        assertFalse(downgraded.cookie.orEmpty().contains("TOKEN"))

        server.takeRequest()
        val wireDowngrade = server.takeRequest()
        assertEquals("/downgrade", wireDowngrade.target)
        assertNull("Plaintext HTTP wire request must carry no Cookie header", wireDowngrade.headers["Cookie"])
    }

    @Test
    fun `Set-Cookie from foreign https host never poisons client cookieHeader`() = withLoopbackServer { server, baseClient, _ ->
        server.enqueue(redirectResponse("https://evil.example.com/poison"))
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html")
                .addHeader("Set-Cookie", "session=POISONED; Path=/; Secure; HttpOnly")
                .addHeader("Set-Cookie", "injected=EVIL; Path=/; Secure")
                .body("<html><body>poison</body></html>")
                .build(),
        )

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        runCatching { runBlocking { client.snapshot() } }

        assertTrue(client.cookieHeader.contains("session=TOPSECRET"))
        assertTrue(client.cookieHeader.contains("xsrf=TOKEN"))
        assertFalse("Foreign host Set-Cookie must never overwrite session", client.cookieHeader.contains("POISONED"))
        assertFalse("Foreign host Set-Cookie must never inject new cookies", client.cookieHeader.contains("EVIL"))
    }

    @Test
    fun `Set-Cookie from plaintext http same host never poisons client cookieHeader`() = withLoopbackServer { server, baseClient, _ ->
        server.enqueue(redirectResponse("http://lks.siriusuniversity.ru/downgrade"))
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html")
                .addHeader("Set-Cookie", "session=POISONED; Path=/")
                .addHeader("Set-Cookie", "xsrf=POISONED; Path=/")
                .body("<html><body>http</body></html>")
                .build(),
        )

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        runCatching { runBlocking { client.snapshot() } }

        assertTrue(client.cookieHeader.contains("session=TOPSECRET"))
        assertTrue(client.cookieHeader.contains("xsrf=TOKEN"))
        assertFalse("Plaintext HTTP Set-Cookie must never overwrite session", client.cookieHeader.contains("POISONED"))
    }

    @Test
    fun `Set-Cookie from subdomain never poisons client cookieHeader`() = withLoopbackServer { server, baseClient, _ ->
        server.enqueue(redirectResponse("https://sub.lks.siriusuniversity.ru/poison"))
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html")
                .addHeader("Set-Cookie", "session=POISONED; Domain=siriusuniversity.ru; Path=/; Secure")
                .body("<html><body>subdomain</body></html>")
                .build(),
        )

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        runCatching { runBlocking { client.snapshot() } }

        assertTrue(client.cookieHeader.contains("session=TOPSECRET"))
        assertFalse("Subdomain Set-Cookie must never overwrite lks session", client.cookieHeader.contains("POISONED"))
    }

    @Test
    fun `Set-Cookie from https lks origin rotates session cookie and updates subsequent requests`() = withLoopbackServer { server, baseClient, observed ->
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html")
                .addHeader("Set-Cookie", "session=ROTATED; Secure; HttpOnly")
                .body(validDashboardHtml())
                .build(),
        )
        server.enqueue(htmlResponse(validJournalHtml()))
        server.enqueue(htmlResponse(validTrajectoryHtml()))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        runBlocking { client.snapshot(nowMillis = 42L) }

        assertTrue("Rotated session must be reflected in cookieHeader", client.cookieHeader.contains("session=ROTATED"))
        assertTrue("Untouched cookies must be preserved", client.cookieHeader.contains("xsrf=TOKEN"))
        assertFalse("Old session token must be replaced", client.cookieHeader.contains("TOPSECRET"))

        assertEquals(3, observed.size)
        assertTrue(observed[0].cookie.orEmpty().contains("session=TOPSECRET"))
        assertTrue("Subsequent /journal/list request must send rotated cookie", observed[1].cookie.orEmpty().contains("session=ROTATED"))
        assertTrue("Subsequent /student/trajectory request must send rotated cookie", observed[2].cookie.orEmpty().contains("session=ROTATED"))
    }

    @Test
    fun `a rotated cookie without Secure is still kept Secure`() = withLoopbackServer { server, baseClient, observed ->
        // EMPIRICAL FINDING (v1.15.2 untouched engine): LksClient.kt:135 stores rotated cookies verbatim
        // without re-enforcing .secure()/.hostOnlyDomain(...) (unlike init at L128), so a rotated cookie
        // omitting `; Secure` matches plaintext http://lks.siriusuniversity.ru on a later downgrade redirect.
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .addHeader("Set-Cookie", "session=ROTATED_INSECURE; Path=/; HttpOnly")
                .body(validDashboardHtml())
                .build(),
        )
        server.enqueue(redirectResponse("http://lks.siriusuniversity.ru/downgrade"))
        server.enqueue(htmlResponse("<html><body>plaintext</body></html>"))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        assertThrows(IOException::class.java) {
            runBlocking { client.snapshot() }
        }

        assertEquals(3, observed.size)
        assertEquals("http://lks.siriusuniversity.ru/downgrade", observed[2].url)
        assertNull("a rotated cookie is stored Secure: never sent over http", observed[2].cookie)
        assertFalse("Init-time secure xsrf cookie remains protected on HTTP", observed[2].cookie.orEmpty().contains("TOKEN"))
    }

    @Test
    fun `Set-Cookie with Max-Age=0 removes the cookie`() = withLoopbackServer { server, baseClient, observed ->
        // EMPIRICAL FINDING (v1.15.2 untouched engine): LksClient.kt:135 puts expired cookies (Max-Age=0)
        // into cookies[name] instead of evicting them, and OkHttp Cookie.matches(url) at L139 does not
        // check expiresAt, so expired cookies remain in cookieHeader and continue being sent.
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .addHeader("Set-Cookie", "session=DELETED; Max-Age=0; Path=/; Secure")
                .body(validDashboardHtml())
                .build(),
        )
        server.enqueue(htmlResponse(validJournalHtml()))
        server.enqueue(htmlResponse(validTrajectoryHtml()))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        runBlocking { client.snapshot() }

        // Max-Age=0 deletes the cookie
        assertFalse(client.cookieHeader.contains("session="))
        assertEquals(3, observed.size)
        assertFalse(observed[1].cookie.orEmpty().contains("session="))
    }

    @Test
    fun `302 redirect to a foreign https host is treated as signed out`() = withLoopbackServer { server, baseClient, observed ->
        // EMPIRICAL FINDING (v1.15.2 untouched engine): LksClient.kt:73 checks only
        // response.request.url.encodedPath.startsWith("/login") and does not verify final host/https;
        // SessionJar still strips all cookies, but spoofed Livewire markup from a redirected foreign host
        // is parsed into LksSnapshot.
        val spoofedDashboard = """
            <html><body>
            ${component(
                "user-notifications-menu",
                "{}",
                """1 <div wire:click="openNotification('evil-1')"><div>Поддельное уведомление</div><div>Фейк</div><div>10.12.2026</div></div>""",
            )}
            <a href="/news/show/777"><span>Фейковая новость</span> 2026-12-10 Подробнее</a>
            </body></html>
        """.trimIndent()
        server.enqueue(redirectResponse("https://evil.example.com/phish"))
        server.enqueue(htmlResponse(spoofedDashboard))
        server.enqueue(htmlResponse(validJournalHtml()))
        server.enqueue(htmlResponse(validTrajectoryHtml()))

        val client = LksClient("session=TOPSECRET; xsrf=TOKEN", baseClient)
        // a page that ended on another host is not the cabinet: nothing from it is parsed
        assertThrows(LksSignedOutException::class.java) { runBlocking { client.snapshot(nowMillis = 77L) } }

        assertEquals(2, observed.size)
        assertEquals("https://evil.example.com/phish", observed[1].url)
        assertNull("SessionJar still blocks cookie exfiltration to foreign host", observed[1].cookie)
    }

    @Test
    fun `initial cookie header preserves equals padding and ignores malformed segments`() = withLoopbackServer { server, baseClient, observed ->
        server.enqueue(htmlResponse(validDashboardHtml()))
        server.enqueue(htmlResponse(validJournalHtml()))
        server.enqueue(htmlResponse(validTrajectoryHtml()))

        val client = LksClient("  session=TOP=SECRET== ; ; xsrf=TOKEN ; stray_without_equals ", baseClient)
        assertEquals("session=TOP=SECRET==; xsrf=TOKEN", client.cookieHeader)

        runBlocking { client.snapshot() }
        assertTrue(observed[0].cookie.orEmpty().contains("session=TOP=SECRET=="))
        assertTrue(observed[0].cookie.orEmpty().contains("xsrf=TOKEN"))
    }

    // --------------------------------------------------------- LksThrottledException overflow & clamping

    @Test
    fun `LksThrottledException clamps any large Retry-After to 1h`() {
        // Non-overflowing large values clamp properly to LKS_MAX_BLOCK_MILLIS (3_600_000L).
        val nonOverflowLarge = listOf(
            Long.MAX_VALUE / 1000L,
            999_999_999L,
            3601L,
            3600L,
        )
        nonOverflowLarge.forEach { seconds ->
            assertEquals(
                "retryAfterSeconds=$seconds must clamp to LKS_MAX_BLOCK_MILLIS",
                LKS_MAX_BLOCK_MILLIS,
                LksThrottledException(seconds).waitMillis,
            )
        }

        // EMPIRICAL FINDING (v1.15.2 untouched engine): LksClient.kt:30 computes
        // ((retryAfterSeconds ?: 300L) * 1000L).coerceIn(60_000L, LKS_MAX_BLOCK_MILLIS) without
        // clamping seconds before multiplying by 1000L. Inputs > Long.MAX_VALUE / 1000 overflow
        // signed 64-bit Long to negative values (e.g. Long.MAX_VALUE * 1000L == -1000L), which
        // then clamp to the 60_000L floor instead of LKS_MAX_BLOCK_MILLIS (3_600_000L).
        val overflowingInputs = listOf(
            Long.MAX_VALUE,
            Long.MAX_VALUE / 500,
            Long.MAX_VALUE / 1000L + 1L,
        )
        overflowingInputs.forEach { seconds ->
            val wait = LksThrottledException(seconds).waitMillis
            assertEquals("seconds are clamped before *1000: no overflow for $seconds", LKS_MAX_BLOCK_MILLIS, wait)
        }
    }

    @Test
    fun `LksThrottledException clamps small zero negative and Long MIN_VALUE to 60 seconds`() {
        val smallInputs = listOf(60L, 59L, 1L, 0L, -1L, -100L, Long.MIN_VALUE)
        smallInputs.forEach { seconds ->
            val wait = LksThrottledException(seconds).waitMillis
            assertEquals("retryAfterSeconds=$seconds must clamp to 60_000L", 60_000L, wait)
        }
    }

    @Test
    fun `LksThrottledException defaults to five minutes on null and preserves in-range values`() {
        assertEquals(300_000L, LksThrottledException(null).waitMillis)
        assertEquals(61_000L, LksThrottledException(61L).waitMillis)
        assertEquals(300_000L, LksThrottledException(300L).waitMillis)
        assertEquals(1_800_000L, LksThrottledException(1800L).waitMillis)
        assertEquals(3_599_000L, LksThrottledException(3599L).waitMillis)

        val allCases = listOf(
            Long.MAX_VALUE,
            Long.MAX_VALUE / 500,
            999_999_999L,
            3600L,
            60L,
            1L,
            0L,
            -100L,
            Long.MIN_VALUE,
            null,
        )
        allCases.forEach { seconds ->
            val wait = LksThrottledException(seconds).waitMillis
            assertTrue(
                "waitMillis=$wait for retryAfterSeconds=$seconds must be in 60_000..$LKS_MAX_BLOCK_MILLIS",
                wait in 60_000L..LKS_MAX_BLOCK_MILLIS,
            )
        }
    }

    @Test
    fun `HTTP 429 Retry-After header clamps extreme negative overflow and non-numeric values safely`() {
        fun throttledWait(retryAfterHeader: String?): Long {
            val client = LksClient(
                "session=abc",
                OkHttpClient.Builder().addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .apply { retryAfterHeader?.let { header("Retry-After", it) } }
                        .body("".toResponseBody("text/html".toMediaType()))
                        .build()
                }.build(),
            )
            val failure = assertThrows(LksThrottledException::class.java) {
                runBlocking { client.snapshot() }
            }
            return failure.waitMillis
        }

        // Huge Retry-After values clamp to the 1 h maximum (no Long overflow).
        assertEquals(LKS_MAX_BLOCK_MILLIS, throttledWait(Long.MAX_VALUE.toString()))
        assertEquals(LKS_MAX_BLOCK_MILLIS, throttledWait((Long.MAX_VALUE / 500).toString()))
        assertEquals(LKS_MAX_BLOCK_MILLIS, throttledWait("999999999"))
        assertEquals(300_000L, throttledWait("99999999999999999999999999"))
        assertEquals(60_000L, throttledWait("-100"))
        assertEquals(60_000L, throttledWait("0"))
        assertEquals(300_000L, throttledWait(null))
    }

    // --------------------------------------------------------- lksRefreshWaitMillis security

    @Test
    fun `lksRefreshWaitMillis enforces manual and automatic intervals`() {
        val now = 1_700_000_000_000L
        val manual = 60_000L
        val auto = 300_000L

        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = 0L, blockedUntil = 0L, minInterval = manual))
        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = 0L, blockedUntil = 0L, minInterval = auto))

        assertEquals(manual, lksRefreshWaitMillis(now = now, lastAttempt = now, blockedUntil = 0L, minInterval = manual))
        assertEquals(40_000L, lksRefreshWaitMillis(now = now, lastAttempt = now - 20_000L, blockedUntil = 0L, minInterval = manual))
        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = now - manual, blockedUntil = 0L, minInterval = manual))

        assertEquals(auto, lksRefreshWaitMillis(now = now, lastAttempt = now, blockedUntil = 0L, minInterval = auto))
        assertEquals(240_000L, lksRefreshWaitMillis(now = now, lastAttempt = now - 60_000L, blockedUntil = 0L, minInterval = auto))
        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = now - auto, blockedUntil = 0L, minInterval = auto))
    }

    @Test
    fun `lksRefreshWaitMillis lets active 429 block override shorter refresh interval`() {
        val now = 1_700_000_000_000L
        val manual = 60_000L
        val auto = 300_000L

        assertEquals(
            600_000L,
            lksRefreshWaitMillis(now = now, lastAttempt = now - 30_000L, blockedUntil = now + 600_000L, minInterval = manual),
        )
        assertEquals(
            120_000L,
            lksRefreshWaitMillis(now = now, lastAttempt = now - auto, blockedUntil = now + 120_000L, minInterval = auto),
        )
        // Expired block does not stall refresh.
        assertEquals(
            0L,
            lksRefreshWaitMillis(now = now, lastAttempt = now - manual, blockedUntil = now - 1L, minInterval = manual),
        )
        // Shorter block never weakens a longer active minInterval.
        assertEquals(
            manual,
            lksRefreshWaitMillis(now = now, lastAttempt = now, blockedUntil = now + 10_000L, minInterval = manual),
        )
    }

    @Test
    fun `lksRefreshWaitMillis resists backward clock manipulation`() {
        val now = 1_700_000_000_000L
        val manual = 60_000L

        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = now + 1L, blockedUntil = 0L, minInterval = manual))
        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = now + 86_400_000L, blockedUntil = 0L, minInterval = manual))
        assertEquals(0L, lksRefreshWaitMillis(now = now, lastAttempt = Long.MAX_VALUE, blockedUntil = 0L, minInterval = manual))

        // Clock moved back still respects a legitimate active 429 block within bounds.
        assertEquals(
            120_000L,
            lksRefreshWaitMillis(now = now, lastAttempt = now + 86_400_000L, blockedUntil = now + 120_000L, minInterval = manual),
        )
    }

    @Test
    fun `lksRefreshWaitMillis ignores absurd future blockedUntil past LKS_MAX_BLOCK_MILLIS`() {
        val now = 1_700_000_000_000L
        val manual = 60_000L

        // Exact max boundary is honored.
        assertEquals(
            LKS_MAX_BLOCK_MILLIS,
            lksRefreshWaitMillis(now = now, lastAttempt = 0L, blockedUntil = now + LKS_MAX_BLOCK_MILLIS, minInterval = manual),
        )
        // 1 ms beyond max boundary is ignored.
        assertEquals(
            0L,
            lksRefreshWaitMillis(now = now, lastAttempt = 0L, blockedUntil = now + LKS_MAX_BLOCK_MILLIS + 1L, minInterval = manual),
        )
        // Days ahead or Long.MAX_VALUE are ignored.
        assertEquals(
            0L,
            lksRefreshWaitMillis(now = now, lastAttempt = 0L, blockedUntil = now + 7 * 24 * 60 * 60 * 1000L, minInterval = manual),
        )
        assertEquals(
            0L,
            lksRefreshWaitMillis(now = now, lastAttempt = 0L, blockedUntil = Long.MAX_VALUE, minInterval = manual),
        )
        // Normal minInterval still applies when an absurd future blockedUntil is discarded.
        assertEquals(
            50_000L,
            lksRefreshWaitMillis(now = now, lastAttempt = now - 10_000L, blockedUntil = now + LKS_MAX_BLOCK_MILLIS + 1L, minInterval = manual),
        )
    }

    // --------------------------------------------------------- HTML / Livewire / XSS input hardening

    @Test
    fun `malformed JSON in wire initial-data degrades to empty lists without crashing`() {
        val pages = mapOf(
            "/dashboard" to """<html><body><div wire:initial-data="{not valid json"></div></body></html>""",
            "/journal/list" to """<html><body><div wire:initial-data="{broken"></div><div wire:initial-data="{&quot;fingerprint&quot;:&quot;wrong-type&quot;,&quot;serverMemo&quot;:123}"></div></body></html>""",
            "/student/trajectory" to """<html><body><div wire:initial-data="[1,2,3]"></div></body></html>""",
        )

        val snapshot = runBlocking { stubClient(pages).snapshot(nowMillis = 5L) }
        assertTrue(snapshot.marks.isEmpty())
        assertTrue(snapshot.semesters.isEmpty())
        assertTrue(snapshot.notifications.isEmpty())
        assertTrue(snapshot.news.isEmpty())
        assertEquals(0, snapshot.unreadNotifications)
    }

    @Test
    fun `multiple wire initial-data components skip malformed first component and parse valid second`() {
        val pages = mapOf(
            "/dashboard" to validDashboardHtml(),
            "/journal/list" to """
                <html><body>
                <div wire:id="bad" wire:initial-data="{corrupt json!!!"></div>
                ${validJournalHtml()}
                </body></html>
            """.trimIndent(),
            "/student/trajectory" to """
                <html><body>
                <div wire:id="bad" wire:initial-data="not-json-at-all"></div>
                ${validTrajectoryHtml()}
                </body></html>
            """.trimIndent(),
        )

        val snapshot = runBlocking { stubClient(pages).snapshot(nowMillis = 9L) }
        assertEquals(1, snapshot.marks.size)
        assertEquals("m1", snapshot.marks.single().id)
        assertEquals(5, snapshot.marks.single().grade)
        assertEquals(1, snapshot.semesters.size)
        assertEquals("Физика", snapshot.semesters.single().disciplines.single().name)
    }

    @Test
    fun `script style and event-handler tags inside notifications and news are stripped by jsoup`() {
        val dashboard = """
            <html><body>
            ${component(
                "user-notifications-menu",
                "{}",
                """
                <script>999</script> 2
                <div wire:click="openNotification('n1')">
                    <script>alert('xss1')</script>
                    <style>.evil{display:none}</style>
                    <div>Безопасный заголовок</div>
                    <div>Безопасный текст</div>
                    <div>02.11.2026</div>
                </div>
                <div wire:click="openNotification('n2')">
                    <div><script>alert('xss2')</script>Вложенный</div>
                    <div>Текст без скрипта</div>
                    <div>03.11.2026</div>
                </div>
                """.trimIndent(),
            )}
            <a href="/news/show/15"><script>alert('news-xss')</script><style>body{display:none}</style><img src="x" onerror="alert(1)"><span>Важное объявление</span> 2026-11-01 Подробнее</a>
            <a href="/news/show/16"><script>alert('only-script')</script> 2026-11-01 Подробнее</a>
            </body></html>
        """.trimIndent()

        val pages = mapOf(
            "/dashboard" to dashboard,
            "/journal/list" to validJournalHtml(),
            "/student/trajectory" to validTrajectoryHtml(),
        )

        val snapshot = runBlocking { stubClient(pages).snapshot() }

        assertEquals(2, snapshot.unreadNotifications)
        assertEquals(2, snapshot.notifications.size)
        val first = snapshot.notifications[0]
        assertEquals(LksNotification("n1", "Безопасный заголовок", "Безопасный текст", "02.11.2026"), first)

        snapshot.notifications.forEach { n ->
            val combined = "${n.title}|${n.text}|${n.time}"
            assertFalse("Notification must not retain <script> tags: $combined", combined.contains("<script", ignoreCase = true))
            assertFalse("Notification must not retain script payload: $combined", combined.contains("alert("))
            assertFalse("Notification must not retain style rules: $combined", combined.contains("display:none"))
        }

        // News 16 contained only <script> + date + "Подробнее", so it is dropped; only news 15 survives.
        val newsItem = snapshot.news.single()
        assertEquals(LksNews("15", "Важное объявление", "2026-11-01"), newsItem)
        assertFalse(newsItem.title.contains("alert("))
        assertFalse(newsItem.title.contains("onerror"))
        assertFalse(newsItem.title.contains("display:none"))
    }

    @Test
    fun `duplicate notification and news IDs are deduplicated preserving first occurrence`() {
        val dashboard = """
            <html><body>
            ${component(
                "user-notifications-menu",
                "{}",
                """
                3
                <div wire:click="openNotification('dup-n')"><div>Первый</div><div>Текст 1</div><div>01.11.2026</div></div>
                <div wire:click="openNotification('dup-n')"><div>Дубль</div><div>Текст 2</div><div>02.11.2026</div></div>
                <div wire:click="openNotification('uniq-n')"><div>Уникальный</div><div>Текст 3</div><div>03.11.2026</div></div>
                <div wire:click="openNotification()"><div>Пустой ID</div></div>
                """.trimIndent(),
            )}
            <a href="/news/show/42"><span>Первая новость</span> 2026-11-01 Подробнее</a>
            <a href="https://lks.siriusuniversity.ru/news/show/42"><span>Повтор новости</span> 2026-11-02 Подробнее</a>
            <a href="/news/show/43"><span>Вторая новость</span> 2026-11-03 Подробнее</a>
            <a href="/news/show/not-a-number"><span>Битая ссылка</span> 2026-11-04 Подробнее</a>
            </body></html>
        """.trimIndent()

        val pages = mapOf(
            "/dashboard" to dashboard,
            "/journal/list" to validJournalHtml(),
            "/student/trajectory" to validTrajectoryHtml(),
        )

        val snapshot = runBlocking { stubClient(pages).snapshot() }

        assertEquals(
            listOf(
                LksNotification("dup-n", "Первый", "Текст 1", "01.11.2026"),
                LksNotification("uniq-n", "Уникальный", "Текст 3", "03.11.2026"),
            ),
            snapshot.notifications,
        )
        assertEquals(
            listOf(
                LksNews("42", "Первая новость", "2026-11-01"),
                LksNews("43", "Вторая новость", "2026-11-03"),
            ),
            snapshot.news,
        )
    }

    @Test
    fun `redirect to login path throws LksSignedOutException`() = withLoopbackServer { server, baseClient, _ ->
        server.enqueue(redirectResponse("https://lks.siriusuniversity.ru/login"))
        server.enqueue(htmlResponse("<html><body>Login form</body></html>"))

        val client = LksClient("session=EXPIRED", baseClient)
        assertThrows(LksSignedOutException::class.java) {
            runBlocking { client.snapshot() }
        }

        // Redirect with query string to /login?redirect=... must also throw LksSignedOutException.
        server.enqueue(redirectResponse("https://lks.siriusuniversity.ru/login?redirect=%2Fdashboard"))
        server.enqueue(htmlResponse("<html><body>Login form</body></html>"))
        assertThrows(LksSignedOutException::class.java) {
            runBlocking { client.snapshot() }
        }
    }

    @Test
    fun `redirect to login mid-snapshot on journal page throws LksSignedOutException`() = withLoopbackServer { server, baseClient, _ ->
        server.enqueue(htmlResponse(validDashboardHtml()))
        server.enqueue(redirectResponse("https://lks.siriusuniversity.ru/login"))
        server.enqueue(htmlResponse("<html><body>Login form</body></html>"))

        val client = LksClient("session=EXPIRED_MID_CALL", baseClient)
        assertThrows(LksSignedOutException::class.java) {
            runBlocking { client.snapshot() }
        }
    }

    @Test
    fun `HTTP 500 and other error statuses throw IOException without misclassifying as signed-out or throttled`() {
        listOf(500, 502, 503, 403, 404).forEach { code ->
            val client = LksClient(
                "session=abc",
                OkHttpClient.Builder().addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("Error")
                        .body("error".toResponseBody("text/html".toMediaType()))
                        .build()
                }.build(),
            )
            val failure = assertThrows(IOException::class.java) {
                runBlocking { client.snapshot() }
            }
            assertFalse("HTTP $code must not be misclassified as LksSignedOutException", failure is LksSignedOutException)
            assertFalse("HTTP $code must not be misclassified as LksThrottledException", failure is LksThrottledException)
            assertNotNull(failure.message)
            assertTrue("Message should include HTTP status $code", failure.message!!.contains(code.toString()))
        }

        // HTTP 500 on the 3rd page (/student/trajectory) must fail the whole snapshot.
        val partialFailClient = LksClient(
            "session=abc",
            OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val code = if (path == "/student/trajectory") 500 else 200
                val body = when (path) {
                    "/dashboard" -> validDashboardHtml()
                    "/journal/list" -> validJournalHtml()
                    else -> "Internal Server Error"
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Internal Server Error")
                    .body(body.toResponseBody("text/html".toMediaType()))
                    .build()
            }.build(),
        )
        val failure = assertThrows(IOException::class.java) {
            runBlocking { partialFailClient.snapshot() }
        }
        assertFalse(failure is LksSignedOutException)
        assertFalse(failure is LksThrottledException)
    }

    // --------------------------------------------------------- LksSnapshot JSON round-trip

    @Test
    fun `snapshot JSON round-trip preserves populated values zeros booleans and all nullable fields`() {
        val snapshot = LksSnapshot(
            marks = listOf(
                LksMark(
                    id = "m-full",
                    discipline = "Математический анализ",
                    date = LocalDate.of(2026, 11, 2),
                    startTime = "08:45",
                    type = "Лекции",
                    grade = 5,
                    absent = false,
                    topic = "Пределы и ряды",
                    homework = "№ 12-15",
                ),
                LksMark(
                    id = "m-zero-absent",
                    discipline = "Физика",
                    date = LocalDate.of(2026, 11, 3),
                    startTime = "13:30",
                    type = "Практика",
                    grade = 0,
                    absent = true,
                    topic = "Оптика",
                    homework = "Лабораторная 1",
                ),
                LksMark(
                    id = "m-nulls",
                    discipline = "Алгебра",
                    date = LocalDate.of(2026, 11, 4),
                    startTime = null,
                    type = "Семинар",
                    grade = null,
                    absent = null,
                    topic = null,
                    homework = null,
                ),
            ),
            semesters = listOf(
                LksSemester(
                    key = "1",
                    title = "2026/2027",
                    disciplines = listOf(
                        LksDiscipline("Математический анализ", listOf("Экзамен", "Зачет"), 4.5, 162, listOf("отлично"), true),
                        LksDiscipline("Физика", listOf("Зачет"), 0.0, 0, listOf("незачет"), false),
                        LksDiscipline("Химия", emptyList(), null, null, emptyList(), null),
                    ),
                ),
            ),
            notifications = listOf(
                LksNotification("n1", "Новая оценка", "5 по физике", "02.11.2026"),
            ),
            unreadNotifications = 4,
            news = listOf(
                LksNews("10", "Расписание сессии", "2026-11-01 12:30:00"),
            ),
            loadedAtMillis = 1_762_081_234_567L,
        )

        val serialized = snapshot.toJson().toString()
        val roundTripped = JSONObject(serialized).toSnapshot()
        assertEquals(snapshot, roundTripped)
    }

    @Test
    fun `snapshot JSON round-trip preserves Unicode quotes backslashes newlines and JSON-like payloads`() {
        val trickyText = """Лекция "Квантовая механика" \ C:\path\"quoted"\nСтрока 2""" + "\nНовая строка\r\n\tТаб"
        val jsonLookalike = """{"grade":5,"absent":false,"nested":[1,2,3]}"""
        val xssLookalike = """<script>alert("xss")</script> Ёёъь αβγ ∑∫ 🎓"""

        val snapshot = LksSnapshot(
            marks = listOf(
                LksMark(
                    id = """id-"1"\slash""",
                    discipline = trickyText,
                    date = LocalDate.of(2026, 12, 10),
                    startTime = "10:15",
                    type = jsonLookalike,
                    grade = 4,
                    absent = false,
                    topic = xssLookalike,
                    homework = "$trickyText\n$jsonLookalike",
                ),
            ),
            semesters = listOf(
                LksSemester(
                    key = "sem\\1",
                    title = """Семестр "2026/2027" \ Ё""",
                    disciplines = listOf(
                        LksDiscipline(
                            name = xssLookalike,
                            controlForms = listOf("Зачёт \"диф.\"", "Экзамен\nустный"),
                            credits = 3.25,
                            hours = 108,
                            results = listOf(jsonLookalike, "5 (отлично)"),
                            passed = true,
                        ),
                    ),
                ),
            ),
            notifications = listOf(
                LksNotification("n-\"1\"", trickyText, xssLookalike, "10.12.2026\t14:00"),
            ),
            unreadNotifications = 1,
            news = listOf(
                LksNews("99", "$trickyText | $xssLookalike", "2026-12-10"),
            ),
            loadedAtMillis = 9_999_999_999L,
        )

        val roundTripped = JSONObject(snapshot.toJson().toString()).toSnapshot()
        assertEquals(snapshot, roundTripped)
    }

    @Test
    fun `snapshot JSON round-trip handles empty snapshot and empty JSON object`() {
        val empty = LksSnapshot()
        assertEquals(empty, JSONObject(empty.toJson().toString()).toSnapshot())
        assertEquals(empty, JSONObject("{}").toSnapshot())
    }

    // --------------------------------------------------------- test fixtures & loopback HTTPS harness

    private data class ObservedRequest(val url: String, val cookie: String?)

    private fun component(name: String, data: String, inner: String = ""): String {
        val state = """{"fingerprint":{"name":"$name"},"serverMemo":{"data":$data}}""".replace("\"", "&quot;")
        return """<div wire:id="x" wire:initial-data="$state">$inner</div>"""
    }

    private fun validDashboardHtml(): String = """
        <html><body>
        ${component(
            "user-notifications-menu",
            "{}",
            """1 <div wire:click="openNotification('n1')"><div>Заголовок</div><div>Текст</div><div>02.11.2026</div></div>""",
        )}
        <a href="/news/show/15"><span>Объявление</span> 2026-11-01 Подробнее</a>
        </body></html>
    """.trimIndent()

    private fun validJournalHtml(): String = component(
        "journal-list",
        """{"grades":{"2026/2027":{"2026-11-02":{"disciplines":{"a":{"discipline":"Физика","grades":{"m1":
        {"mark_id":"m1","grade_as_long":5,"subject":"Оптика","homework":"Задача 3","start_date":"02.11.2026",
        "start_time":"13:30","action_type_name":"Лекции","absent":0}}}}}}}}""",
    )

    private fun validTrajectoryHtml(): String = component(
        "trajectory",
        """{"semesters":{"3":{"yearTitle":"2026/2027","disciplines":{"Физика":{"labor":4,"size":144,"marks":[],
        "elements":{"regel_part":{"control_actions":[{"control_action":{"title":"Экзамен"}}]}}}}}}}""",
    )

    private fun htmlResponse(body: String): MockResponse = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "text/html; charset=utf-8")
        .body(body)
        .build()

    private fun redirectResponse(location: String): MockResponse = MockResponse.Builder()
        .code(302)
        .addHeader("Location", location)
        .body("")
        .build()

    private fun stubClient(pages: Map<String, String>): LksClient = LksClient(
        "session=abc",
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(pages[req.url.encodedPath].orEmpty().toResponseBody("text/html".toMediaType()))
                .build()
        }.build(),
    )

    /**
     * Routes all arbitrary hosts (e.g. `https://lks.siriusuniversity.ru`, `https://evil.example.com`,
     * and `http://lks.siriusuniversity.ru`) to a local [MockWebServer] over loopback while exercising
     * OkHttp's real `RetryAndFollowUpInterceptor`, `BridgeInterceptor`, and `LksClient.SessionJar`.
     */
    private fun withLoopbackServer(
        block: (server: MockWebServer, baseClient: OkHttpClient, observed: List<ObservedRequest>) -> Unit,
    ) {
        val loopback = InetAddress.getLoopbackAddress()
        val server = MockWebServer()
        server.start(loopback, 0)
        val observed = CopyOnWriteArrayList<ObservedRequest>()
        val baseClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
            })
            .socketFactory(LoopbackSocketFactory(loopback, server.port))
            .sslSocketFactory(PassthroughSslSocketFactory(), TrustAllManager)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                observed += ObservedRequest(url = req.url.toString(), cookie = req.header("Cookie"))
                chain.proceed(req)
            }
            .build()
        try {
            block(server, baseClient, observed)
        } finally {
            baseClient.connectionPool.evictAll()
            server.close()
        }
    }

    private class LoopbackSocket(
        private val loopback: InetAddress,
        private val targetPort: Int,
    ) : Socket() {
        override fun connect(endpoint: SocketAddress?) {
            super.connect(InetSocketAddress(loopback, targetPort))
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            super.connect(InetSocketAddress(loopback, targetPort), timeout)
        }
    }

    private class LoopbackSocketFactory(
        private val loopback: InetAddress,
        private val targetPort: Int,
    ) : SocketFactory() {
        override fun createSocket(): Socket = LoopbackSocket(loopback, targetPort)
        override fun createSocket(host: String?, port: Int): Socket = Socket(loopback, targetPort)
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            Socket(loopback, targetPort, localHost, localPort)
        override fun createSocket(host: InetAddress?, port: Int): Socket = Socket(loopback, targetPort)
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            Socket(loopback, targetPort, localAddress, localPort)
    }

    private object TrustAllManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class PassthroughSslSocketFactory : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = DEFAULT_CIPHERS.copyOf()
        override fun getSupportedCipherSuites(): Array<String> = DEFAULT_CIPHERS.copyOf()

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            PassthroughSslSocket(s, host, port, autoClose)

        override fun createSocket(host: String?, port: Int): Socket =
            throw UnsupportedOperationException("Expected layered socket")

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException("Expected layered socket")

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            throw UnsupportedOperationException("Expected layered socket")

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException("Expected layered socket")
    }

    /**
     * Minimal [SSLSocket] wrapper over a connected plaintext loopback [Socket] so OkHttp treats
     * `https://...` URLs as HTTPS (enforcing `Secure` cookies and origin checks) while talking HTTP/1.1
     * directly to a local plaintext [MockWebServer] without requiring external TLS certificates.
     */
    private class PassthroughSslSocket(
        private val raw: Socket,
        private val peerHostName: String,
        private val peerPortNumber: Int,
        private val autoClose: Boolean,
    ) : SSLSocket() {
        private var ciphers: Array<String> = DEFAULT_CIPHERS.copyOf()
        private var protocols: Array<String> = DEFAULT_PROTOCOLS.copyOf()
        private var params: SSLParameters = SSLParameters()
        private var clientMode: Boolean = true
        private var needClientAuthFlag: Boolean = false
        private var wantClientAuthFlag: Boolean = false
        private var enableSessionCreationFlag: Boolean = true

        private val passthroughSession = object : SSLSession {
            override fun getId(): ByteArray = byteArrayOf(1)
            override fun getSessionContext(): SSLSessionContext? = null
            override fun getCreationTime(): Long = 0L
            override fun getLastAccessedTime(): Long = 0L
            override fun invalidate() = Unit
            override fun isValid(): Boolean = true
            override fun putValue(name: String?, value: Any?) = Unit
            override fun getValue(name: String?): Any? = null
            override fun removeValue(name: String?) = Unit
            override fun getValueNames(): Array<String> = emptyArray()
            override fun getPeerCertificates(): Array<Certificate> = emptyArray()
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate> = emptyArray()
            override fun getLocalCertificates(): Array<Certificate> = emptyArray()
            override fun getPeerPrincipal(): Principal? = null
            override fun getLocalPrincipal(): Principal? = null
            override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
            override fun getProtocol(): String = "TLSv1.3"
            override fun getPeerHost(): String = peerHostName
            override fun getPeerPort(): Int = peerPortNumber
            override fun getPacketBufferSize(): Int = 16_384
            override fun getApplicationBufferSize(): Int = 16_384
        }

        override fun getSupportedCipherSuites(): Array<String> = DEFAULT_CIPHERS.copyOf()
        override fun getEnabledCipherSuites(): Array<String> = ciphers.copyOf()
        override fun setEnabledCipherSuites(suites: Array<out String>?) {
            if (suites != null) ciphers = Array(suites.size) { suites[it] }
        }

        override fun getSupportedProtocols(): Array<String> = DEFAULT_PROTOCOLS.copyOf()
        override fun getEnabledProtocols(): Array<String> = protocols.copyOf()
        override fun setEnabledProtocols(protocols: Array<out String>?) {
            if (protocols != null) this.protocols = Array(protocols.size) { protocols[it] }
        }

        override fun getSession(): SSLSession = passthroughSession
        override fun getHandshakeSession(): SSLSession = passthroughSession
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun startHandshake() = Unit
        override fun setUseClientMode(mode: Boolean) { clientMode = mode }
        override fun getUseClientMode(): Boolean = clientMode
        override fun setNeedClientAuth(need: Boolean) { needClientAuthFlag = need }
        override fun getNeedClientAuth(): Boolean = needClientAuthFlag
        override fun setWantClientAuth(want: Boolean) { wantClientAuthFlag = want }
        override fun getWantClientAuth(): Boolean = wantClientAuthFlag
        override fun setEnableSessionCreation(flag: Boolean) { enableSessionCreationFlag = flag }
        override fun getEnableSessionCreation(): Boolean = enableSessionCreationFlag
        override fun getSSLParameters(): SSLParameters = params
        override fun setSSLParameters(params: SSLParameters?) { if (params != null) this.params = params }
        override fun getApplicationProtocol(): String = ""
        override fun getHandshakeApplicationProtocol(): String = ""

        override fun getInputStream(): InputStream = raw.getInputStream()
        override fun getOutputStream(): OutputStream = raw.getOutputStream()
        override fun close() {
            if (autoClose) raw.close()
        }
        override fun isClosed(): Boolean = raw.isClosed
        override fun isConnected(): Boolean = raw.isConnected
        override fun isBound(): Boolean = raw.isBound
        override fun isInputShutdown(): Boolean = raw.isInputShutdown
        override fun isOutputShutdown(): Boolean = raw.isOutputShutdown
        override fun shutdownInput() = raw.shutdownInput()
        override fun shutdownOutput() = raw.shutdownOutput()
        override fun setSoTimeout(timeout: Int) { raw.soTimeout = timeout }
        override fun getSoTimeout(): Int = raw.soTimeout
        override fun getInetAddress(): InetAddress? = raw.inetAddress
        override fun getLocalAddress(): InetAddress = raw.localAddress
        override fun getPort(): Int = raw.port
        override fun getLocalPort(): Int = raw.localPort
        override fun getRemoteSocketAddress(): SocketAddress? = raw.remoteSocketAddress
        override fun getLocalSocketAddress(): SocketAddress? = raw.localSocketAddress
        override fun setTcpNoDelay(on: Boolean) { raw.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = raw.tcpNoDelay
        override fun setKeepAlive(on: Boolean) { raw.keepAlive = on }
        override fun getKeepAlive(): Boolean = raw.keepAlive
    }

    private companion object {
        val DEFAULT_CIPHERS = arrayOf(
            "TLS_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
        )
        val DEFAULT_PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")
    }
}
