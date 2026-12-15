package com.rassvet.lecturial.data.navigator

import android.content.Context
import com.gmcnav.navi.SitePack
import com.rassvet.lecturial.BuildConfig
import com.rassvet.lecturial.data.lks.LksRepository
import com.rassvet.lecturial.data.local.SecretBox
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * The navigator's building data. It is not in the APK and not in git: the Yandex function navi-access
 * (yandex/navi-access) checks the student's LKS sign-in and only then gives the address and key of the encrypted
 * pack (tools/navi_pack.py). On the phone the pack stays as downloaded, its key sealed by the Android keystore;
 * it is decrypted only in memory. Signing out of LKS deletes both.
 */
class NavigatorPack(
    private val app: Context,
    private val lks: LksRepository,
    private val accessUrl: String = BuildConfig.NAVI_ACCESS_URL,
) {
    sealed interface State {
        /** Not signed in to LKS (or the session lapsed): the navigator stays closed. */
        data object NeedLks : State
        data object Loading : State
        data object Ready : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(if (SitePack.ready) State.Ready else State.NeedLks)
    val state: StateFlow<State> = _state.asStateFlow()

    private val prefs = app.getSharedPreferences("navi_pack", Context.MODE_PRIVATE)
    private val secrets = SecretBox("lecturial_navi_pack")
    private val file = File(app.noBackupFilesDir, "navi/pack.bin")
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).build()
    private val checkHttp = http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build()
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch { lks.state.map { it.connected }.distinctUntilChanged().collect { if (!it) forget() } }
    }

    /** Makes the data ready when the user may have it (the navigator tab asks when it is shown). */
    fun ensure() { scope.launch { load() } }

    /** The pack as it already lies on the phone, decrypted in memory; no network (work in the background). */
    internal fun cachedZip(): ByteArray? = runCatching {
        val key = prefs.getString(KEY, null)?.let(secrets::decrypt) ?: return null
        if (lks.sessionCookies() == null || !file.isFile) null else decrypt(file.readBytes(), key)
    }.getOrNull()

    private suspend fun load() = mutex.withLock {
        val due = System.currentTimeMillis() - prefs.getLong("last_check_ms", 0) >= TimeUnit.DAYS.toMillis(1)
        if (SitePack.ready && !due) { _state.value = State.Ready; return@withLock }
        // signed out while the navigator wasn't around: what it left goes now
        if (lks.sessionCookies() == null) { file.delete(); prefs.edit().clear().apply(); _state.value = State.NeedLks; return@withLock }
        if (!SitePack.ready) _state.value = State.Loading
        _state.value = try {
            val key = prefs.getString(KEY, null)?.let(secrets::decrypt)
            val cached = if (key != null && file.isFile) runCatching { decrypt(file.readBytes(), key) }.getOrNull() else null
            val zip = if (cached != null) {
                if (due) updated() ?: cached else cached
            } else download()
            if (zip == null) State.NeedLks
            else {
                if (!SitePack.ready || zip !== cached) withContext(Dispatchers.Main) { SitePack.install(zip) }
                State.Ready
            }
        } catch (e: IOException) {
            State.Failed(e.message ?: "Нет связи")
        } catch (e: java.security.GeneralSecurityException) {
            State.Failed("Карта корпуса пришла повреждённой")
        } catch (e: org.json.JSONException) {
            State.Failed("Сервер навигатора ответил непонятно")
        }
    }

    /** A failed check or refresh must not make an offline navigator lose its cached map. */
    private suspend fun updated(): ByteArray? {
        prefs.edit().putLong("last_check_ms", System.currentTimeMillis()).apply()
        return runCatching {
            val url = prefs.getString("url", null) ?: return@runCatching download()
            val changed = checkHttp.newCall(Request.Builder().url(url).head().build()).execute().use { r ->
                if (!r.isSuccessful) return@runCatching null
                val etag = prefs.getString("etag", null)
                if (etag != null) r.header("ETag") != etag
                else r.header("Last-Modified") != prefs.getString("last_modified", null)
            }
            if (changed) download() else null
        }.getOrNull()
    }

    /** The decrypted zip, or null when LKS says the session is over. */
    private suspend fun download(): ByteArray? {
        if (accessUrl.isEmpty()) throw IOException("Навигатор пока недоступен в этой сборке")
        val cookies = lks.shortSessionCookies() ?: return null
        val ask = Request.Builder().url(accessUrl)
            .post(JSONObject().put("lks", cookies).toString().toRequestBody("application/json".toMediaType()))
            .build()
        val (url, key) = http.newCall(ask).execute().use { r ->
            if (r.code == 403) return null
            if (!r.isSuccessful) throw IOException("Сервер навигатора ответил ${r.code}")
            val o = JSONObject(r.body.string())
            o.getString("url") to o.getString("key")
        }
        if (url.toHttpUrlOrNull()?.isHttps != true) throw IOException("Неверный адрес карты")
        val (blob, etag, modified) = http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Карта корпуса не загрузилась (${r.code})")
            Triple(r.body.bytes(), r.header("ETag"), r.header("Last-Modified"))
        }
        val zip = decrypt(blob, key)
        val sealedKey = secrets.encrypt(key)
        file.parentFile?.mkdirs()
        File(file.path + ".part").apply {
            writeBytes(blob)
            if (!renameTo(file)) {
                copyTo(file, overwrite = true)
                delete()
            }
        }
        prefs.edit().putString(KEY, sealedKey).putString("url", url)
            .putString("etag", etag).putString("last_modified", if (etag == null) modified else null)
            .putLong("last_check_ms", System.currentTimeMillis()).apply()
        return zip
    }

    /** Deletes the pack and its key; the navigator's models go when its screen closes. */
    private suspend fun forget() = mutex.withLock {
        file.delete()
        prefs.edit().clear().apply()
        withContext(Dispatchers.Main) { SitePack.clear() }
        _state.value = State.NeedLks
    }

    companion object {
        private const val KEY = "key"
        private val AAD = "lecturial-navi-pack-v1".toByteArray()

        /** 12-byte nonce + AES-256-GCM(zip) (tools/navi_pack.py); throws when the key or the data is wrong. */
        internal fun decrypt(blob: ByteArray, keyBase64: String): ByteArray {
            if (blob.size < 28) throw java.security.GeneralSecurityException("Truncated pack")
            val key = try {
                java.util.Base64.getDecoder().decode(keyBase64.trim())
            } catch (e: IllegalArgumentException) {
                throw java.security.GeneralSecurityException("Invalid pack key", e)
            }
            if (key.size != 32) throw java.security.GeneralSecurityException("Invalid pack key length")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob, 0, 12))
            cipher.updateAAD(AAD)
            return cipher.doFinal(blob, 12, blob.size - 12)
        }
    }
}
