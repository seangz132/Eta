package io.github.mangi.eta.agent.voice.asr

import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import io.github.mangi.eta.agent.voice.ui.EtaSpeechPhase
import io.github.mangi.eta.agent.voice.audio.SpeechAudioCapture
import io.github.mangi.eta.agent.voice.audio.SpeechAudioLease
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechRecorder
import io.github.mangi.eta.agent.voice.audio.collectSpeechAudio
import io.github.mangi.eta.agent.voice.audio.speechFailure
import io.github.mangi.eta.agent.voice.audio.validateSpeechSettings

internal data class SpeechInputState(
    val phase: EtaSpeechPhase = EtaSpeechPhase.IDLE,
    val preview: String = "",
    val level: Float = 0f,
    val progress: String = "",
    val error: String? = null,
    val configureAvailable: Boolean = false,
    val holdToTalk: Boolean = false,
) {
    val active: Boolean get() = phase != EtaSpeechPhase.IDLE
}

internal class SpeechInputController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val automaticEndpoint: Boolean = false,
    private val beforeCapture: () -> Unit = {},
    private val afterCapture: () -> Unit = {},
    private val refiner: SpeechTranscriptRefiner = SpeechTranscriptRefiner(),
    private val createRecorder: () -> SpeechAudioCapture = ::SpeechRecorder,
    private val recognizeStream: suspend (
        SpeechSettings,
        SpeechCredentials,
        ReceiveChannel<ByteArray>,
        () -> Unit,
        (String) -> Unit,
        () -> Unit,
        Int,
    ) -> String = ::recognizeSpeechStream,
    private val recognizeFile: suspend (
        Context,
        SpeechSettings,
        SpeechCredentials,
        ByteArray,
        (String) -> Unit,
    ) -> String = ::recognizeSpeechFile,
    private val loadSettings: suspend () -> SpeechSettings = SpeechSettingsRepository::settings,
    private val loadCredentials: suspend () -> SpeechCredentials = { SpeechSettingsRepository.credentials(context) },
    private val onHoldResult: ((String) -> Unit)? = null,
    private val onResult: (String) -> Unit,
) {
    private val mutableState = MutableStateFlow(SpeechInputState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var finishRequested = false
    private var job: Job? = null
    private var recorder: SpeechAudioCapture? = null
    private var nativeSession: NativeSpeechSession? = null
    private var lease: SpeechAudioLease? = null
    private var capturing = false

    /**
     * [holdToTalk] 表示用户按住说话：松手才结束，期间的停顿不会自动发送。
     * 停顿自动发送只对构造时声明 [automaticEndpoint] 的入口生效，聊天听写始终等待用户确认。
     */
    fun start(settings: SpeechSettings? = null, credentials: SpeechCredentials? = null, holdToTalk: Boolean = false) {
        cancel()
        val session = generation
        mutableState.value = SpeechInputState(
            phase = EtaSpeechPhase.STARTING,
            progress = AppStrings.get(R.string.voice_i18n_progress_connecting, "Connecting"),
            holdToTalk = holdToTalk,
        )
        job = scope.launch(Dispatchers.Main.immediate) {
            try {
                val rawConfig = settings ?: loadSettings()
                if (!rawConfig.recognitionEnabled) return@launch
                lease = SpeechAudioLease(context) { cancel() }.also { it.acquire(playback = false) }
                val rawSecrets = credentials ?: loadCredentials()
                val (config, secrets) = SpeechSettingsRepository.resolveDeepSeekFallback(rawConfig, rawSecrets)
                validateSpeechSettings(config, secrets, synthesis = false)
                val endpointSilenceMs = if (automaticEndpoint && !holdToTalk) config.autoSendSilenceMs else 0
                fun update(transform: (SpeechInputState) -> SpeechInputState) {
                    scope.launch(Dispatchers.Main.immediate) {
                        if (generation == session) mutableState.value = transform(mutableState.value)
                    }
                }
                val text = if (config.asr == AsrProvider.ANDROID_NATIVE) {
                    val native = NativeSpeechSession()
                    nativeSession = native
                    beforeCapture()
                    capturing = true
                    try {
                        recognizeNativeSpeech(
                            context = context,
                            language = config.language.ifBlank { "en-US" },
                            holdToTalk = holdToTalk,
                            automaticEndpoint = automaticEndpoint,
                            endpointSilenceMs = endpointSilenceMs,
                            session = native,
                            onReady = {
                                update {
                                    it.copy(
                                        phase = EtaSpeechPhase.LISTENING,
                                        progress = if (it.holdToTalk) {
                                            AppStrings.get(
                                                R.string.voice_i18n_progress_hold_to_talk,
                                                "Release to send, slide away to cancel",
                                            )
                                        } else {
                                            AppStrings.get(
                                                R.string.voice_i18n_progress_listening_tap_done,
                                                "Listening, tap Done to finish",
                                            )
                                        },
                                    )
                                }
                            },
                            onPreview = { preview -> update { it.copy(preview = preview) } },
                            onLevel = { level -> update { it.copy(level = level) } },
                            onEndpoint = {
                                update {
                                    it.copy(
                                        phase = EtaSpeechPhase.RECOGNIZING,
                                        progress = AppStrings.get(R.string.voice_i18n_progress_recognizing, "Recognizing"),
                                        level = 0f,
                                    )
                                }
                            },
                        )
                    } finally {
                        if (generation == session) releaseCapture()
                        nativeSession = null
                    }
                } else {
                val audio = createRecorder()
                recorder = audio
                coroutineScope {
                    var recording: Job? = null
                    val begin = {
                        if (recording == null) {
                            beforeCapture()
                            capturing = true
                            recording = launch {
                                try {
                                    audio.record(
                                        onReady = {
                                            update {
                                                it.copy(
                                                    phase = EtaSpeechPhase.LISTENING,
                                                    progress = if (it.holdToTalk) {
                                                        AppStrings.get(
                                                            R.string.voice_i18n_progress_hold_to_talk,
                                                            "Release to send, slide away to cancel",
                                                        )
                                                    } else {
                                                        AppStrings.get(
                                                            R.string.voice_i18n_progress_listening_tap_done,
                                                            "Listening, tap Done to finish",
                                                        )
                                                    },
                                                )
                                            }
                                        },
                                        onLevel = { level -> update { it.copy(level = level) } },
                                    )
                                } finally {
                                    if (generation == session) releaseCapture()
                                }
                                update {
                                    it.copy(
                                        phase = EtaSpeechPhase.RECOGNIZING,
                                        level = 0f,
                                        progress = if (it.holdToTalk) {
                                            AppStrings.get(
                                                R.string.voice_i18n_progress_recognizing_and_sending,
                                                "Recognizing and sending",
                                            )
                                        } else {
                                            AppStrings.get(R.string.voice_i18n_progress_recognizing, "Recognizing")
                                        },
                                    )
                                }
                            }
                        }
                        Unit
                    }
                    try {
                        if (SpeechModelCatalog.asrCapabilities(config.asr).streaming) {
                            recognizeStream(
                                config,
                                secrets,
                                audio.frames,
                                begin,
                                { preview -> update { it.copy(preview = preview) } },
                                { audio.finish() },
                                endpointSilenceMs,
                            )
                        } else {
                            begin()
                            val wav = withTimeout(65_000) { collectSpeechAudio(audio.frames) }
                            // 关闭通道可能同步唤醒收集器，旧会话不能在取消传播完成前启动请求。
                            coroutineContext.ensureActive()
                            if (generation != session) throw CancellationException("Speech session replaced")
                            recognizeFile(context, config, secrets, wav) { progress ->
                                update { it.copy(phase = EtaSpeechPhase.RECOGNIZING, progress = progress) }
                            }
                        }
                    } finally {
                        audio.cancel()
                        recording?.cancel()
                    }
                }
                }
                if (text.isBlank()) {
                    throw SpeechFailure(
                        SpeechErrorCode.NO_SPEECH,
                        AppStrings.get(R.string.voice_i18n_no_speech_recognized, "No speech was recognized. Please try again."),
                    )
                }
                val normalized = EnglishVocabulary.normalize(text, config.customVocabulary)
                val final = refined(session, config.refineTranscript, normalized, config.customVocabulary)
                if (generation == session) {
                    val holdMode = mutableState.value.holdToTalk
                    cancel()
                    if (holdMode && onHoldResult != null) {
                        onHoldResult(final)
                    } else {
                        onResult(final)
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (generation == session) {
                    val failure = error.speechFailure()
                    AndroidAgentLogger.warn("Eta speech recognition failed: code=${failure.code} type=${error.javaClass.simpleName}")
                    cancel()
                    mutableState.value = SpeechInputState(
                        error = failure.userMessage,
                        configureAvailable = failure.code == SpeechErrorCode.CONFIGURATION ||
                            failure.code == SpeechErrorCode.CREDENTIALS ||
                            failure.code == SpeechErrorCode.AUTHENTICATION,
                    )
                }
            } finally {
                if (generation == session) cancel()
            }
        }
    }

    /** 纠错失败不影响交付；只有纠错仍属于当前会话时才展示进度。 */
    private suspend fun refined(
        session: Long,
        refineTranscript: Boolean,
        text: String,
        customVocabulary: List<String>,
    ): String {
        if (!refineTranscript || generation != session) return text
        mutableState.value = mutableState.value.copy(
            phase = EtaSpeechPhase.RECOGNIZING,
            preview = text,
            progress = AppStrings.get(R.string.voice_i18n_progress_refining, "Proofreading"),
            level = 0f,
        )
        return try {
            EnglishVocabulary.normalize(refiner.refine(text, customVocabulary), customVocabulary)
        } catch (error: Exception) {
            if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
            val failure = error.speechFailure()
            AndroidAgentLogger.warn("Eta speech refine skipped: code=${failure.code} type=${error.javaClass.simpleName}")
            text
        }
    }

    fun finish() {
        if (!mutableState.value.active || finishRequested) return
        finishRequested = true
        if (mutableState.value.phase == EtaSpeechPhase.STARTING) { cancel(); return }
        recorder?.finish()
        nativeSession?.requestStop()
        val progressText = if (mutableState.value.holdToTalk) {
            AppStrings.get(R.string.voice_i18n_progress_recognizing_and_sending, "Recognizing and sending")
        } else {
            AppStrings.get(R.string.voice_i18n_progress_recognizing, "Recognizing")
        }
        mutableState.value = mutableState.value.copy(phase = EtaSpeechPhase.RECOGNIZING, progress = progressText, level = 0f)
    }

    fun cancel() {
        generation++
        finishRequested = false
        // 先取消识别协程，避免关闭录音通道被当作正常录音完成而提交请求。
        job?.cancel(); job = null
        recorder?.cancel(); recorder = null
        nativeSession?.release(); nativeSession = null
        releaseCapture()
        lease?.close(); lease = null
        mutableState.value = SpeechInputState()
    }

    private fun releaseCapture() {
        if (capturing) afterCapture()
        capturing = false
    }
}
