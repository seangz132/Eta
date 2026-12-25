package io.github.mangi.eta.agent.voice.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.asr.englishSpeechLocale
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.core.AppStrings
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal class NativeSpeechEngine(context: Context) {
    private val appContext = context.applicationContext
    @Volatile private var tts: TextToSpeech? = null

    suspend fun speak(text: String, language: String, onStart: () -> Unit) = withContext(Dispatchers.Main.immediate) {
        val engine = ensureEngine()
        val locale = englishSpeechLocale(language.ifBlank { "en-US" })
        val availability = engine.setLanguage(locale)
        if (availability == TextToSpeech.LANG_MISSING_DATA || availability == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.language = Locale.US
        }
        suspendCancellableCoroutine { continuation ->
            val utteranceId = UUID.randomUUID().toString()
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = onStart()
                override fun onDone(utteranceId: String?) {
                    if (continuation.isActive) continuation.resume(Unit)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            SpeechFailure(
                                SpeechErrorCode.PROTOCOL,
                                AppStrings.get(
                                    R.string.voice_i18n_native_tts_failed,
                                    "Android text-to-speech failed. Please try again.",
                                ),
                            ),
                        )
                    }
                }
                override fun onError(utteranceId: String?, errorCode: Int) = onError(utteranceId)
            })
            continuation.invokeOnCancellation { engine.stop() }
            val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (result != TextToSpeech.SUCCESS && continuation.isActive) {
                continuation.resumeWithException(
                    SpeechFailure(
                        SpeechErrorCode.PROTOCOL,
                        AppStrings.get(
                            R.string.voice_i18n_native_tts_failed,
                            "Android text-to-speech failed. Please try again.",
                        ),
                    ),
                )
            }
        }
    }

    fun stop() {
        tts?.stop()
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private suspend fun ensureEngine(): TextToSpeech {
        tts?.let { return it }
        return suspendCancellableCoroutine { continuation ->
            lateinit var engine: TextToSpeech
            engine = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts = engine
                    if (continuation.isActive) continuation.resume(engine)
                } else if (continuation.isActive) {
                    continuation.resumeWithException(
                        SpeechFailure(
                            SpeechErrorCode.CONFIGURATION,
                            AppStrings.get(
                                R.string.voice_i18n_native_tts_unavailable,
                                "Android text-to-speech is unavailable. Install an English voice in system settings.",
                            ),
                        ),
                    )
                }
            }
            continuation.invokeOnCancellation {
                engine.shutdown()
            }
        }
    }
}
