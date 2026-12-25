package io.github.mangi.eta.agent.voice.asr

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechHttp
import io.github.mangi.eta.agent.voice.audio.speechBaseUrl
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.OpenAiCompatibleAsrConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal suspend fun recognizeOpenAiCompatibleSpeech(
    config: OpenAiCompatibleAsrConfig,
    key: String,
    wav: ByteArray,
): String = openAiCompatibleAsrTranscript(SpeechHttp.json(openAiCompatibleAsrRequest(config, key, wav)))

internal fun openAiCompatibleAsrRequest(
    config: OpenAiCompatibleAsrConfig,
    key: String,
    wav: ByteArray,
): Request {
    if (wav.size > MAX_OPENAI_ASR_BYTES) {
        throw SpeechFailure(
            SpeechErrorCode.AUDIO,
            AppStrings.get(R.string.voice_i18n_openai_asr_size_limit, "Recording exceeds the 25 MiB recognition limit"),
        )
    }
    val bodyBuilder = MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart(
            "file",
            "speech.wav",
            wav.toRequestBody("audio/wav".toMediaType()),
        )
        .addFormDataPart("model", config.model.trim())
        .addFormDataPart("response_format", "json")
    config.language.trim().takeIf { it.isNotEmpty() }?.let { language ->
        bodyBuilder.addFormDataPart("language", language)
    }
    return Request.Builder()
        .url(speechBaseUrl(config.baseUrl) + "/audio/transcriptions")
        .header("Authorization", "Bearer ${key.trim()}")
        .post(bodyBuilder.build())
        .build()
}

internal fun openAiCompatibleAsrTranscript(response: JSONObject): String {
    if (!response.isNull("error")) {
        throw SpeechFailure(
            SpeechErrorCode.SERVER,
            AppStrings.get(R.string.voice_i18n_openai_asr_failed, "Speech recognition failed. Check model permissions and configuration."),
        )
    }
    val text = response.opt("text") as? String
        ?: throw SpeechFailure(
            SpeechErrorCode.PROTOCOL,
            AppStrings.get(R.string.voice_i18n_openai_asr_invalid_result, "Speech recognition service did not return valid text"),
        )
    return text.trim()
}

private const val MAX_OPENAI_ASR_BYTES = 25 * 1024 * 1024
