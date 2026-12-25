package io.github.mangi.eta.agent.voice.asr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.core.AppStrings
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal class NativeSpeechSession {
    @Volatile var stopRequested: Boolean = false
        private set
    @Volatile private var recognizer: SpeechRecognizer? = null

    fun requestStop() {
        stopRequested = true
        Handler(Looper.getMainLooper()).post {
            runCatching { recognizer?.stopListening() }
        }
    }

    fun attach(recognizer: SpeechRecognizer) {
        this.recognizer = recognizer
    }

    fun release() {
        recognizer?.setRecognitionListener(null)
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }
}

internal suspend fun recognizeNativeSpeech(
    context: Context,
    language: String,
    holdToTalk: Boolean,
    automaticEndpoint: Boolean,
    endpointSilenceMs: Int,
    session: NativeSpeechSession,
    onReady: () -> Unit,
    onPreview: (String) -> Unit,
    onLevel: (Float) -> Unit,
    onEndpoint: () -> Unit,
): String = withContext(Dispatchers.Main.immediate) {
    val recognizer = SystemSpeechRecognizer.create(context)
        ?: throw SpeechFailure(
            SpeechErrorCode.CONFIGURATION,
            AppStrings.get(
                R.string.voice_i18n_native_asr_unavailable,
                "Android speech recognition is unavailable on this device. Enable Google speech services or choose another provider.",
            ),
        )
    session.attach(recognizer)
    val locale = language.trim().ifEmpty { "en-US" }.let { tag ->
        if (tag.equals("en", ignoreCase = true)) "en-US" else tag
    }
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, locale)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        val silence = when {
            holdToTalk -> 60_000
            automaticEndpoint && endpointSilenceMs > 0 -> endpointSilenceMs
            else -> 60_000
        }
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 400)
    }

    suspendCancellableCoroutine { continuation ->
        var finished = false
        var lastPartial = ""
        fun complete(text: String) {
            if (finished) return
            finished = true
            session.release()
            continuation.resume(text.trim().ifEmpty { lastPartial.trim() })
        }
        fun fail(failure: SpeechFailure) {
            if (finished) return
            finished = true
            session.release()
            continuation.resumeWithException(failure)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = onReady()
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                if (automaticEndpoint && !holdToTalk) onEndpoint()
            }
            override fun onError(error: Int) {
                if (session.stopRequested) {
                    complete(lastPartial)
                    return
                }
                val code = when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> SpeechErrorCode.PERMISSION
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> SpeechErrorCode.NETWORK
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> SpeechErrorCode.NO_SPEECH
                    else -> SpeechErrorCode.PROTOCOL
                }
                val message = when (code) {
                    SpeechErrorCode.PERMISSION -> AppStrings.get(
                        R.string.voice_i18n_mic_permission_required,
                        "Please allow Eta to use the microphone",
                    )
                    SpeechErrorCode.NO_SPEECH -> AppStrings.get(
                        R.string.voice_i18n_no_speech_recognized,
                        "No speech was recognized. Please try again.",
                    )
                    else -> AppStrings.get(
                        R.string.voice_i18n_native_asr_failed,
                        "Android speech recognition failed. Please try again.",
                    )
                }
                fail(SpeechFailure(code, message))
            }
            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                complete(text)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val preview = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                if (preview.isNotBlank()) {
                    lastPartial = preview
                    onPreview(preview)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        continuation.invokeOnCancellation {
            session.release()
        }
        runCatching { recognizer.startListening(intent) }.onFailure {
            fail(
                SpeechFailure(
                    SpeechErrorCode.PROTOCOL,
                    AppStrings.get(
                        R.string.voice_i18n_native_asr_failed,
                        "Android speech recognition failed. Please try again.",
                    ),
                ),
            )
        }
    }
}

internal fun englishSpeechLocale(language: String): Locale {
    val tag = language.trim().ifEmpty { "en-US" }
    return if (tag.equals("en", ignoreCase = true)) Locale.US else Locale.forLanguageTag(tag)
}
