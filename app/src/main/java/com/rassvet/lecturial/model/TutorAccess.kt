package com.rassvet.lecturial.model

import com.rassvet.lecturial.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Tutors unlock their mode with a personal code that the server checks (Supabase, `tutor_unlock` in
 * supabase/schema.sql): the APK holds no codes and no hashes. The phone remembers only the tutor's id, and the server
 * says whether that tutor still has the mode, so a tutor is added or closed without a release (tools/tutor_code.py).
 * Wrong codes are limited on the server for everyone together.
 *
 * shortcut: the mode itself only shows public schedules, so a patched APK can still turn it on; the server decides
 * whose codes work and who stays a tutor.
 */
object TutorAccess {
    /** Phones that unlocked with the old shared code (no id saved): the server lists no such tutor, so their mode closes. */
    const val SHARED = "shared"

    private val http by lazy { OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build() }

    /**
     * The tutor whose code this is, or null for a wrong one.
     * [IOException] with a message for the user: no connection, or too many wrong codes lately.
     */
    suspend fun check(code: String, url: String = BuildConfig.SUPABASE_URL, key: String = BuildConfig.SUPABASE_KEY): String? {
        val answer = rpc(url, key, "tutor_unlock", JSONObject().put("p_code", code.trim()))
        return JSONTokener(answer).nextValue() as? String
    }

    /** Whether the tutor [id] still has the mode; null when the server can't be asked (the mode stays until it can). */
    suspend fun isActive(id: String, url: String = BuildConfig.SUPABASE_URL, key: String = BuildConfig.SUPABASE_KEY): Boolean? =
        runCatching { rpc(url, key, "tutor_active", JSONObject().put("p_id", id)) }.getOrNull()?.let { it == "true" }

    private suspend fun rpc(url: String, key: String, name: String, body: JSONObject): String = withContext(Dispatchers.IO) {
        if (url.isEmpty() || key.isEmpty()) throw IOException("Вход тьютора недоступен в этой сборке")
        val request = Request.Builder().url("${url.trimEnd('/')}/rest/v1/rpc/$name")
            .header("apikey", key)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val (code, text) = try {
            http.newCall(request).execute().use { it.code to it.body.string() }
        } catch (e: IOException) {
            throw IOException("Нет связи с сервером, попробуйте позже", e)
        }
        when {
            code in 200..299 -> text.trim()
            "too many attempts" in text -> throw IOException("Слишком много попыток. Попробуйте через 10 минут")
            else -> throw IOException("Сервер ответил $code, попробуйте позже")
        }
    }
}
