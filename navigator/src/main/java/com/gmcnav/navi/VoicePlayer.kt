package com.gmcnav.navi

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.gmcnav.navi.core.Prompt
import java.util.Locale

/**
 * Says prompts with the phone's speech synthesis, in Russian: inside Lecturial the recorded voice isn't shipped, and every
 * prompt already carries its text. An urgent prompt replaces whatever is being said; others are queued. Navigation-guidance
 * audio attributes with transient ducking focus. Without a Russian voice nothing is said, and [onReady] tells the screen.
 *
 * shortcut: a queued prompt is said however late it comes up (the recordings dropped one 3 s late); the prompts are short.
 */
class VoicePlayer(ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
    var muted = false
    var onSpoken: ((Prompt) -> Unit)? = null
    /** Called once speech synthesis has started: true with a Russian voice, false without one. */
    var onReady: ((Boolean) -> Unit)? = null

    private var ready = false
    private var released = false
    private var nextId = 0

    // The callback can come before the constructor returns; posting it keeps [tts] assigned by then.
    private val tts: TextToSpeech = TextToSpeech(ctx.applicationContext) { status -> main.post { onInit(status) } }

    private fun onInit(status: Int) {
        if (released) return
        val language = if (status == TextToSpeech.SUCCESS) tts.setLanguage(Locale.forLanguageTag("ru-RU")) else TextToSpeech.LANG_NOT_SUPPORTED
        ready = language != TextToSpeech.LANG_MISSING_DATA && language != TextToSpeech.LANG_NOT_SUPPORTED
        if (ready) {
            tts.setAudioAttributes(attrs)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { main.post { if (!tts.isSpeaking) am.abandonAudioFocusRequest(focus) } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = onDone(utteranceId)
            })
        }
        onReady?.invoke(ready)
    }

    fun say(p: Prompt) {
        if (muted || !ready || released || p.text.isBlank()) return
        am.requestAudioFocus(focus)
        onSpoken?.invoke(p)
        tts.speak(p.text, if (p.urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "prompt-${nextId++}")
    }

    fun stopAll() {
        if (ready) tts.stop()
        am.abandonAudioFocusRequest(focus)
    }

    fun release() {
        stopAll()
        released = true
        tts.shutdown()
    }
}
