package com.rassvet.lecturial.data.wiki

import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** A note of a past pair on Сириус Wiki, the wiki the ИОП-ИТ groups keep. */
data class WikiNote(val day: LocalDate, val subject: String, val title: String, val url: String)

/** Only the ИОП-ИТ groups have their pairs on the wiki. */
fun hasSiriusWiki(group: String?): Boolean = group?.trim()?.uppercase()?.startsWith("ИОП-ИТ") == true

/**
 * The wiki's list of notes, fetched at most once a day. Only each note's day, subject, title
 * and link stay on the phone, not the notes themselves.
 */
class SiriusWiki(
    directory: File,
    private val http: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = BASE_URL,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val file = File(directory, "notes.json")
    private val mutex = Mutex()
    private val _notes = MutableStateFlow(runCatching { readNotes(file.readText(), baseUrl) }.getOrDefault(emptyList()))
    val notes: StateFlow<List<WikiNote>> = _notes.asStateFlow()

    /** Throws when the wiki can't be reached; the notes already kept stay. */
    suspend fun refreshIfStale() = mutex.withLock {
        if (file.exists() && nowMillis() - file.lastModified() in 0 until DAY_MILLIS) return@withLock
        withContext(Dispatchers.IO) {
            val body = http.newCall(Request.Builder().url(baseUrl + "content-index.json").build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Сириус Wiki не ответила (HTTP ${response.code})")
                response.body.string()
            }
            val parsed = parseWikiNotes(body, baseUrl)
            file.parentFile?.mkdirs()
            file.writeText(writeNotes(parsed))
            _notes.value = parsed
        }
    }

    companion object {
        const val BASE_URL = "https://arduradiokot.github.io/sirius-it-wiki/"
        private const val DAY_MILLIS = 24 * 60 * 60 * 1000L
    }
}

/** The notes of a pair: the same day and subject. */
fun List<WikiNote>.forPair(date: LocalDate, discipline: String): List<WikiNote> =
    filter { it.day == date && subjectMatches(it.subject, discipline) }

/**
 * The wiki names a subject shortly: "Линейная алгебра" is "Линейная алгебра и аналитическая
 * геометрия (Математика)" in the schedule, "Обществознание" is "Современные социальные науки
 * (Обществознание)".
 */
internal fun subjectMatches(subject: String, discipline: String): Boolean {
    fun normal(text: String) = text.lowercase().replace('ё', 'е').replace(Regex("\\s+"), " ").trim()
    val short = normal(subject)
    val full = normal(discipline)
    if (short.isEmpty()) return false
    if (full == short) return true
    if (full.startsWith(short) && !full[short.length].isLetterOrDigit()) return true
    return Regex("""\(([^)]*)\)""").findAll(full).any { it.groupValues[1].trim() == short }
}

/** The wiki's `content-index.json`: articles with a day, a subject and a slug for the link. */
internal fun parseWikiNotes(json: String, baseUrl: String): List<WikiNote> {
    val articles = JSONObject(json).optJSONArray("articles") ?: return emptyList()
    return (0 until articles.length()).mapNotNull { index ->
        val article = articles.optJSONObject(index) ?: return@mapNotNull null
        val day = runCatching { LocalDate.parse(article.optString("day")) }.getOrNull() ?: return@mapNotNull null
        val slug = article.optString("slug").takeIf { it.matches(SLUG) } ?: return@mapNotNull null
        val subject = article.optString("subject").trim().ifEmpty { return@mapNotNull null }
        WikiNote(day, subject, article.optString("title").trim().ifEmpty { subject }, "${baseUrl}#/study/$day/$slug")
    }.sortedBy { it.day }
}

private fun writeNotes(notes: List<WikiNote>): String = JSONArray().apply {
    notes.forEach { put(JSONObject().put("day", it.day.toString()).put("subject", it.subject).put("title", it.title).put("url", it.url)) }
}.toString()

private fun readNotes(json: String, baseUrl: String): List<WikiNote> {
    val array = JSONArray(json)
    return (0 until array.length()).mapNotNull { index ->
        val item = array.optJSONObject(index) ?: return@mapNotNull null
        // Only links into the wiki itself open from the schedule.
        val url = item.optString("url").takeIf {
            it.startsWith(baseUrl) && ".." !in it.replace("%2e", ".", ignoreCase = true)
        } ?: return@mapNotNull null
        val day = runCatching { LocalDate.parse(item.optString("day")) }.getOrNull() ?: return@mapNotNull null
        WikiNote(day, item.optString("subject"), item.optString("title"), url)
    }
}

private val SLUG = Regex("[A-Za-z0-9_-]+")
