package com.rassvet.lecturial.data.supabase

import android.content.Context
import com.rassvet.lecturial.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * A week of a group's schedule as the site sent it, published and signed by the server (see supabase/schema.sql and
 * supabase/functions/submit-schedule). [payload] and [signature] travel as they are, so a phone can pass the week on
 * (over Bluetooth) and the next one still checks it against the key built into the app.
 */
class SignedWeek(
    val group: String,
    val weekStart: LocalDate,
    val fetchedAt: Instant,
    /** The site's Livewire data of the week, with its "events": what LivewireEventParser reads. */
    val siteData: String,
    /** Curators' changes as they were when the server signed the week. */
    val overrides: List<ScheduleOverride>,
    val payload: String,
    val signature: String,
)

/**
 * The shared cache of the schedule: one call tells this phone the group's published weeks and whether it should be
 * the one to load the site this time (a lease, about twice an hour per group, not at night); the weeks it loads go
 * back to the server, which confirms changes with a second phone before publishing them.
 */
class SharedSchedule(
    context: Context,
    private val url: String = BuildConfig.SUPABASE_URL,
    private val key: String = BuildConfig.SUPABASE_KEY,
    private val publicKey: String = BuildConfig.SNAPSHOT_PUBLIC_KEY,
    private val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build(),
) {
    val enabled: Boolean get() = url.isNotEmpty() && key.isNotEmpty() && publicKey.isNotEmpty()

    /** A random id of this installation: the server lets a second, different phone confirm a changed week. */
    private val install: String = context.getSharedPreferences("shared_schedule", Context.MODE_PRIVATE).let { prefs ->
        prefs.getString("install", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("install", it).apply() }
    }

    /** Signed weeks as they came, to pass on over Bluetooth (one file per group and week, gone after two weeks). */
    private val kept = File(context.filesDir, "signed-weeks")

    private fun keptFile(group: String, weekStart: LocalDate): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(group.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(kept, "${hash}_$weekStart.json")
    }

    /** The kept week of [group], checked again (a file can be changed on a rooted phone), or null. */
    suspend fun kept(group: String, weekStart: LocalDate): SignedWeek? = withContext(Dispatchers.IO) {
        runCatching {
            val o = Json.parseToJsonElement(keptFile(group, weekStart).readText()).jsonObject
            openSignedWeek(o.getValue("payload").jsonPrimitive.content, o.getValue("signature").jsonPrimitive.content, publicKey)
                ?.takeIf { it.group == group && it.weekStart == weekStart }
        }.getOrNull()
    }

    /** Keeps [week] unless a week loaded later is kept already. */
    suspend fun keep(week: SignedWeek) {
        val older = kept(week.group, week.weekStart)
        if (older != null && !week.fetchedAt.isAfter(older.fetchedAt)) return
        withContext(Dispatchers.IO) {
            kept.mkdirs()
            val stale = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(14)
            kept.listFiles()?.filter { it.lastModified() < stale }?.forEach { it.delete() }
            keptFile(week.group, week.weekStart)
                .writeText(buildJsonObject { put("payload", week.payload); put("signature", week.signature) }.toString())
        }
    }

    class Answer(val weeks: List<SignedWeek>, val lease: String?)

    suspend fun want(group: String, from: LocalDate, to: LocalDate): Answer = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("p_group", group); put("p_from", from.toString()); put("p_to", to.toString()); put("p_install", install) }
        val answer = Json.parseToJsonElement(post("$url/rest/v1/rpc/want_schedule", body.toString())).jsonObject
        Answer(
            weeks = (answer["snapshots"] as? JsonArray).orEmpty().mapNotNull { row ->
                runCatching {
                    val o = row.jsonObject
                    val payload = o["payload"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content ?: return@runCatching null
                    val signature = o["signature"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content ?: return@runCatching null
                    openSignedWeek(payload, signature, publicKey)?.takeIf { it.group == group }
                }.getOrNull()
            },
            lease = answer["lease"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content,
        )
    }

    /** The weeks this phone loaded under [lease]: the site's data of each, unparsed. */
    suspend fun submit(group: String, lease: String, weeks: List<Pair<LocalDate, String>>) = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("group", group); put("lease", lease); put("install", install)
            put("weeks", buildJsonArray {
                weeks.forEach { (start, events) ->
                    add(buildJsonObject { put("weekStart", start.toString()); put("events", Json.parseToJsonElement(events)) })
                }
            })
        }
        post("$url/functions/v1/submit-schedule", body.toString())
    }

    private fun post(endpoint: String, body: String): String {
        val request = Request.Builder().url(endpoint).header("apikey", key)
            .post(body.toRequestBody("application/json".toMediaType())).build()
        return http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Supabase: HTTP ${response.code}" }
            response.body.string()
        }
    }
}

/** The week in a signed payload, or null when the signature doesn't match [publicKey] or the payload isn't one. */
fun openSignedWeek(payload: String, signature: String, publicKey: String): SignedWeek? = runCatching {
    if (!verifySignature(Base64.getDecoder().decode(publicKey), payload, Base64.getDecoder().decode(signature))) return null
    val o = Json.parseToJsonElement(payload).jsonObject
    if (o["v"]?.jsonPrimitive?.content != "1") return null
    SignedWeek(
        group = (o.getValue("group") as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: return null,
        weekStart = LocalDate.parse(o.getValue("weekStart").jsonPrimitive.content),
        fetchedAt = Instant.parse(o.getValue("fetchedAt").jsonPrimitive.content),
        siteData = (o.getValue("data") as JsonObject).toString(),
        overrides = parseOverrides(o["overrides"] as? JsonArray ?: JsonArray(emptyList())),
        payload = payload,
        signature = signature,
    )
}.getOrNull()

/** ECDSA P-256 / SHA-256 as WebCrypto signs it: the signature is raw r‖s (64 bytes), Java wants it DER-encoded. */
internal fun verifySignature(spki: ByteArray, payload: String, rawSignature: ByteArray): Boolean {
    if (rawSignature.size != 64) return false
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
    return Signature.getInstance("SHA256withECDSA").run {
        initVerify(key)
        update(payload.toByteArray(Charsets.UTF_8))
        verify(rawToDer(rawSignature))
    }
}

internal fun rawToDer(raw: ByteArray): ByteArray {
    fun integer(bytes: ByteArray): ByteArray {
        var start = 0
        while (start < bytes.size - 1 && bytes[start] == 0.toByte()) start++
        val trimmed = bytes.copyOfRange(start, bytes.size)
        val value = if (trimmed[0] < 0) byteArrayOf(0) + trimmed else trimmed
        return byteArrayOf(0x02, value.size.toByte()) + value
    }
    val body = integer(raw.copyOfRange(0, 32)) + integer(raw.copyOfRange(32, 64))
    return byteArrayOf(0x30, body.size.toByte()) + body
}
