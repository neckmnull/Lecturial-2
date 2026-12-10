package com.rassvet.lecturial.data.network

import com.rassvet.lecturial.model.AppUpdateState
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.LocalDate

class UpdaterAndUrlSecurityTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    // --- GitHubUpdateChecker: release metadata & supply-chain defenses ---

    @Test
    fun `rejects draft releases`() {
        server.enqueue(releaseResponse(version = "v1.5.0", draft = true, prerelease = false))

        val failure = assertThrows(IOException::class.java) {
            runBlocking { checker().check("1.4.5") }
        }

        assertEquals("GitHub не вернул стабильный релиз", failure.message)
    }

    @Test
    fun `rejects prerelease and combined draft-prerelease releases`() {
        listOf(false to true, true to true).forEach { (draft, prerelease) ->
            server.enqueue(releaseResponse(version = "v1.5.0", draft = draft, prerelease = prerelease))

            val failure = assertThrows(IOException::class.java) {
                runBlocking { checker().check("1.4.5") }
            }

            assertEquals("GitHub не вернул стабильный релиз", failure.message)
        }
    }

    @Test
    fun `rejects untrusted html_url from wrong repo, wrong host, lookalike domain, or http`() {
        val untrustedHtmlUrls = listOf(
            "https://github.com/attacker/Lecturial-2/releases/tag/v1.5.0",
            "https://evil.example.com/neckmnull/Lecturial-2/releases/tag/v1.5.0",
            "https://github.com.evil.example/neckmnull/Lecturial-2/releases/tag/v1.5.0",
            "http://github.com/neckmnull/Lecturial-2/releases/tag/v1.5.0",
            "",
        )

        untrustedHtmlUrls.forEach { badUrl ->
            server.enqueue(releaseResponse(version = "v1.5.0", htmlUrl = badUrl))

            val failure = assertThrows("Expected rejection for html_url=$badUrl", IOException::class.java) {
                runBlocking { checker().check("1.4.5") }
            }

            assertEquals("В ответе GitHub нет данных о релизе", failure.message)
        }
    }

    @Test
    fun `rejects untrusted browser_download_url for wrong host, wrong repo, http downgrade, and query path trick`() {
        // Uses the default production HTTPS releaseDownloadPrefix so real host/scheme rules are enforced.
        val prodPrefixChecker = GitHubUpdateChecker(
            apiUrl = server.url("latest").toString(),
            client = OkHttpClient(),
        )
        val untrustedDownloadUrls = listOf(
            "https://evil.example.com/neckmnull/Lecturial-2/releases/download/v1.5.0/Lecturial-2-v1.5.0.apk",
            "https://github.com/attacker/Lecturial-2/releases/download/v1.5.0/Lecturial-2-v1.5.0.apk",
            "http://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/Lecturial-2-v1.5.0.apk",
            "https://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/evil.exe?.apk",
            "https://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/Lecturial-2-v1.5.0.apk.exe",
        )

        untrustedDownloadUrls.forEach { badUrl ->
            server.enqueue(releaseResponse(version = "v1.5.0", downloadUrl = badUrl))

            val failure = assertThrows("Expected rejection for downloadUrl=$badUrl", IOException::class.java) {
                runBlocking { prodPrefixChecker.check("1.4.5") }
            }

            assertEquals("В релизе v1.5.0 не найден APK-файл", failure.message)
        }
    }

    @Test
    fun `accepts trusted browser_download_url with query params and skips untrusted sibling assets`() {
        val prodPrefixChecker = GitHubUpdateChecker(
            apiUrl = server.url("latest").toString(),
            client = OkHttpClient(),
        )
        val trustedUrl =
            "https://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/Lecturial-2-v1.5.0.APK?signature=abc"
        val assets = JSONArray()
            .put(
                JSONObject()
                    .put("name", "evil.apk")
                    .put("browser_download_url", "https://evil.example.com/evil.apk"),
            )
            .put(
                JSONObject()
                    .put("name", "checksums.txt")
                    .put(
                        "browser_download_url",
                        "https://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/checksums.apk",
                    ),
            )
            .put(
                JSONObject()
                    .put("name", "Lecturial-2-v1.5.0.APK")
                    .put("browser_download_url", trustedUrl),
            )
        server.enqueue(
            MockResponse().setBody(
                JSONObject()
                    .put("tag_name", "v1.5.0")
                    .put("html_url", "https://github.com/neckmnull/Lecturial-2/releases/tag/v1.5.0")
                    .put("draft", false)
                    .put("prerelease", false)
                    .put("body", "")
                    .put("assets", assets)
                    .toString(),
            ),
        )

        val state = runBlocking { prodPrefixChecker.check("1.4.5") } as AppUpdateState.Available

        assertEquals(trustedUrl, state.apkUrl)
        assertEquals("Lecturial-2-v1.5.0.APK", state.apkName)
    }

    // --- GitHubUpdateChecker.downloadApk: MITM & payload integrity defenses ---

    @Test
    fun `downloadApk rejects untrusted apkUrl before making any HTTP call`() {
        withTempDir { dir ->
            val existing = dir.resolve("keep.apk").apply { writeBytes(VALID_ZIP_BYTES) }
            val destination = dir.resolve("update.apk")

            // 1. Default HTTPS prefix rejects HTTP localhost, HTTP GitHub downgrade, and foreign hosts.
            val prodPrefixChecker = GitHubUpdateChecker(
                apiUrl = server.url("latest").toString(),
                client = OkHttpClient(),
            )
            val prodRejectedUrls = listOf(
                server.url("downloads/v1.5.0/update.apk").toString(),
                "http://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/update.apk",
                "https://evil.example.com/update.apk",
                "https://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/evil.exe?.apk",
            )
            prodRejectedUrls.forEach { badUrl ->
                val failure = assertThrows("Expected rejection for $badUrl", IOException::class.java) {
                    runBlocking { prodPrefixChecker.downloadApk(availableUpdate(badUrl), destination) {} }
                }
                assertEquals("GitHub вернул недоверенную ссылку на APK", failure.message)
            }

            // 2. Server-prefixed checker rejects wrong path prefix and query path trick without calling server.
            val localRejectedUrls = listOf(
                server.url("other/v1.5.0/update.apk").toString(),
                server.url("downloads/v1.5.0/evil.exe?.apk").toString(),
            )
            localRejectedUrls.forEach { badUrl ->
                val failure = assertThrows("Expected rejection for $badUrl", IOException::class.java) {
                    runBlocking { checker().downloadApk(availableUpdate(badUrl), destination) {} }
                }
                assertEquals("GitHub вернул недоверенную ссылку на APK", failure.message)
            }

            assertEquals("No HTTP call should be attempted for untrusted URLs", 0, server.requestCount)
            assertTrue("Existing directory contents must stay untouched when URL fails pre-check", existing.exists())
            assertFalse(destination.exists())
        }
    }

    @Test
    fun `downloadApk rejects disallowed Content-Type headers`() {
        val disallowedTypes = listOf(
            "text/html",
            "text/html; charset=utf-8",
            "application/javascript",
            "application/json",
            "text/plain",
        )

        disallowedTypes.forEach { contentType ->
            withTempDir { dir ->
                val destination = dir.resolve("update.apk")
                val partFile = dir.resolve("update.apk.part")
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", contentType)
                        .setBody(Buffer().write(VALID_ZIP_BYTES)),
                )

                val failure = assertThrows("Expected rejection for Content-Type=$contentType", IOException::class.java) {
                    runBlocking {
                        checker().downloadApk(
                            availableUpdate(server.url("downloads/v1.5.0/update.apk").toString()),
                            destination,
                        ) {}
                    }
                }

                assertEquals("GitHub вернул файл неподдерживаемого типа", failure.message)
                assertFalse(destination.exists())
                assertFalse(partFile.exists())
            }
        }
    }

    @Test
    fun `downloadApk rejects declared Content-Length exceeding 250 MiB`() {
        val oversizedLengths = listOf(
            250L * 1024L * 1024L + 1L,
            1_000_000_000L,
        )

        oversizedLengths.forEach { declaredLength ->
            withTempDir { dir ->
                val destination = dir.resolve("update.apk")
                val partFile = dir.resolve("update.apk.part")
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/vnd.android.package-archive")
                        .setHeader("Content-Length", declaredLength.toString())
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
                )

                val failure = assertThrows("Expected rejection for Content-Length=$declaredLength", IOException::class.java) {
                    runBlocking {
                        checker().downloadApk(
                            availableUpdate(server.url("downloads/v1.5.0/update.apk").toString()),
                            destination,
                        ) {}
                    }
                }

                assertEquals("APK слишком большой", failure.message)
                assertFalse(destination.exists())
                assertFalse(partFile.exists())
            }
        }
    }

    @Test
    fun `downloadApk rejects non-ZIP magic bytes and deletes temporary part file`() {
        val maliciousPayloads = listOf(
            "html" to "<html><body>evil</body></html>".toByteArray(),
            "elf" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0),
            "three-bytes" to byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3),
            "empty" to ByteArray(0),
            "wrong-pk-signature" to byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 5, 6, 0, 0),
        )

        maliciousPayloads.forEach { (label, payload) ->
            withTempDir { dir ->
                val destination = dir.resolve("update.apk")
                val partFile = dir.resolve("update.apk.part")
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/vnd.android.package-archive")
                        .setBody(Buffer().write(payload)),
                )

                val failure = assertThrows("Expected non-ZIP rejection for $label", IOException::class.java) {
                    runBlocking {
                        checker().downloadApk(
                            availableUpdate(server.url("downloads/v1.5.0/update.apk").toString()),
                            destination,
                        ) {}
                    }
                }

                assertEquals("Скачанный файл не является корректным APK", failure.message)
                assertFalse("Destination must not exist for $label", destination.exists())
                assertFalse("Temporary .part file must be deleted on failure for $label", partFile.exists())
            }
        }
    }

    @Test
    fun `downloadApk rejects wire-truncated download before Content-Length and deletes part file`() {
        withTempDir { dir ->
            val destination = dir.resolve("update.apk")
            val partFile = dir.resolve("update.apk.part")
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/vnd.android.package-archive")
                    .setBody(Buffer().write(VALID_ZIP_BYTES))
                    .setHeader("Content-Length", (VALID_ZIP_BYTES.size + 128).toString())
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
            )

            assertThrows(IOException::class.java) {
                runBlocking {
                    checker().downloadApk(
                        availableUpdate(server.url("downloads/v1.5.0/update.apk").toString()),
                        destination,
                    ) {}
                }
            }

            assertFalse(destination.exists())
            assertFalse("Temporary .part file must be deleted after truncation", partFile.exists())
        }
    }

    @Test
    fun `downloadApk rejects stream closing short of declared Content-Length`() {
        withTempDir { dir ->
            val destination = dir.resolve("update.apk")
            val partFile = dir.resolve("update.apk.part")
            val declaredLength = VALID_ZIP_BYTES.size + 64L
            val shortStreamClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/vnd.android.package-archive")
                        .body(
                            object : ResponseBody() {
                                private val sourceBuffer = Buffer().write(VALID_ZIP_BYTES)
                                override fun contentType(): MediaType? =
                                    "application/vnd.android.package-archive".toMediaType()
                                override fun contentLength(): Long = declaredLength
                                override fun source(): BufferedSource = sourceBuffer
                            },
                        )
                        .build()
                }
                .build()
            val interceptedChecker = GitHubUpdateChecker(
                apiUrl = server.url("latest").toString(),
                client = shortStreamClient,
                releaseDownloadPrefix = "https://github.com/neckmnull/Lecturial-2/releases/download/",
            )

            val failure = assertThrows(IOException::class.java) {
                runBlocking {
                    interceptedChecker.downloadApk(
                        availableUpdate("https://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/update.apk"),
                        destination,
                    ) {}
                }
            }

            assertEquals("APK скачан не полностью", failure.message)
            assertFalse(destination.exists())
            assertFalse("Temporary .part file must be deleted when length mismatches", partFile.exists())
        }
    }

    @Test
    fun `downloadApk accepts valid ZIP header across allowed Content-Types and cleans older files`() {
        val allowedTypes = listOf(
            "application/vnd.android.package-archive",
            "application/octet-stream",
            "application/zip",
            "Application/Octet-Stream; charset=binary",
        )

        allowedTypes.forEach { contentType ->
            withTempDir { dir ->
                val olderApk = dir.resolve("Lecturial-2-1.4.0.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                val stalePart = dir.resolve("abandoned.apk.part").apply { writeBytes(byteArrayOf(4, 5, 6)) }
                val destination = dir.resolve("update.apk")
                val partFile = dir.resolve("update.apk.part")
                val progress = mutableListOf<Int?>()
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", contentType)
                        .setBody(Buffer().write(VALID_ZIP_BYTES)),
                )

                val saved = runBlocking {
                    checker().downloadApk(
                        availableUpdate(server.url("downloads/v1.5.0/update.apk").toString()),
                        destination,
                        progress::add,
                    )
                }

                assertEquals(destination, saved)
                assertTrue("Downloaded bytes must match for $contentType", destination.readBytes().contentEquals(VALID_ZIP_BYTES))
                assertTrue("Progress must reach 100 for $contentType", progress.contains(100))
                assertFalse("Older APK must be cleaned for $contentType", olderApk.exists())
                assertFalse("Abandoned .part must be cleaned for $contentType", stalePart.exists())
                assertFalse("New .part file must not remain after rename for $contentType", partFile.exists())
            }
        }
    }

    @Test
    fun `downloadApk rejects non-2xx HTTP responses and leaves no artifacts`() {
        withTempDir { dir ->
            val destination = dir.resolve("update.apk")
            val partFile = dir.resolve("update.apk.part")
            server.enqueue(
                MockResponse()
                    .setResponseCode(500)
                    .setHeader("Content-Type", "application/vnd.android.package-archive")
                    .setBody(Buffer().write(VALID_ZIP_BYTES)),
            )

            val failure = assertThrows(IOException::class.java) {
                runBlocking {
                    checker().downloadApk(
                        availableUpdate(server.url("downloads/v1.5.0/update.apk").toString()),
                        destination,
                    ) {}
                }
            }

            assertEquals("Не удалось скачать APK (HTTP 500)", failure.message)
            assertFalse(destination.exists())
            assertFalse(partFile.exists())
        }
    }

    // --- Rebuilt release detection (SHA-256 digest) ---

    @Test
    fun `rebuilt release detection triggers Available on SHA-256 mismatch and UpToDate on match`() {
        withTempDir { dir ->
            val installed = dir.resolve("installed.apk").apply { writeText("build-one") }
            val installedHash = sha256("build-one")
            val rebuiltHash = sha256("build-two")

            // Same version, different SHA-256 -> rebuilt release offered.
            server.enqueue(releaseResponse(version = "v1.5.0", rawDigest = "sha256:$rebuiltHash"))
            val available = runBlocking { checker(installed).check("1.5.0") } as AppUpdateState.Available
            assertEquals("1.5.0", available.version)
            assertFalse(available.required)

            // Same version, identical SHA-256 (lowercase) -> UpToDate.
            server.enqueue(releaseResponse(version = "v1.5.0", rawDigest = "sha256:$installedHash"))
            assertEquals(AppUpdateState.UpToDate("1.5.0"), runBlocking { checker(installed).check("1.5.0") })

            // Same version, identical SHA-256 (uppercase prefix and hex) -> normalized to match -> UpToDate.
            server.enqueue(releaseResponse(version = "v1.5.0", rawDigest = "SHA256:${installedHash.uppercase()}"))
            assertEquals(AppUpdateState.UpToDate("1.5.0"), runBlocking { checker(installed).check("1.5.0") })

            // Older release version with different digest must never downgrade.
            server.enqueue(releaseResponse(version = "v1.4.0", rawDigest = "sha256:$rebuiltHash"))
            assertEquals(AppUpdateState.UpToDate("1.4.0"), runBlocking { checker(installed).check("1.5.0") })
        }
    }

    @Test
    fun `GitHubUpdateChecker refuses dot-dot traversal in html_url and browser_download_url`() {
        val prodPrefixChecker = GitHubUpdateChecker(apiUrl = server.url("latest").toString(), client = OkHttpClient())
        server.enqueue(
            releaseResponse(
                version = "v1.5.0",
                htmlUrl = "https://github.com/neckmnull/Lecturial-2/releases/../../../attacker/repo/releases/tag/v1.5.0",
                downloadUrl = "https://github.com/neckmnull/Lecturial-2/releases/download/../../../../attacker/repo/releases/download/v1.5.0/evil.apk",
            ),
        )
        val offered = runCatching { runBlocking { prodPrefixChecker.check("1.4.5") } }.getOrNull()
        assertTrue("a traversal link is never offered", offered !is AppUpdateState.Available)
        withTempDir { dir ->
            val scopedChecker = GitHubUpdateChecker(
                apiUrl = server.url("latest").toString(),
                client = OkHttpClient(),
                releaseDownloadPrefix = server.url("neckmnull/Lecturial-2/releases/download/").toString(),
            )
            val wireTraversalUrl = server.url("neckmnull/Lecturial-2/releases/download/").toString() +
                "../../../../attacker/repo/releases/download/v1.5.0/evil.apk"
            val destination = dir.resolve("update.apk")
            assertTrue(runCatching { runBlocking { scopedChecker.downloadApk(availableUpdate(wireTraversalUrl), destination) {} } }.exceptionOrNull() is IOException)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `GitHubUpdateChecker refuses the evil exe fragment apk trick`() {
        val prodPrefixChecker = GitHubUpdateChecker(apiUrl = server.url("latest").toString(), client = OkHttpClient())
        server.enqueue(releaseResponse(version = "v1.5.0", downloadUrl = "https://github.com/neckmnull/Lecturial-2/releases/download/v1.5.0/evil.exe#.apk"))
        assertTrue(runCatching { runBlocking { prodPrefixChecker.check("1.4.5") } }.exceptionOrNull() is IOException)
        withTempDir { dir ->
            val localFragmentUrl = server.url("downloads/").toString() + "v1.5.0/evil.exe#.apk"
            val destination = dir.resolve("update.apk")
            assertTrue(runCatching { runBlocking { checker().downloadApk(availableUpdate(localFragmentUrl), destination) {} } }.exceptionOrNull() is IOException)
            assertEquals(1, server.requestCount)  // only the check: nothing downloaded
        }
    }

    @Test
    fun `empirical finding - GitHubUpdateChecker treats missing installedApk with digest as rebuilt release`() {
        // EMPIRICAL FINDING (v1.15.2 untouched engine): GitHubUpdateChecker.kt:66-67 evaluates
        // apk.digest != runCatching { sha256Of(installedApk) }.getOrNull(); when installedApk is
        // missing/unreadable, getOrNull() returns null so non-null apk.digest != null is true,
        // spuriously offering AppUpdateState.Available on the same version instead of UpToDate.
        withTempDir { dir ->
            val missingInstalledApk = dir.resolve("does-not-exist.apk")
            assertFalse(missingInstalledApk.exists())
            server.enqueue(releaseResponse(version = "v1.5.0", rawDigest = "sha256:${sha256("release-apk")}"))

            val state = runBlocking { checker(missingInstalledApk).check("1.5.0") }

            assertTrue("Expected spurious Available on unreadable installedApk", state is AppUpdateState.Available)
            assertEquals("1.5.0", (state as AppUpdateState.Available).version)
        }
    }

    @Test
    fun `downloadApk refuses bytes that do not match the release SHA-256 digest`() {
        withTempDir { dir ->
            val expectedDigest = sha256("expected-release-binary")
            assertFalse(expectedDigest == sha256(VALID_ZIP_BYTES))
            server.enqueue(releaseResponse(version = "v1.5.0", rawDigest = "sha256:$expectedDigest"))
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/vnd.android.package-archive")
                    .setBody(Buffer().write(VALID_ZIP_BYTES)),
            )
            val available = runBlocking { checker().check("1.4.5") } as AppUpdateState.Available
            val destination = dir.resolve("update.apk")
            assertTrue(runCatching { runBlocking { checker().downloadApk(available, destination) {} } }.exceptionOrNull() is IOException)
            assertFalse(destination.exists())
        }
    }

    @Test
    fun `rebuilt release detection ignores malformed SHA-256 digests safely`() {
        val malformedDigests = listOf(
            "sha256:not-a-hex-digest",
            "sha256:${"g".repeat(64)}",
            "sha256:${"a".repeat(63)}",
            "sha256:${"a".repeat(65)}",
            "md5:${"a".repeat(64)}",
            "",
        )

        withTempDir { dir ->
            val installed = dir.resolve("installed.apk").apply { writeText("build-one") }

            malformedDigests.forEach { badDigest ->
                server.enqueue(releaseResponse(version = "v1.5.0", rawDigest = badDigest))

                val state = runBlocking { checker(installed).check("1.5.0") }

                assertEquals("Malformed digest '$badDigest' must be ignored", AppUpdateState.UpToDate("1.5.0"), state)
            }
        }
    }

    // --- APK signing certificate verification (acceptsUpdate) ---

    @Test
    fun `acceptsUpdate enforces signer continuity and rejects empty, subset, or foreign signers`() {
        // Exact single signer match.
        assertTrue(acceptsUpdate(installed = listOf("cert-a"), offered = listOf("cert-a")))

        // Key-rotation history containing installed signer (order-independent).
        assertTrue(acceptsUpdate(installed = listOf("old-key"), offered = listOf("old-key", "new-key")))
        assertTrue(acceptsUpdate(installed = listOf("old-key"), offered = listOf("new-key", "old-key")))

        // Multi-signer installed where offered carries every installed signer.
        assertTrue(acceptsUpdate(installed = listOf("key-1", "key-2"), offered = listOf("key-2", "key-1")))

        // Empty installed signers rejected.
        assertFalse(acceptsUpdate(installed = emptyList(), offered = listOf("cert-a")))
        assertFalse(acceptsUpdate(installed = emptyList(), offered = emptyList()))

        // Empty offered signers rejected.
        assertFalse(acceptsUpdate(installed = listOf("cert-a"), offered = emptyList()))

        // Multi-signer installed where offered has only a subset rejected.
        assertFalse(acceptsUpdate(installed = listOf("key-1", "key-2"), offered = listOf("key-1")))
        assertFalse(acceptsUpdate(installed = listOf("key-1", "key-2"), offered = listOf("key-2")))

        // Completely different signer rejected.
        assertFalse(acceptsUpdate(installed = listOf("release-key"), offered = listOf("attacker-key")))

        // Exact certificate representation match required (case-sensitive).
        assertFalse(acceptsUpdate(installed = listOf("deadbeef"), offered = listOf("DEADBEEF")))
    }

    // --- compareVersions & requiredMinVersion ---

    @Test
    fun `compareVersions rejects malformed and overflowing version strings with IOException`() {
        val invalidVersions = listOf(
            "abc",
            "1..2",
            "1.99999999999999999999",
            "",
            "   ",
            ".1.2",
            "1.2.",
            "v",
            "vv1.2.3",
            "1.-2",
        )

        invalidVersions.forEach { bad ->
            assertThrows("Expected IOException for first='$bad'", IOException::class.java) {
                compareVersions(bad, "1.0.0")
            }
            assertThrows("Expected IOException for second='$bad'", IOException::class.java) {
                compareVersions("1.0.0", bad)
            }
        }

        // Malformed tag_name from GitHub API is rejected before offering an update.
        listOf("abc", "1..2", "1.99999999999999999999").forEach { badTag ->
            server.enqueue(releaseResponse(version = badTag))
            assertThrows("Expected IOException for tag_name='$badTag'", IOException::class.java) {
                runBlocking { checker().check("1.4.5") }
            }
        }
    }

    @Test
    fun `compareVersions handles v-prefix, suffixes, and unequal segment lengths`() {
        assertEquals(0, compareVersions("1.5", "1.5.0"))
        assertEquals(0, compareVersions("v1.5.0+build99", "1.5.0-debug"))
        assertTrue(compareVersions("1.10.0", "1.2.0") > 0)
        assertTrue(compareVersions("1.2.0", "1.10.0") < 0)
    }

    @Test
    fun `requiredMinVersion handles v-prefix, whitespace variations, and absent or invalid markers`() {
        assertEquals("1.11.0", requiredMinVersion("<!-- lecturial-min-version: 1.11.0 -->"))
        assertEquals("1.11.0", requiredMinVersion("<!-- lecturial-min-version: v1.11.0 -->"))
        assertEquals("2.0.5", requiredMinVersion("<!--lecturial-min-version:v2.0.5-->"))
        assertEquals("1.15.2", requiredMinVersion("Release notes\n<!-- lecturial-min-version:   \t v1.15.2 -->\nMore"))
        assertEquals("3", requiredMinVersion("lecturial-min-version: 3"))

        assertNull(requiredMinVersion(""))
        assertNull(requiredMinVersion("   \n\t  "))
        assertNull(requiredMinVersion("Ordinary notes mentioning v1.15.0 without marker"))
        assertNull(requiredMinVersion("<!-- lecturial-min-version: abc -->"))
        assertNull(requiredMinVersion("<!-- lecturial-min-version: -->"))

        // Integration with check(): strictly less than minVersion -> required = true; equal or absent -> false.
        server.enqueue(releaseResponse(version = "v1.15.0", notes = "<!-- lecturial-min-version: v1.14.0 -->"))
        assertTrue((runBlocking { checker().check("1.13.9") } as AppUpdateState.Available).required)

        server.enqueue(releaseResponse(version = "v1.15.0", notes = "<!-- lecturial-min-version: 1.14.0 -->"))
        assertFalse((runBlocking { checker().check("1.14.0") } as AppUpdateState.Available).required)

        server.enqueue(releaseResponse(version = "v1.15.0", notes = ""))
        assertFalse((runBlocking { checker().check("1.0.0") } as AppUpdateState.Available).required)
    }

    // --- httpsUrlOrNull & SiriusScheduleDataSource security ---

    @Test
    fun `httpsUrlOrNull accepts valid https links and rejects unsafe schemes, userinfo, blank, and malformed hosts`() {
        val accepted = listOf(
            "https://meet.siriusuniversity.ru/room?a=1",
            "https://meet.siriusuniversity.ru:8443/room/abc?x=1&y=2#section",
            "HTTPS://meet.siriusuniversity.ru/room",
        )
        accepted.forEach { url ->
            assertEquals("Expected valid HTTPS URL to pass: $url", url, httpsUrlOrNull(url))
        }

        val rejected = listOf(
            null,
            "",
            "   ",
            "http://meet.siriusuniversity.ru/room?a=1",
            "ftp://meet.siriusuniversity.ru/file",
            "javascript:alert(1)",
            "JAVASCRIPT:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "intent://scan/#Intent;scheme=zxing;end",
            "content://com.rassvet.lecturial2.fileprovider/updates/app.apk",
            "tel:+78005553535",
            "https://good.ru@evil.com/x",
            "https://user:pass@evil.com",
            "https://:pass@evil.com/x",
            "https://",
            "https://bad host.example/room",
            "https://evil.com:99999/room",
            "https://[::1/room",
            "meet.siriusuniversity.ru/room",
            "//meet.siriusuniversity.ru/room",
        )
        rejected.forEach { url ->
            assertNull("Expected unsafe/malformed URL to be rejected: $url", httpsUrlOrNull(url))
        }
    }

    @Test
    fun `httpsUrlOrNull refuses a triple-slash URL`() {
        assertEquals(null, httpsUrlOrNull("https:///room"))
    }

    @Test
    fun `LivewireEventParser sanitizes unsafe onlineUrl values via httpsUrlOrNull`() {
        val weekStart = LocalDate.of(2026, 8, 31)
        val safeUrl = "https://meet.siriusuniversity.ru/room?a=1"

        fun parseOnlineUrl(rawUrl: String): String? {
            val event = JSONObject()
                .put("date", "31.08.2026")
                .put("startTime", "09:00")
                .put("endTime", "10:30")
                .put("discipline", "Безопасность")
                .put("groupType", "Лекции")
                .put("teachers", JSONObject())
                .put("urlOnline", rawUrl)
            val data = JSONObject().put("events", JSONObject().put("0_0", JSONArray().put(event)))
            return LivewireEventParser.parse(data, "ИОП-ИТ-26/2", weekStart).days.first().events.single().onlineUrl
        }

        assertEquals(safeUrl, parseOnlineUrl(safeUrl))
        listOf(
            "javascript:alert(1)",
            "data:text/html,<h1>phish</h1>",
            "intent://evil/#Intent;scheme=http;end",
            "content://settings/secure",
            "http://meet.siriusuniversity.ru/room",
            "https://good.ru@evil.com/x",
            "https://user:pass@evil.com",
        ).forEach { malicious ->
            assertNull("Expected parser to strip malicious urlOnline=$malicious", parseOnlineUrl(malicious))
        }
    }

    @Test
    fun `SiriusScheduleDataSource rejects week offset greater than +104 weeks without looping`() {
        val baseWeek = LocalDate.of(2026, 8, 31)
        server.enqueue(MockResponse().setBody(livewireInitialHtml("31.08.2026")))
        server.enqueue(MockResponse().setBody(livewireGroupResponse()))
        val source = SiriusScheduleDataSource(server.url("/").toString(), OkHttpClient())

        val failure = assertThrows(IOException::class.java) {
            runBlocking { source.fetchWeek("ИОП-ИТ-26/2", baseWeek.plusWeeks(105)) }
        }

        assertEquals("Расписание доступно в пределах двух лет от текущей недели", failure.message)
        assertEquals("Must stop after initial GET and set call without walking addWeek", 2, server.requestCount)
    }

    @Test
    fun `SiriusScheduleDataSource rejects week offset less than -104 weeks without looping`() {
        val baseWeek = LocalDate.of(2026, 8, 31)
        // Both Monday of week -105 and Sunday of week -105 (which normalizes to Monday of week -105) must fail.
        listOf(baseWeek.minusWeeks(105), baseWeek.minusWeeks(104).minusDays(1)).forEach { target ->
            val beforeRequests = server.requestCount
            server.enqueue(MockResponse().setBody(livewireInitialHtml("31.08.2026")))
            server.enqueue(MockResponse().setBody(livewireGroupResponse()))
            val source = SiriusScheduleDataSource(server.url("/").toString(), OkHttpClient())

            val failure = assertThrows("Expected rejection for target=$target", IOException::class.java) {
                runBlocking { source.fetchWeek("ИОП-ИТ-26/2", target) }
            }

            assertEquals("Расписание доступно в пределах двух лет от текущей недели", failure.message)
            assertEquals(
                "Must stop after initial GET and set call without walking minusWeek",
                2,
                server.requestCount - beforeRequests,
            )
        }
    }

    @Test
    fun `SiriusScheduleDataSource guards against hostile server dates causing runaway week walks`() {
        val targetWeek = LocalDate.of(2026, 8, 31)

        // Spoofed far-past and far-future site dates trigger the +/-104 week guard immediately.
        listOf("01.01.1970", "01.01.2099").forEach { hostileDate ->
            val beforeRequests = server.requestCount
            server.enqueue(MockResponse().setBody(livewireInitialHtml(hostileDate)))
            server.enqueue(MockResponse().setBody(livewireGroupResponse()))
            val source = SiriusScheduleDataSource(server.url("/").toString(), OkHttpClient())

            val failure = assertThrows("Expected DoS guard for site date=$hostileDate", IOException::class.java) {
                runBlocking { source.fetchWeek("ИОП-ИТ-26/2", targetWeek) }
            }

            assertEquals("Расписание доступно в пределах двух лет от текущей недели", failure.message)
            assertEquals(2, server.requestCount - beforeRequests)
        }

        // Unparseable site date fails cleanly without looping.
        val beforeMalformed = server.requestCount
        server.enqueue(MockResponse().setBody(livewireInitialHtml("not-a-date")))
        server.enqueue(MockResponse().setBody(livewireGroupResponse()))
        val source = SiriusScheduleDataSource(server.url("/").toString(), OkHttpClient())

        val malformedFailure = assertThrows(IOException::class.java) {
            runBlocking { source.fetchWeek("ИОП-ИТ-26/2", targetWeek) }
        }

        assertEquals("Livewire вернул некорректную дату", malformedFailure.message)
        assertEquals(2, server.requestCount - beforeMalformed)
    }

    @Test
    fun `SiriusScheduleDataSource allows exact +104 and -104 week boundaries`() {
        val baseWeek = LocalDate.of(2026, 8, 31)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/") MockResponse().setBody(livewireInitialHtml("31.08.2026"))
                else MockResponse().setBody(livewireGroupResponse())
        }
        val source = SiriusScheduleDataSource(server.url("/").toString(), OkHttpClient())

        val futureWeek = runBlocking { source.fetchWeek("ИОП-ИТ-26/2", baseWeek.plusWeeks(104)) }
        assertEquals(baseWeek.plusWeeks(104), futureWeek.weekStart)
        assertEquals(106, server.requestCount)

        val pastWeek = runBlocking { source.fetchWeek("ИОП-ИТ-26/2", baseWeek.minusWeeks(104)) }
        assertEquals(baseWeek.minusWeeks(104), pastWeek.weekStart)
        assertEquals(212, server.requestCount)
    }

    // --- Helpers ---

    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("lecturial-net-sec-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun checker(installedApk: File? = null) = GitHubUpdateChecker(
        apiUrl = server.url("latest").toString(),
        client = OkHttpClient(),
        releaseDownloadPrefix = server.url("downloads/").toString(),
        installedApk = installedApk,
    )

    private fun availableUpdate(apkUrl: String) = AppUpdateState.Available(
        version = "1.5.0",
        releaseUrl = "https://github.com/neckmnull/Lecturial-2/releases/tag/v1.5.0",
        apkUrl = apkUrl,
        apkName = "update.apk",
    )

    private fun releaseResponse(
        version: String,
        draft: Boolean = false,
        prerelease: Boolean = false,
        htmlUrl: String = "https://github.com/neckmnull/Lecturial-2/releases/tag/$version",
        downloadUrl: String = server.url("downloads/$version/Lecturial-2-$version.apk").toString(),
        notes: String = "",
        rawDigest: String? = null,
    ): MockResponse {
        val asset = JSONObject()
            .put("name", "Lecturial-2-$version.apk")
            .put("browser_download_url", downloadUrl)
            .apply { if (rawDigest != null) put("digest", rawDigest) }
        val payload = JSONObject()
            .put("tag_name", version)
            .put("body", notes)
            .put("html_url", htmlUrl)
            .put("draft", draft)
            .put("prerelease", prerelease)
            .put("assets", JSONArray().put(asset))
        return MockResponse().setBody(payload.toString())
    }

    private fun sha256(text: String): String = sha256(text.toByteArray())

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun livewireInitialHtml(siteDate: String): String {
        val initial = JSONObject()
            .put("fingerprint", JSONObject().put("id", "component").put("name", "main-grid"))
            .put(
                "serverMemo",
                JSONObject()
                    .put("data", JSONObject().put("date", siteDate).put("events", JSONObject()))
                    .put("checksum", "initial"),
            )
            .toString()
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
        return """<div wire:initial-data="$initial"></div><script>window.livewire_token = 'token';</script>"""
    }

    private fun livewireGroupResponse(): String {
        val data = JSONObject()
            .put("group", "ИОП-ИТ-26/2")
            .put("events", JSONObject())
        return JSONObject()
            .put("serverMemo", JSONObject().put("data", data).put("checksum", "next"))
            .put("effects", JSONObject())
            .toString()
    }

    private companion object {
        val VALID_ZIP_BYTES = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 1, 2, 3, 4, 5, 6, 7, 8)
    }
}
