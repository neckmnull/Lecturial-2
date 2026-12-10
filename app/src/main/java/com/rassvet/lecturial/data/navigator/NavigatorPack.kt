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
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch { lks.state.map { it.connected }.distinctUntilChanged().collect { if (!it) forget() } }
    }

    /** Makes the data ready when the user may have it (the navigator tab asks when it is shown). */
    fun ensure() { scope.launch { load() } }

    private suspend fun load() = mutex.withLock {
        if (SitePack.ready) { _state.value = State.Ready; return@withLock }
        val cookies = lks.sessionCookies()
        // signed out while the navigator wasn't around: what it left goes now
        if (cookies == null) { file.delete(); prefs.edit().clear().apply(); _state.value = State.NeedLks; return@withLock }
        _state.value = State.Loading
        _state.value = try {
            val key = prefs.getString(KEY, null)?.let(secrets::decrypt)
            val cached = if (key != null && file.isFile) runCatching { decrypt(file.readBytes(), key) }.getOrNull() else null
            val zip = cached ?: download(cookies)
            if (zip == null) State.NeedLks
            else {
                withContext(Dispatchers.Main) { SitePack.install(zip) }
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

    /** The decrypted zip, or null when LKS says the session is over. */
    private fun download(cookies: String): ByteArray? {
        if (accessUrl.isEmpty()) throw IOException("Навигатор пока недоступен в этой сборке")
        val ask = Request.Builder().url(accessUrl)
            .post(JSONObject().put("lks", cookies).toString().toRequestBody("application/json".toMediaType()))
            .build()
        val (url, key) = http.newCall(ask).execute().use { r ->
            if (r.code == 403) return null
            if (!r.isSuccessful) throw IOException("Сервер навигатора ответил ${r.code}")
            val o = JSONObject(r.body.string())
            o.getString("url") to o.getString("key")
        }
        if (!url.startsWith("https://")) throw IOException("Неверный адрес карты")
        val blob = http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Карта корпуса не загрузилась (${r.code})")
            r.body.bytes()
        }
        val zip = decrypt(blob, key)
        file.parentFile?.mkdirs()
        File(file.path + ".part").apply { writeBytes(blob); renameTo(file) }
        prefs.edit().putString(KEY, secrets.encrypt(key)).apply()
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
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(java.util.Base64.getDecoder().decode(keyBase64.trim()), "AES"), GCMParameterSpec(128, blob, 0, 12))
            cipher.updateAAD(AAD)
            return cipher.doFinal(blob, 12, blob.size - 12)
        }
    }
}
