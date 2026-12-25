package io.github.mangi.eta.agent.voice.audio

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.data.repository.SpeechCredentialsUnavailable
import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class SpeechErrorCode {
    CONFIGURATION, CREDENTIALS, PERMISSION, AUDIO, NETWORK, TIMEOUT, AUTHENTICATION,
    RATE_LIMITED, SERVER, PROTOCOL, NO_SPEECH, BACKPRESSURE, STORAGE,
}

internal class SpeechFailure(val code: SpeechErrorCode, val userMessage: String) : IOException(code.name)

internal fun Throwable.speechFailure(): SpeechFailure = when (this) {
    is SpeechFailure -> this
    is SpeechCredentialsUnavailable -> SpeechFailure(
        SpeechErrorCode.CREDENTIALS,
        AppStrings.get(R.string.voice_i18n_credentials_decrypt_failed, "Unable to decrypt speech credentials. Please re-enter and save them."),
    )
    is SecurityException -> SpeechFailure(
        SpeechErrorCode.PERMISSION,
        AppStrings.get(R.string.voice_i18n_mic_permission_required, "Please allow Eta to use the microphone"),
    )
    is kotlinx.coroutines.TimeoutCancellationException -> SpeechFailure(
        SpeechErrorCode.TIMEOUT,
        AppStrings.get(R.string.voice_i18n_service_timeout, "Speech service timed out. Please try again."),
    )
    is IOException -> SpeechFailure(
        SpeechErrorCode.NETWORK,
        AppStrings.get(R.string.voice_i18n_network_unavailable, "Unable to connect to the speech service. Check your network."),
    )
    else -> SpeechFailure(
        SpeechErrorCode.PROTOCOL,
        AppStrings.get(R.string.voice_i18n_service_unreadable_data, "The speech service returned unreadable data"),
    )
}

internal fun validateSpeechSettings(
    settings: SpeechSettings,
    secrets: SpeechCredentials,
    synthesis: Boolean,
    hasProviderDeepSeekKey: Boolean = false,
) {
    if (!synthesis && !settings.recognitionEnabled) return
    fun required(value: String, nameResId: Int, fallbackName: String) {
        if (value.isBlank()) {
            val name = AppStrings.get(nameResId, fallbackName)
            throw SpeechFailure(
                SpeechErrorCode.CONFIGURATION,
                AppStrings.get(R.string.voice_i18n_config_required_field, "Please configure %1\$s first", name),
            )
        }
    }
    if (synthesis) {
        val resolved = SpeechModelCatalog.resolveTts(settings)
        when (settings.tts) {
            TtsProvider.NONE -> throw SpeechFailure(
                SpeechErrorCode.CONFIGURATION,
                AppStrings.get(R.string.voice_i18n_config_tts_required, "Configure spoken answers in Settings first"),
            )
            TtsProvider.ANDROID_NATIVE -> Unit
            TtsProvider.QWEN -> {
                required(secrets.qwenTts, R.string.voice_i18n_field_qwen_tts_api_key, "Qwen TTS API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "speech model")
                required(settings.qwenVoice, R.string.voice_i18n_field_voice, "a voice")
                speechBaseUrl(settings.qwenTts.endpoint())
            }
            TtsProvider.DOUBAO -> {
                val isV3 = SpeechModelCatalog.isDoubaoTtsV3(resolved.modelId)
                required(secrets.doubaoTts, R.string.voice_i18n_field_doubao_tts_credentials, "Doubao TTS credentials")
                if (isV3) {
                    required(resolved.modelId, R.string.voice_i18n_field_tts_model, "speech model")
                } else {
                    required(resolved.modelId, R.string.voice_i18n_field_doubao_resource_id, "Resource ID")
                }
                required(SpeechModelCatalog.voiceFor(settings, TtsProvider.DOUBAO), R.string.voice_i18n_field_voice, "a voice")
                speechBaseUrl(settings.doubaoTts.resolvedTtsBaseUrl(isV3))
                if (!isV3 && settings.doubaoTts.legacyAuth) {
                    required(settings.doubaoTts.appId, R.string.voice_i18n_field_doubao_app_id, "Doubao App ID")
                }
            }
            TtsProvider.GEMINI -> {
                required(secrets.geminiTts, R.string.voice_i18n_field_gemini_tts_api_key, "Gemini TTS API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "speech model")
                required(settings.geminiTts.voice, R.string.voice_i18n_field_voice, "a voice")
                speechBaseUrl(settings.geminiTts.baseUrl)
                if (settings.geminiTts.style.length > MAX_STYLE_LENGTH) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_style_too_long, "Keep the reading style within 500 characters"),
                    )
                }
            }
            TtsProvider.MINIMAX -> {
                required(secrets.minimaxTts, R.string.voice_i18n_field_minimax_tts_api_key, "MiniMax TTS API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "speech model")
                required(settings.minimaxTts.voice, R.string.voice_i18n_field_voice, "a voice")
                speechBaseUrl(settings.minimaxTts.baseUrl)
                if (settings.minimaxTts.speed !in 0.5f..2f) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_minimax_speed_range, "MiniMax speaking speed must be between 0.5x and 2x"),
                    )
                }
            }
            TtsProvider.MIMO -> {
                required(secrets.mimoTts, R.string.voice_i18n_field_mimo_tts_api_key, "MiMo TTS API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "speech model")
                required(settings.mimoTts.voice, R.string.voice_i18n_field_voice, "a voice")
                speechBaseUrl(settings.mimoTts.baseUrl)
                if (settings.mimoTts.style.length > MAX_STYLE_LENGTH) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_style_too_long, "Keep the reading style within 500 characters"),
                    )
                }
            }
            TtsProvider.DEEPSEEK -> {
                if (!hasProviderDeepSeekKey) {
                    required(secrets.deepseekTts, R.string.voice_i18n_field_deepseek_tts_api_key, "DeepSeek TTS API Key")
                }
                required(settings.deepseekTts.voice, R.string.voice_i18n_field_voice, "a voice")
                speechBaseUrl(settings.deepseekTts.baseUrl)
            }
            TtsProvider.OPENAI_COMPATIBLE -> {
                required(secrets.openaiTts, R.string.voice_i18n_field_openai_tts_api_key, "OpenAI-compatible TTS API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "speech model")
                required(settings.openaiTts.voice, R.string.voice_i18n_field_voice, "a voice")
                speechBaseUrl(settings.openaiTts.baseUrl)
                if (settings.openaiTts.speed !in 0.25f..4f) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_openai_speed_range, "Speed must be between 0.25× and 4×"),
                    )
                }
                if (settings.openaiTts.instructions.length > MAX_STYLE_LENGTH) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_style_too_long, "Keep the reading style within 500 characters"),
                    )
                }
            }
        }
    } else {
        val resolved = SpeechModelCatalog.resolveAsr(settings)
        when (settings.asr) {
            AsrProvider.ANDROID_NATIVE -> Unit
            AsrProvider.MIMO -> {
                required(secrets.mimoAsr, R.string.voice_i18n_field_mimo_asr_api_key, "MiMo recognition API Key")
                required(resolved.modelId, R.string.voice_i18n_field_asr_model, "recognition model")
                speechBaseUrl(settings.mimoAsr.baseUrl)
            }
            AsrProvider.DEEPSEEK -> {
                if (!hasProviderDeepSeekKey) {
                    required(secrets.deepseekAsr, R.string.voice_i18n_field_deepseek_asr_api_key, "DeepSeek recognition API Key")
                }
                speechBaseUrl(settings.deepseekAsr.baseUrl)
            }
            AsrProvider.OPENAI_COMPATIBLE -> {
                required(secrets.openaiAsr, R.string.voice_i18n_field_openai_asr_api_key, "OpenAI-compatible ASR API Key")
                required(resolved.modelId, R.string.voice_i18n_field_asr_model, "recognition model")
                speechBaseUrl(settings.openaiAsr.baseUrl)
            }
            AsrProvider.DOUBAO -> {
                required(secrets.doubaoAsr, R.string.voice_i18n_field_doubao_asr_credentials, "Doubao recognition credentials")
                required(resolved.modelId, R.string.voice_i18n_field_doubao_resource_id, "Resource ID")
                speechBaseUrl(settings.doubaoAsr.baseUrl)
                if (settings.doubaoAsr.legacyAuth) {
                    required(settings.doubaoAsr.appId, R.string.voice_i18n_field_doubao_app_id, "Doubao App ID")
                }
            }
            AsrProvider.QWEN_REALTIME,
            AsrProvider.QWEN_FLASH,
            AsrProvider.QWEN_FILE,
            -> {
                required(secrets.qwenAsr, R.string.voice_i18n_field_qwen_asr_api_key, "Qwen recognition API Key")
                required(resolved.modelId, R.string.voice_i18n_field_asr_model, "recognition model")
                speechBaseUrl(settings.qwenAsr.endpoint())
                if (settings.asr == AsrProvider.QWEN_FILE) {
                    required(settings.oss.bucket, R.string.voice_i18n_field_oss_bucket, "OSS Bucket")
                    required(settings.oss.region, R.string.voice_i18n_field_oss_region, "OSS region")
                    required(secrets.ossAccessKeyId, R.string.voice_i18n_field_oss_access_key_id, "OSS AccessKey ID")
                    required(
                        secrets.ossAccessKeySecret,
                        R.string.voice_i18n_field_oss_access_key_secret,
                        "OSS AccessKey Secret",
                    )
                    speechBaseUrl(settings.oss.endpoint)
                    if (!Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]").matches(settings.oss.bucket) ||
                        settings.oss.prefix.split('/').any { it == ".." || it == "." }
                    ) throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_oss_bucket_prefix_invalid, "Check your OSS bucket name and directory prefix"),
                    )
                }
            }
        }
    }
}

internal fun speechBaseUrl(value: String): String {
    val url = value.trim().toHttpUrlOrNull()
    if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.query != null || url.fragment != null
    ) throw SpeechFailure(
        SpeechErrorCode.CONFIGURATION,
        AppStrings.get(R.string.voice_i18n_config_base_url_invalid, "Base URL must be an HTTPS URL without credentials or query parameters"),
    )
    return url.toString().trimEnd('/')
}

private const val MAX_STYLE_LENGTH = 500
