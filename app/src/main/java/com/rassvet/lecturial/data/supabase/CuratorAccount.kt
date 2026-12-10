package com.rassvet.lecturial.data.supabase

import android.content.Context
import com.rassvet.lecturial.BuildConfig
import com.rassvet.lecturial.data.local.SecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** A signed-in curator: who, and the groups whose schedule they may change. */
data class Curator(val email: String, val groups: Set<String>)

/** What a curator changes in a pair; null keeps the value (see schedule_overrides in supabase/schema.sql). */
data class PairChange(
    val startTime: String? = null,
    val endTime: String? = null,
    val discipline: String? = null,
    val classroom: String? = null,
    val teachers: List<String>? = null,
    val comment: String? = null,
)

class CuratorException(message: String) : Exception(message)

/**
 * A curator's account in Supabase Auth (made by the project owner) and their writes of schedule changes. The session
 * (tokens and the curator's groups) is kept encrypted with a key that never leaves the Android Keystore. The database's
 * rules let a curator write only their own groups; the app shows the editor only for those.
 */
class CuratorAccount(
    context: Context,
    private val url: String = BuildConfig.SUPABASE_URL,
    private val key: String = BuildConfig.SUPABASE_KEY,
    private val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build(),
) {
    private val prefs = context.getSharedPreferences("curator_auth", Context.MODE_PRIVATE)
    private val box = SecretBox("lecturial_curator_session")
    private val mutex = Mutex()
    private var session: Session? = load()
    private val _curator = MutableStateFlow(session?.curator)
    val curator: StateFlow<Curator?> = _curator.asStateFlow()

    val available: Boolean get() = url.isNotEmpty() && key.isNotEmpty()

    private data class Session(val access: String, val refresh: String, val expiresAtMillis: Long, val curator: Curator)

    suspend fun signIn(email: String, password: String) = mutex.withLock {
        val tokens = auth("password", buildJsonObject { put("email", email.trim()); put("password", password) })
        val groups = groups(tokens.getValue("access_token").jsonPrimitive.content)
        save(sessionFrom(tokens, Curator(email.trim(), groups)))
        Unit
    }

    fun signOut() {
        val access = session?.access
        session = null
        prefs.edit().remove(KEY_SESSION).apply()
        _curator.value = null
        if (access != null) runCatching {
            val request = Request.Builder().url("$url/auth/v1/logout?scope=local")
                .authed(access).post("".toRequestBody(JSON)).build()
            http.newCall(request).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) = Unit
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) { response.close() }
            })
        }
    }

    /** The curator's groups again, e.g. after the owner gave them another one. */
    suspend fun refreshGroups() = mutex.withLock {
        if (session == null) return@withLock
        val token = validToken()
        val current = session ?: return@withLock
        save(current.copy(curator = current.curator.copy(groups = groups(token))))
        Unit
    }

    suspend fun cancel(group: String, date: LocalDate, startTime: String) =
        insert(overrideBody(group, date, startTime, "cancel", PairChange()))

    suspend fun change(group: String, date: LocalDate, startTime: String, change: PairChange) =
        insert(overrideBody(group, date, startTime, "change", change))

    suspend fun add(group: String, date: LocalDate, pair: PairChange) =
        insert(overrideBody(group, date, requireNotNull(pair.startTime), "add", pair.copy(startTime = null)))

    /** Drops every change of the pair (by its id when it was added here), so the site's version shows again. */
    suspend fun revert(group: String, date: LocalDate, startTime: String, eventId: String) = request { token ->
        val query = "$url/rest/v1/schedule_overrides".toHttpUrl().newBuilder()
        revertFilter(group, date, startTime, eventId).forEach { (name, value) -> query.addQueryParameter(name, value) }
        Request.Builder().url(query.build()).delete().authed(token).build()
    }

    private suspend fun insert(body: JsonObject) = request { token ->
        Request.Builder().url("$url/rest/v1/schedule_overrides")
            .post(body.toString().toRequestBody(JSON)).header("Prefer", "return=minimal").authed(token).build()
    }

    private suspend fun request(build: (String) -> Request) = mutex.withLock {
        val token = validToken()
        withContext(Dispatchers.IO) {
            call(build(token)) { code, body ->
                when (code) {
                    401, 403 -> CuratorException("Нет прав менять расписание этой группы")
                    else -> CuratorException("Сервер не принял изменение ($code)${message(body)?.let { ": $it" }.orEmpty()}")
                }
            }
        }
        Unit
    }

    /** The access token, renewed with the refresh token a minute before it runs out. */
    private suspend fun validToken(): String {
        val current = session ?: throw CuratorException("Войдите как куратор")
        if (System.currentTimeMillis() < current.expiresAtMillis - 60_000) return current.access
        val tokens = auth("refresh_token", buildJsonObject { put("refresh_token", current.refresh) })
        return save(sessionFrom(tokens, current.curator)).access
    }

    private suspend fun auth(grant: String, body: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        if (!available) throw CuratorException("Сервер кураторов не настроен в этой сборке")
        val request = Request.Builder().url("$url/auth/v1/token?grant_type=$grant").header("apikey", key)
            .post(body.toString().toRequestBody(JSON)).build()
        val text = call(request) { code, answer ->
            when {
                grant == "password" && code == 400 -> CuratorException("Неверная почта или пароль")
                // Only a refused token ends the session; a busy or broken server (429, 5xx) doesn't sign the curator out.
                grant == "refresh_token" && code in 400..403 -> { signOut(); CuratorException("Сессия куратора закончилась, войдите снова") }
                else -> CuratorException("Вход не удался ($code)${message(answer)?.let { ": $it" }.orEmpty()}")
            }
        }
        Json.parseToJsonElement(text).jsonObject
    }

    private suspend fun groups(token: String): Set<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$url/rest/v1/curator_groups?select=group_name").authed(token).get().build()
        Json.parseToJsonElement(call(request) { code, _ -> CuratorException("Не удалось узнать группы куратора ($code)") })
            .jsonArray.mapNotNull { it.jsonObject["group_name"]?.jsonPrimitive?.content }.toSet()
    }

    private fun call(request: Request, failure: (Int, String) -> CuratorException): String = try {
        http.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw failure(response.code, text)
            text
        }
    } catch (e: IOException) {
        throw CuratorException("Нет связи с сервером кураторов")
    }

    private fun Request.Builder.authed(token: String) = header("apikey", key).header("Authorization", "Bearer $token")

    private fun sessionFrom(tokens: JsonObject, curator: Curator) = Session(
        access = tokens.getValue("access_token").jsonPrimitive.content,
        refresh = tokens.getValue("refresh_token").jsonPrimitive.content,
        expiresAtMillis = System.currentTimeMillis() + (tokens["expires_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600)
            .coerceIn(0L, 86_400L) * 1000L,
        curator = curator,
    )

    private fun save(new: Session): Session {
        val json = buildJsonObject {
            put("access", new.access); put("refresh", new.refresh); put("expires", new.expiresAtMillis)
            put("email", new.curator.email); put("groups", JsonArray(new.curator.groups.map(::JsonPrimitive)))
        }
        prefs.edit().putString(KEY_SESSION, box.encrypt(json.toString())).apply()
        session = new
        _curator.value = new.curator
        return new
    }

    private fun load(): Session? = runCatching {
        val stored = prefs.getString(KEY_SESSION, null) ?: return null
        val json = Json.parseToJsonElement(box.decrypt(stored) ?: return null).jsonObject
        Session(
            json.getValue("access").jsonPrimitive.content, json.getValue("refresh").jsonPrimitive.content,
            json.getValue("expires").jsonPrimitive.content.toLong(),
            Curator(json.getValue("email").jsonPrimitive.content, json.getValue("groups").jsonArray.map { it.jsonPrimitive.content }.toSet()),
        )
    }.getOrNull()

    private fun message(body: String): String? = runCatching {
        Json.parseToJsonElement(body).jsonObject.let { it["message"] ?: it["msg"] ?: it["error_description"] }?.jsonPrimitive?.content
    }.getOrNull()

    private companion object {
        const val KEY_SESSION = "session"
        val JSON = "application/json".toMediaType()
    }
}

/** The row a curator's change becomes; only the fields that change are sent. */
internal fun overrideBody(group: String, date: LocalDate, startTime: String, action: String, change: PairChange): JsonObject =
    buildJsonObject {
        put("group_name", group); put("date", date.toString()); put("start_time", startTime); put("action", action)
        change.startTime?.let { put("new_start_time", it) }
        change.endTime?.let { put("end_time", it) }
        change.discipline?.let { put("discipline", it) }
        change.classroom?.let { put("classroom", it) }
        change.teachers?.let { put("teachers", JsonArray(it.map(::JsonPrimitive))) }
        change.comment?.let { put("comment", it) }
    }

/**
 * The PostgREST filter of a pair's changes: an added pair by its id; a pair from the site by its start, now or before
 * a move (the time inside or() is quoted, it has a colon).
 */
internal fun revertFilter(group: String, date: LocalDate, startTime: String, eventId: String): List<Pair<String, String>> =
    if (eventId.startsWith("override:")) listOf("id" to "eq.${eventId.removePrefix("override:")}")
    else listOf(
        "group_name" to "eq.$group",
        "date" to "eq.$date",
        "or" to "(start_time.eq.${quoted(startTime)},new_start_time.eq.${quoted(startTime)})",
    )

/** A PostgREST value in double quotes, its quotes and backslashes escaped, so it can't close the filter. */
private fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
