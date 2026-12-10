package com.rassvet.lecturial.security

import com.rassvet.lecturial.data.local.ScheduleEventEntity
import com.rassvet.lecturial.data.lks.toJson
import com.rassvet.lecturial.data.lks.toSnapshot
import com.rassvet.lecturial.data.supabase.PairChange
import com.rassvet.lecturial.data.supabase.ScheduleOverride
import com.rassvet.lecturial.data.supabase.openSignedWeek
import com.rassvet.lecturial.data.supabase.rawToDer
import com.rassvet.lecturial.data.supabase.verifySignature
import com.rassvet.lecturial.data.toDomain
import com.rassvet.lecturial.data.toEntity
import com.rassvet.lecturial.data.wiki.SiriusWiki
import com.rassvet.lecturial.data.wiki.WikiNote
import com.rassvet.lecturial.data.wiki.forPair
import com.rassvet.lecturial.data.wiki.hasSiriusWiki
import com.rassvet.lecturial.data.wiki.parseWikiNotes
import com.rassvet.lecturial.data.wiki.subjectMatches
import com.rassvet.lecturial.model.LksDiscipline
import com.rassvet.lecturial.model.LksMark
import com.rassvet.lecturial.model.LksNews
import com.rassvet.lecturial.model.LksNotification
import com.rassvet.lecturial.model.LksSemester
import com.rassvet.lecturial.model.LksSnapshot
import com.rassvet.lecturial.model.ScheduleEvent
import com.rassvet.lecturial.ui.changedFields
import com.rassvet.lecturial.ui.describeChange
import com.rassvet.lecturial.ui.normalizeTime
import com.rassvet.lecturial.ui.showsCuratorEntry
import com.rassvet.lecturial.ui.splitTeachers
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.URLEncoder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-3 OWASP MASVS-CRYPTO & MASVS-STORAGE attack-vector tests.
 *
 * Covers AES-GCM missing-AAD ciphertext substitution, legacy plaintext LKS cache downgrade,
 * cached LksNews.id path injection, SiriusWiki cache URL traversal & undocumented endpoint,
 * Room unit-separator delimiter injection, CuratorUi/CuratorAccount auth boundaries,
 * and ECDSA P-256 DER boundary & (r, N-s) malleability characterization on untouched v1.15.2.
 */
class CryptoAndLocalStorageAttackTest {

    private val repoRoot: File by lazy {
        val root = File("..").takeIf { File(it, "settings.gradle.kts").isFile }
            ?: File(".").takeIf { File(it, "settings.gradle.kts").isFile }
            ?: error("Cannot locate repository root from ${File(".").absolutePath}")
        root.canonicalFile
    }

    private fun readRepo(relativePath: String): String {
        val file = File(repoRoot, relativePath)
        assertTrue("Expected file to exist: $relativePath", file.isFile)
        return file.readText().replace("\r\n", "\n")
    }

    // -------------------------------------------------------------------------
    // 1. MASVS-CRYPTO: SecretBox missing AAD -> cross-slot ciphertext swap
    // -------------------------------------------------------------------------

    @Test
    fun `EMPIRICAL FINDING - SecretBox omits AAD allowing ciphertext substitution between LKS cookies and snapshot slots`() {
        val secretBoxSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/local/SecretBox.kt")
        val lksRepoSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/lks/LksRepository.kt")
        val naviPackSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/navigator/NavigatorPack.kt")

        // Verify source facts: SecretBox has 0 updateAAD calls while NavigatorPack binds AAD,
        // and LksRepository reuses the exact same Keystore alias for both cookies and snapshot.json.
        assertFalse("SecretBox.kt has no updateAAD binding in v1.15.2", secretBoxSrc.contains("updateAAD"))
        assertTrue("NavigatorPack.kt binds AAD", naviPackSrc.contains("cipher.updateAAD(AAD)"))
        assertTrue(lksRepoSrc.contains("""SecretBox("lecturial_lks_session")"""))
        assertTrue(lksRepoSrc.contains("putString(KEY_COOKIES, secrets.encrypt("))
        assertTrue(lksRepoSrc.contains("secrets.encrypt(snapshot.toJson().toString())"))

        // Replicate SecretBox.kt:17-30 exact wire format (12-byte IV || AES-256-GCM ciphertext, NO AAD).
        val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val key = SecretKeySpec(keyBytes, "AES")

        fun sealLikeSecretBox(plaintext: String, aad: ByteArray? = null): String {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            if (aad != null) cipher.updateAAD(aad)
            return Base64.getEncoder().encodeToString(iv + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)))
        }

        fun unsealLikeSecretBox(stored: String, aad: ByteArray? = null): String {
            val sealed = Base64.getDecoder().decode(stored)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
            if (aad != null) cipher.updateAAD(aad)
            return String(cipher.doFinal(sealed, 12, sealed.size - 12), Charsets.UTF_8)
        }

        val sensitiveSnapshotJson = sampleSnapshot().toJson().toString()

        // Without AAD (current v1.15.2 SecretBox), ciphertext from files/lks/snapshot.json
        // decrypts cleanly if swapped into shared_prefs/lks.xml[cookies] -> would be sent as HTTP Cookie header.
        val unauthenticatedSlotCiphertext = sealLikeSecretBox(sensitiveSnapshotJson, aad = null)
        val decryptedInCookieSlot = unsealLikeSecretBox(unauthenticatedSlotCiphertext, aad = null)
        assertEquals(sensitiveSnapshotJson, decryptedInCookieSlot)
        assertTrue(decryptedInCookieSlot.contains("Матанализ"))

        // Control proof: binding domain-separated AAD ("lks:snapshot" vs "lks:cookies") defeats the swap.
        val boundCiphertext = sealLikeSecretBox(sensitiveSnapshotJson, aad = "lks:snapshot".toByteArray())
        assertThrows(AEADBadTagException::class.java) {
            unsealLikeSecretBox(boundCiphertext, aad = "lks:cookies".toByteArray())
        }
    }

    // -------------------------------------------------------------------------
    // 2. MASVS-STORAGE: LksSnapshot legacy plaintext downgrade & unvalidated news ID
    // -------------------------------------------------------------------------

    @Test
    fun `LksSnapshot JSON round-trip preserves grades attendance homework and metadata`() {
        val original = sampleSnapshot()
        val roundTripped = original.toJson().toSnapshot()
        assertEquals(original, roundTripped)
    }

    @Test
    fun `LksRepository cache keeps only digit news ids`() {
        val hostileCacheJson = JSONObject()
            .put("loadedAt", 1700000000000L)
            .put("unread", 1)
            .put("news", org.json.JSONArray().put(
                JSONObject()
                    .put("id", "../../logout?next=https://evil.example")
                    .put("title", "Важное объявление")
                    .put("date", "2026-12-10"),
            ).put(JSONObject().put("id", "777").put("title", "Новость").put("date", "2026-12-10")))
        assertEquals(listOf("777"), hostileCacheJson.toSnapshot().news.map { it.id })
    }

    @Test
    fun `JSONObject toSnapshot rejects malformed mark date or missing mark id`() {
        val badDate = JSONObject().put(
            "marks",
            org.json.JSONArray().put(JSONObject().put("id", "m1").put("date", "not-a-date")),
        )
        assertThrows(DateTimeParseException::class.java) { badDate.toSnapshot() }

        val missingId = JSONObject().put(
            "marks",
            org.json.JSONArray().put(JSONObject().put("date", "2026-12-10")),
        )
        assertThrows(JSONException::class.java) { missingId.toSnapshot() }
    }

    // -------------------------------------------------------------------------
    // 3. SiriusWiki: slug validation, cache URL traversal, clock skew & resilience
    // -------------------------------------------------------------------------

    @Test
    fun `hasSiriusWiki and parseWikiNotes enforce ИОП-ИТ gate and strict slug allowlist`() {
        assertTrue(hasSiriusWiki("ИОП-ИТ-24"))
        assertTrue(hasSiriusWiki("  иоп-ит-1  "))
        assertFalse(hasSiriusWiki("ИОП-БИО-24"))
        assertFalse(hasSiriusWiki(null))
        assertFalse(hasSiriusWiki(""))

        val json = """
            {
              "articles": [
                {"day":"2026-12-01","subject":"Линейная алгебра","title":"Матрицы","slug":"lec_01-intro"},
                {"day":"2026-12-02","subject":"Алгебра","title":"Traversal","slug":"../../etc/passwd"},
                {"day":"2026-12-03","subject":"Алгебра","title":"XSS","slug":"javascript:alert(1)"},
                {"day":"2026-12-04","subject":"Алгебра","title":"Encoded","slug":"%2e%2e"},
                {"day":"2026-12-05","subject":"Алгебра","title":"Space","slug":"bad slug"},
                {"day":"2026-12-06","subject":"   ","title":"EmptySubj","slug":"valid_slug"},
                {"day":"2026-99-99","subject":"Алгебра","title":"BadDate","slug":"valid_slug"},
                {"day":"2026-12-07","subject":"Физика","title":"   ","slug":"phys-1"}
              ]
            }
        """.trimIndent()
        val notes = parseWikiNotes(json, SiriusWiki.BASE_URL)
        assertEquals(2, notes.size)
        assertEquals("${SiriusWiki.BASE_URL}#/study/2026-12-01/lec_01-intro", notes[0].url)
        assertEquals("Матрицы", notes[0].title)
        assertEquals("Физика", notes[1].title) // blank title falls back to subject
    }

    @Test
    fun `SiriusWiki readNotes refuses dot-dot traversal and foreign hosts`() {
        val dir = Files.createTempDirectory("wiki_traversal_test").toFile()
        try {
            File(dir, "notes.json").writeText(
                """
                [
                  {"day":"2026-12-10","subject":"Алгебра","title":"Traversal","url":"${SiriusWiki.BASE_URL}../../attacker/phish.html"},
                  {"day":"2026-12-10","subject":"Алгебра","title":"Foreign","url":"https://evil.example/sirius-it-wiki/note"}
                ]
                """.trimIndent(),
            )
            assertEquals(0, SiriusWiki(dir).notes.value.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `subjectMatches handles boundary lengths Cyrillic yo parenthesized names and hostile regex metachars`() {
        assertTrue(subjectMatches("Линейная алгебра", "Линейная алгебра"))
        assertTrue(subjectMatches("Линейная алгебра", "Линейная алгебра и аналитическая геометрия (Математика)"))
        assertTrue(subjectMatches("Обществознание", "Современные социальные науки (Обществознание)"))
        assertTrue(subjectMatches("Теория вероятностей и ёж", "Теория вероятностей и еж (курс)"))
        assertFalse(subjectMatches("Мат", "Математика")) // next char is letter -> rejected
        assertFalse(subjectMatches("   ", "Математика"))
        // Hostile regex characters in subject must NOT cause PatternSyntaxException or ReDoS.
        assertFalse(subjectMatches("((([a-z]+)+)+)$", "Алгебра (линейная)"))
        assertTrue(subjectMatches("C++ [base]", "C++ [base] (программирование)"))
        val notes = listOf(WikiNote(LocalDate.of(2026, 12, 10), "Алгебра", "Конспект 1", "${SiriusWiki.BASE_URL}#/study/2026-12-10/a1"))
        assertEquals(1, notes.forPair(LocalDate.of(2026, 12, 10), "Алгебра и геометрия").size)
        assertEquals(0, notes.forPair(LocalDate.of(2026, 12, 11), "Алгебра и геометрия").size)
    }

    @Test
    fun `SiriusWiki refreshIfStale caches 24h recovers on future file mtime and keeps cache on HTTP 500`() = runBlocking {
        val dir = Files.createTempDirectory("wiki_refresh_test").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/wiki/").toString()
            server.enqueue(
                MockResponse().setBody("""{"articles":[{"day":"2026-12-10","subject":"Физика","title":"Лекция 1","slug":"p1"}]}"""),
            )
            var now = 2_000_000_000_000L
            val wiki = SiriusWiki(dir, OkHttpClient(), baseUrl = base, nowMillis = { now })

            wiki.refreshIfStale()
            assertEquals(1, server.requestCount)
            assertEquals(1, wiki.notes.value.size)

            // File mtime aligned to now: within 24h window -> 0 network requests.
            val notesFile = File(dir, "notes.json")
            notesFile.setLastModified(now - 60_000L)
            wiki.refreshIfStale()
            assertEquals(1, server.requestCount)

            // Future file mtime (clock rolled back): now - lastModified < 0, NOT in 0 until DAY_MILLIS -> refreshes!
            server.enqueue(MockResponse().setResponseCode(500))
            notesFile.setLastModified(now + 10_000_000L)
            assertThrows(IOException::class.java) { runBlocking { wiki.refreshIfStale() } }
            assertEquals(2, server.requestCount)
            // Previously cached notes must remain intact after HTTP 500.
            assertEquals("Лекция 1", wiki.notes.value.single().title)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. ScheduleRepository: \u001F delimiter injection & legacy URL sanitization
    // -------------------------------------------------------------------------

    @Test
    fun `EMPIRICAL FINDING - ScheduleEvent toEntity and toDomain split teacher names containing unit separator`() {
        val date = LocalDate.of(2026, 12, 10)
        val event = ScheduleEvent(
            id = "e1",
            date = date,
            startTime = "09:00",
            endTime = "10:30",
            pairNumber = 1,
            discipline = "Информатика",
            type = "Лекция",
            classroom = "К9",
            address = null,
            teachers = listOf("Иванов И.И.\u001FВнедренный П.П."),
            comment = null,
            onlineUrl = "https://meet.siriusuniversity.ru/room",
        )
        val reloaded = event.toEntity("К0709-24").toDomain()
        // ScheduleRepository.kt:183 joins with \u001F and L200 splits on \u001F without escaping.
        assertEquals(2, reloaded.teachers.size)
        assertEquals(listOf("Иванов И.И.", "Внедренный П.П."), reloaded.teachers)
        assertEquals("https://meet.siriusuniversity.ru/room", reloaded.onlineUrl)
    }

    @Test
    fun `ScheduleEventEntity toDomain strips unsafe legacy onlineUrl schemes`() {
        val base = ScheduleEventEntity(
            groupName = "К0709-24",
            id = "e2",
            date = "2026-12-10",
            startTime = "10:40",
            endTime = "12:10",
            pairNumber = 2,
            discipline = "Математика",
            type = "Практика",
            classroom = "α4.1",
            address = null,
            teachers = "Петров П.П.",
            comment = null,
            onlineUrl = null,
        )
        for (unsafe in listOf("javascript:alert(1)", "intent://scan/#Intent;end", "file:///etc/passwd", "http://meet.example/r")) {
            assertNull("Legacy unsafe URL must be dropped: $unsafe", base.copy(onlineUrl = unsafe).toDomain().onlineUrl)
        }
    }

    // -------------------------------------------------------------------------
    // 5. CuratorUi & CuratorAccount contract / overflow characterization
    // -------------------------------------------------------------------------

    @Test
    fun `CuratorUi helpers validate time format prevent homoglyph spoofing and preserve comment clearing`() {
        assertEquals("09:05", normalizeTime("9:05"))
        assertEquals("09:05", normalizeTime(" 09.05 "))
        assertEquals("09:05", normalizeTime("905"))
        assertEquals("23:59", normalizeTime("2359"))
        assertEquals("00:00", normalizeTime("0:00"))
        for (bad in listOf("24:00", "12:60", "-1:00", "12345", "09:05; DROP TABLE", "", "ab:cd")) {
            assertNull("Invalid time must be rejected: $bad", normalizeTime(bad))
        }

        assertEquals(listOf("Иванов И.И.", "Петров П.П."), splitTeachers(" Иванов И.И. , , Петров П.П. "))

        val before = PairChange("09:00", "10:30", "Алгебра", "К9", listOf("Иванов"), "Старый")
        val clearedComment = changedFields(before, before.copy(comment = null))
        assertEquals("", clearedComment.comment) // clearing comment sends ""
        assertNull(clearedComment.discipline) // unchanged fields stay null
        val sameComment = changedFields(before, before.copy(classroom = "α4.1"))
        assertNull(sameComment.comment)
        assertEquals("α4.1", sameComment.classroom)

        val changeDesc = describeChange(
            ScheduleOverride("1", "К0709-24", LocalDate.of(2026, 12, 14), "10:40", ScheduleOverride.Action.Change, newStartTime = "11:00", classroom = "К9"),
        )
        assertTrue(changeDesc.contains("перенос на 11:00"))
        assertTrue(changeDesc.contains("ауд. К9"))

        // showsCuratorEntry normalizes Cyrillic ё/е and spaces, requires teacherMode = true, rejects Latin lookalikes.
        assertTrue(showsCuratorEntry(true, "Семёнов   Михаил Евгеньевич"))
        assertTrue(showsCuratorEntry(true, "Шабунина Ольга Владимировна"))
        assertFalse(showsCuratorEntry(false, "Семенов Михаил Евгеньевич"))
        assertFalse(showsCuratorEntry(true, "Cеменов Михаил Евгеньевич")) // Latin 'C' homoglyph rejected
        assertFalse(showsCuratorEntry(true, null))
    }

    @Test
    fun `CuratorAccount signOut ends the server session and expires_in is clamped`() {
        val curatorSrc = readRepo("app/src/main/java/com/rassvet/lecturial/data/supabase/CuratorAccount.kt")
        assertTrue(curatorSrc.contains("/auth/v1/logout"))
        assertTrue(curatorSrc.contains("coerceIn(0, 86_400)") || curatorSrc.contains("coerceIn(0L, 86_400L)"))
    }

    @Test
    fun `rawToDer handles max high-bit 70-byte DER and zero-trimmed components without length overflow`() {
        val allFF = ByteArray(64) { 0xFF.toByte() }
        val derMax = rawToDer(allFF)
        assertEquals(72, derMax.size) // 2 (SEQ + len) + 35 (02 21 00 + 32B) + 35 (02 21 00 + 32B)
        assertEquals(0x30.toByte(), derMax[0])
        assertEquals(70.toByte(), derMax[1]) // body length = 70 (< 128 short-form DER safe!)
        assertEquals(0x02.toByte(), derMax[2])
        assertEquals(33.toByte(), derMax[3])
        assertEquals(0x00.toByte(), derMax[4])

        val allZero = ByteArray(64) { 0x00 }
        val derMin = rawToDer(allZero)
        assertArrayEquals(byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x00), derMin)

        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertFalse("All-zero raw ECDSA signature must fail verification", verifySignature(kp.public.encoded, "{}", allZero))
    }

    @Test
    fun `EMPIRICAL FINDING - verifySignature and openSignedWeek accept malleable high-S ECDSA counterpart`() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val payload = """{"v":1,"group":"К0709-24","weekStart":"2026-12-07","fetchedAt":"2026-12-07T08:00:00Z","data":{"events":[]},"overrides":[]}"""
        val derSig = Signature.getInstance("SHA256withECDSA").run {
            initSign(kp.private)
            update(payload.toByteArray(Charsets.UTF_8))
            sign()
        }
        val (rBytes, sBytes) = parseDerRS(derSig)
        val rawOriginal = rBytes + sBytes
        assertTrue(verifySignature(kp.public.encoded, payload, rawOriginal))

        // Compute ECDSA malleable twin signature (r, N - s) on secp256r1 (P-256).
        val p256Order = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
        val sVal = BigInteger(1, sBytes)
        val sMalleable = p256Order.subtract(sVal)
        val rawMalleable = rBytes + toFixed32(sMalleable)

        assertFalse("Malleable signature bytes must differ from original", rawOriginal.contentEquals(rawMalleable))
        // JVM SunEC SHA256withECDSA does not enforce low-S normalization (RFC 6979 / EIP-2 style),
        // so both (r, s) and (r, N - s) verify for the identical payload.
        assertTrue(verifySignature(kp.public.encoded, payload, rawMalleable))
        val opened = openSignedWeek(
            payload,
            Base64.getEncoder().encodeToString(rawMalleable),
            Base64.getEncoder().encodeToString(kp.public.encoded),
        )
        assertNotNull(opened)
        assertEquals("К0709-24", opened!!.group)
    }

    @Test
    fun `EMPIRICAL FINDING - SharedSchedule keptFile UTF-8 percent-encoding exceeds 255-byte NAME_MAX on 45 Cyrillic chars`() {
        val longCyrillicGroup = "Г".repeat(45)
        val encodedFileName = URLEncoder.encode(longCyrillicGroup, "UTF-8") + "_2026-12-07.json"
        // Each Cyrillic char becomes 6 ASCII bytes (%D0%93), so 45 * 6 + 16 = 286 > 255 ext4/f2fs NAME_MAX!
        assertTrue("Encoded filename exceeds 255 bytes (${encodedFileName.length})", encodedFileName.length > 255)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun sampleSnapshot() = LksSnapshot(
        marks = listOf(
            LksMark(
                id = "m-1",
                discipline = "Матанализ",
                date = LocalDate.of(2026, 12, 10),
                startTime = "10:40",
                type = "Лекция",
                grade = 5,
                absent = false,
                topic = "Ряды Фурье",
                homework = "№12–15",
            ),
        ),
        semesters = listOf(
            LksSemester(
                key = "2026-1",
                title = "Осень 2026",
                disciplines = listOf(
                    LksDiscipline("Матанализ", listOf("Экзамен"), 4.0, 144, listOf("5"), true),
                ),
            ),
        ),
        notifications = listOf(LksNotification("n-1", "Оценка", "Выставлена оценка 5", "10:45")),
        unreadNotifications = 1,
        news = listOf(LksNews("42", "Расписание сессии", "2026-12-10")),
        loadedAtMillis = 1_765_360_000_000L,
    )

    private fun parseDerRS(der: ByteArray): Pair<ByteArray, ByteArray> {
        var i = 2
        if ((der[1].toInt() and 0x80) != 0) i += (der[1].toInt() and 0x7F)
        assertEquals(0x02.toByte(), der[i++])
        val rLen = der[i++].toInt() and 0xFF
        val r = BigInteger(1, der.copyOfRange(i, i + rLen))
        i += rLen
        assertEquals(0x02.toByte(), der[i++])
        val sLen = der[i++].toInt() and 0xFF
        val s = BigInteger(1, der.copyOfRange(i, i + sLen))
        return toFixed32(r) to toFixed32(s)
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }
}
