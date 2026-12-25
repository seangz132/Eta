package io.github.mangi.eta.agent.model

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.subagent.SubagentActivitySnapshot
import io.github.mangi.eta.core.AppStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.json.JSONObject
import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.format.CitationFormatter
import io.github.mangi.eta.agent.model.format.CitationSource
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse

/**
 * 单次 Agent run 的纯编排循环。
 *
 * 一次 assistant 响应及其完整工具批次构成一个 turn；
 * steering 只在 turn 结束后注入，不能用取消网络或关闭工具资源来模拟。循环不设置本地轮次上限，
 * 由模型自然结束、取消或错误终止。
 */
internal class AgentLoop(
    private val config: AgentModelClient.ModelConfig,
    private val messages: MutableList<AgentMessage>,
    private val tools: List<AgentToolDefinition>,
    private val provider: AgentProviderClient,
    private val toolExecutor: AgentModelClient.ToolExecutor,
    private val runController: AgentRunController,
    private val traceFormatter: AgentTraceFormatter,
    private val onEvent: (AgentEvent) -> Unit,
    private val toolsForRound: (() -> List<AgentToolDefinition>)? = null,
    private val modelRetry: AgentModelRetry = AgentModelRetry(),
    private val sessionId: String = java.util.UUID.randomUUID().toString(),
    private val transcript: MutableList<AgentMessage> = mutableListOf(),
    private val systemCount: Int = 0,
    private val operationId: String = sessionId,
    private val onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
    private val onTranscript: (List<AgentModelClient.ConversationMessage>) -> Unit = {},
    private val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    private val roleplayContext: RoleplayRunContext? = null,
    initialSupplementIndex: Int = 0,
    private val maxRounds: Int? = null,
    private val repeatToolBreakerEnabled: Boolean = false,
    subagentsDigestProvider: (() -> String)? = null,
) {
    data class Result(
        val content: String,
        val reasoningContent: String,
        val stopReason: String = SubagentActivitySnapshot.STOP_COMPLETED,
        val sources: List<CitationSource> = emptyList(),
    )

    private data class ToolOutcome(
        val call: AgentModelClient.ToolCall,
        val result: AgentModelClient.ToolResult,
    )

    private var availableToolNames = emptySet<String>()
    private val accumulatedReasoning = StringBuilder()
    private val thinkingBlockStartMs = mutableMapOf<Pair<Int, Int>, Long>()
    private val toolBatchLock = Any()
    private var pendingToolImageMessage: AgentMessage.User? = null
    private var pendingToolResultImages = emptyMap<String, List<AgentModelClient.ModelImage>>()
    private val turnMetrics = TurnMetricsAccumulator()
    private var hasAssistantTextInSegment = false
    private val fetchedWebSources = mutableListOf<CitationSource>()
    private val searchedWebSources = mutableListOf<CitationSource>()
    private val retainedTurnSources = mutableListOf<CitationSource>()
    private var precedingTools: List<AgentToolDefinition>? = null
    @Volatile
    private var lastBalancedMessageEnd: Int = messages.size
    private val context = AgentContextSession(
        config, messages, systemCount, operationId, provider, runController,
        onEvent, onContextSnapshot, { transcript.size },
        roleplay = roleplayContext != null,
        mainToolsProvider = { precedingTools ?: tools },
        mainSessionId = sessionId,
        messageProjector = { source -> roleplayContext?.projectMessages(source) ?: source },
        enableCacheReuse = true,
        subagentsDigestProvider = subagentsDigestProvider,
    )
    private var supplementIndex = initialSupplementIndex

    fun contextSnapshot(): AgentContextSnapshot? = context.snapshot()

    /**
     * 供当前轮次内的 `fork=true` 子分身截取截至本轮 assistant 调用前的完整闭合历史，
     * 严格剔除瞬态观察截图与未闭合工具调用，保持与主请求一致的前缀缓存序列。
     */
    fun completedHistoryForFork(): List<AgentModelClient.ConversationMessage> = synchronized(toolBatchLock) {
        val safeEnd = lastBalancedMessageEnd.coerceIn(systemCount, messages.size)
        if (safeEnd <= systemCount) return emptyList()
        val slice = messages.subList(systemCount, safeEnd)
            .filterNot { it is AgentMessage.User && it.isTransientObservation }
        AgentConversationCodec.transcript(slice, 0)
    }

    private fun appendMessage(message: AgentMessage) {
        messages.add(message)
        transcript.add(message)
    }

    /**
     * 运行中插话等持久消息必须落在瞬态工具观察截图之前，
     * 避免下轮摘除尾部截图时改变该消息的前缀位置并击穿提示缓存断点。
     */
    private fun appendMessageBeforePendingObservation(message: AgentMessage) {
        val pending = pendingToolImageMessage
        val observationIndex = if (pending != null) {
            messages.indexOfLast { it === pending }
        } else {
            -1
        }
        if (observationIndex >= 0) {
            messages.add(observationIndex, message)
        } else {
            messages.add(message)
        }
        transcript.add(message)
    }

    private var publishedTranscriptSize = 0

    private fun publishTranscript() {
        if (publishedTranscriptSize == transcript.size) return
        onTranscript(AgentConversationCodec.transcript(transcript, 0))
        publishedTranscriptSize = transcript.size
    }

    fun compactOnly(): Result {
        context.compact(force = true)
        return Result("", "")
    }

    fun reasoningSnapshot(): String = accumulatedReasoning.toString().trim()

    fun run(): Result {
        var round = 1
        var forcedWrapUpReason: String? = null
        var lastToolBatchSignature: String? = null
        var consecutiveIdenticalBatches = 0

        while (true) {
            runController.throwIfCancelled()
            if (purpose.allowsTools && forcedWrapUpReason == null) appendPendingSteeringMessage()

            // 带签名的工具链沿用发出调用时的请求前缀，工具链完成后再刷新目录。
            val roundTools = if (SignedToolContext.hasPendingResponse(messages)) {
                precedingTools ?: tools
            } else if (purpose.allowsTools) {
                toolsForRound?.invoke() ?: tools
            } else {
                emptyList()
            }
            precedingTools = roundTools
            availableToolNames = roundTools.mapTo(mutableSetOf()) { it.name }
            publishTranscript()
            if (purpose.allowsTools) context.compact()
            var roundInputTokens: Int? = null
            var roundUsage: AgentTokenUsage? = null
            var stepStartedAtMs = monotonicNowMs()
            var firstTokenAtMs: Long? = null
            var lastTextBlockIndex: Int? = null
            var lastTextBlockChars = 0
            val reasoningLengthBeforeRound = accumulatedReasoning.length
            var overflowRecoveredThisRound = false
            val completedRound = try {
                var resolvedRound: AgentModelRetry.Result? = null
                while (resolvedRound == null) {
                    synchronized(toolBatchLock) {
                        lastBalancedMessageEnd = messages.size
                    }
                    val requestMessages = AssistantScreenContextProjection.project(
                        roleplayContext?.projectMessages(messages) ?: messages.toList(),
                    )
                    var hostedToolStartedInAttempt = false
                    var emittedBlockInAttempt = false
                    try {
                        resolvedRound = modelRetry.complete(
                            initialRound = round,
                            request = ProviderRequest(config, requestMessages, roundTools, sessionId, purpose, pendingToolResultImages),
                            provider = provider,
                            controller = runController,
                            onEvent = { event ->
                                if (event is AgentEvent.ModelRetryScheduled) {
                                    val failedUsage = roundUsage
                                    if (failedUsage != null && !failedUsage.isEmpty) {
                                        val failedLlmMs = (monotonicNowMs() - stepStartedAtMs).coerceAtLeast(0L)
                                        val accumulated = turnMetrics.recordFailedAttempt(
                                            stepLlmMs = failedLlmMs,
                                            stepUsage = failedUsage,
                                            stepPromptTokens = roundInputTokens,
                                        )
                                        if (!accumulated.isEmpty) {
                                            onEvent(AgentEvent.UsageReceived(round = event.round, usage = accumulated))
                                        }
                                        roundUsage = null
                                        roundInputTokens = null
                                    }
                                }
                                if (event is AgentEvent.RoundStarted) {
                                    roundInputTokens = null
                                    roundUsage = null
                                    stepStartedAtMs = monotonicNowMs()
                                    firstTokenAtMs = null
                                    lastTextBlockIndex = null
                                    lastTextBlockChars = 0
                                }
                                onEvent(event)
                            },
                            onProviderEvent = { attemptRound, providerEvent ->
                                if (providerEvent is ProviderEvent.HostedToolStarted) {
                                    hostedToolStartedInAttempt = true
                                }
                                if (providerEvent is ProviderEvent.BlockStart ||
                                    (providerEvent is ProviderEvent.BlockDelta && providerEvent.delta.isNotEmpty())
                                ) {
                                    emittedBlockInAttempt = true
                                }
                                if (!purpose.allowsTools && (providerEvent is ProviderEvent.HostedToolStarted ||
                                        providerEvent is ProviderEvent.BlockStart && providerEvent.kind == AssistantBlockKind.TOOL_CALL)) {
                                    throw AgentModelFailure(
                                        "REPLY_REWRITE_TOOL_CALL",
                                        false,
                                        AppStrings.get(R.string.loop_err_reply_rewrite_tool_call, "The model requested a tool while rewriting the reply. Stopped; the original reply is unchanged.",
                                        ),
                                    )
                                }
                                if (providerEvent is ProviderEvent.RequestStarted) {
                                    stepStartedAtMs = monotonicNowMs()
                                    firstTokenAtMs = null
                                }
                                if (firstTokenAtMs == null &&
                                    providerEvent is ProviderEvent.BlockDelta &&
                                    providerEvent.delta.isNotEmpty()
                                ) {
                                    firstTokenAtMs = monotonicNowMs()
                                }
                                if (providerEvent is ProviderEvent.Usage) {
                                    roundUsage = providerEvent.usage
                                    roundInputTokens = providerEvent.contextInputTokens ?: roundInputTokens
                                }
                                if (providerEvent is ProviderEvent.BlockStart &&
                                    providerEvent.kind == AssistantBlockKind.THINKING
                                ) {
                                    thinkingBlockStartMs[attemptRound to providerEvent.index] = monotonicNowMs()
                                }
                                if (providerEvent is ProviderEvent.BlockDelta &&
                                    providerEvent.kind == AssistantBlockKind.THINKING
                                ) {
                                    thinkingBlockStartMs.putIfAbsent(attemptRound to providerEvent.index, monotonicNowMs())
                                    accumulatedReasoning.append(providerEvent.delta)
                                }
                                if (providerEvent is ProviderEvent.BlockDelta &&
                                    providerEvent.kind == AssistantBlockKind.TEXT
                                ) {
                                    if (lastTextBlockIndex != providerEvent.index) {
                                        lastTextBlockIndex = providerEvent.index
                                        lastTextBlockChars = 0
                                    }
                                    lastTextBlockChars += providerEvent.delta.length
                                }
                                if (providerEvent is ProviderEvent.BlockEnd &&
                                    providerEvent.kind == AssistantBlockKind.TEXT
                                ) {
                                    lastTextBlockIndex = providerEvent.index
                                    lastTextBlockChars = providerEvent.content.length
                                }
                                if (providerEvent !is ProviderEvent.Usage) {
                                    providerEvent.toAgentEvent(attemptRound)?.let(onEvent)
                                }
                            },
                            discardAttemptReasoning = { accumulatedReasoning.setLength(reasoningLengthBeforeRound) },
                        ).also { response ->
                            rejectContentFilter(response.response)
                            if (purpose == ProviderRequestPurpose.CHAT) validateChatResponse(response.response)
                        }
                    } catch (failure: AgentModelFailure) {
                        val canRecoverOverflow = failure.code == "CONTEXT_OVERFLOW" &&
                            purpose.allowsTools &&
                            config.autoCompactionEnabled &&
                            !overflowRecoveredThisRound &&
                            !hostedToolStartedInAttempt &&
                            !emittedBlockInAttempt &&
                            !SignedToolContext.hasPendingResponse(messages)
                        if (!canRecoverOverflow) throw failure
                        overflowRecoveredThisRound = true
                        accumulatedReasoning.setLength(reasoningLengthBeforeRound)
                        // 上下文溢出前尚未产生任何可见输出或远端托管工具副作用：允许做一次全力压缩自救，失败时透传原始溢出错误。
                        try {
                            context.compact(force = true, retainRecentTail = false)
                        } catch (_: Exception) {
                            runController.throwIfCancelled()
                            throw failure
                        }
                        round += 1
                    }
                }
                resolvedRound
            } finally {
                // 同一回合的重试仍需原始观察；整个回合结束后才移除截图。
                clearPendingToolImages()
            }
            val completedAtMs = monotonicNowMs()
            val stepLlmMs = (completedAtMs - stepStartedAtMs).coerceAtLeast(0L)
            val stepTtftMs = firstTokenAtMs?.let { (it - stepStartedAtMs).coerceAtLeast(0L) }
            val stepDecodeMs = firstTokenAtMs?.let { (completedAtMs - it).coerceAtLeast(0L) }
            context.observeInputTokens(roundInputTokens)
            round = completedRound.round
            val providerResponse = completedRound.response

            runController.throwIfCancelled()
            val assistantMessage = providerResponse.assistantMessage.withNormalizedToolCalls()
            val toolCalls = assistantMessage.toolCalls
            if (!purpose.allowsTools && toolCalls.isNotEmpty()) {
                throw AgentModelFailure(
                    "REPLY_REWRITE_TOOL_CALL",
                    false,
                    AppStrings.get(R.string.loop_err_reply_rewrite_tool_call, "The model requested a tool while rewriting the reply. Stopped; the original reply is unchanged.",
                    ),
                )
            }
            if (purpose == ProviderRequestPurpose.REPLY_REWRITE && providerResponse.stopReason != AssistantStopReason.END_TURN) {
                throw AgentModelFailure(
                    "REPLY_REWRITE_INCOMPLETE",
                    false,
                    AppStrings.get(R.string.loop_err_reply_rewrite_incomplete, "The model did not return a complete rewritten reply; the original reply is unchanged.",
                    ),
                )
            }
            val assistantReasoning = assistantMessage.reasoningContent
            if (
                assistantReasoning.isNotBlank() &&
                accumulatedReasoning.length == reasoningLengthBeforeRound
            ) {
                accumulatedReasoning.append(assistantReasoning)
            }

            synchronized(toolBatchLock) {
                lastBalancedMessageEnd = messages.size
            }
            appendMessage(assistantMessage.copy(messageId = "assistant-$operationId-$round"))
            if (assistantMessage.textContent.isNotBlank() || lastTextBlockChars > 0) {
                hasAssistantTextInSegment = true
            }
            onEvent(
                AgentEvent.AssistantReceived(
                    round = round,
                    contentChars = assistantMessage.textContent.length,
                    reasoningContent = assistantReasoning,
                    toolNames = toolCalls.map { it.name },
                )
            )
            val accumulatedUsage = turnMetrics.recordStep(
                stepLlmMs = stepLlmMs,
                stepTtftMs = stepTtftMs,
                stepDecodeMs = stepDecodeMs,
                stepUsage = roundUsage,
                stepPromptTokens = roundInputTokens,
            )
            if (!accumulatedUsage.isEmpty) {
                onEvent(AgentEvent.UsageReceived(round = round, usage = accumulatedUsage))
            }

            if (toolCalls.isNotEmpty()) {
                if (forcedWrapUpReason != null) {
                    // 收尾回合保持工具 Schema 不变以保护缓存前缀；若模型仍请求工具，补齐拒绝配对并直接收束。
                    toolCalls.forEach { call ->
                        val rejected = rejectedToolOutcome(
                            round = round,
                            toolCall = call,
                            code = "STEP_BUDGET_EXHAUSTED",
                            message = "The run is wrapping up, so this tool was not executed",
                        )
                        appendMessage(AgentMessage.toolResult(rejected.call, rejected.result))
                    }
                    publishTranscript()
                    val fallbackText = assistantMessage.textContent.trim().takeIf { it.isNotBlank() && it != "null" }
                        ?: "This run reached its execution budget ($forcedWrapUpReason). Continue from the completed tool steps or resume."
                    val mergedSources = CitationFormatter.merge(retainedTurnSources + fetchedWebSources, searchedWebSources)
                    onEvent(AgentEvent.RunFinished(round = round, contentChars = fallbackText.length))
                    return Result(
                        content = fallbackText,
                        reasoningContent = reasoningSnapshot(),
                        stopReason = forcedWrapUpReason,
                        sources = mergedSources,
                    )
                }

                val outcomes = executeToolBatch(round, toolCalls, providerResponse.stopReason)
                outcomes.forEach { outcome ->
                    collectLocalWebSources(outcome)
                    appendMessage(AgentMessage.toolResult(outcome.call, outcome.result))
                }
                publishTranscript()
                appendToolImages(round, outcomes)

                if (repeatToolBreakerEnabled) {
                    val signature = toolBatchSignature(toolCalls)
                    if (signature == lastToolBatchSignature) {
                        consecutiveIdenticalBatches += 1
                    } else {
                        lastToolBatchSignature = signature
                        consecutiveIdenticalBatches = 1
                    }
                    if (consecutiveIdenticalBatches >= REPEAT_BREAKER_FORCE_WRAP_UP) {
                        forcedWrapUpReason = SubagentActivitySnapshot.STOP_REPEAT_BREAKER
                        appendMessageBeforePendingObservation(
                            wrapUpReminderMessage(
                                round = round,
                                text = "System reminder: the same tool call was repeated for $consecutiveIdenticalBatches rounds without progress, so the idle-loop breaker fired. " +
                                    "Do not call any tools on the next turn. Summarize confirmed facts, blockers, and what the main agent still needs.",
                            ),
                        )
                    } else if (consecutiveIdenticalBatches == REPEAT_BREAKER_WARN_AT) {
                        appendMessageBeforePendingObservation(
                            wrapUpReminderMessage(
                                round = round,
                                text = "System reminder: you have used the same tool and arguments for $consecutiveIdenticalBatches rounds. Do not retry unchanged. Check the error, adjust the query, use another available tool, or summarize what is already known.",
                            ),
                        )
                    }
                }

                val effectiveCap = maxRounds?.takeIf { it > 0 }
                if (forcedWrapUpReason == null && effectiveCap != null && round + 1 >= effectiveCap) {
                    forcedWrapUpReason = SubagentActivitySnapshot.STOP_MAX_STEPS
                    appendMessageBeforePendingObservation(
                        wrapUpReminderMessage(
                            round = round,
                            text = "System reminder: this subtask is about to reach its step budget ($effectiveCap steps). " +
                                "Do not call any tools on the next turn. Write a complete handoff from the evidence so far: 1. verified conclusions and key data; 2. unfinished work; 3. recommended next actions for the main agent.",
                        ),
                    )
                }

                publishTranscript()
                round += 1
                continue
            }

            val turnSources = CitationFormatter.merge(fetchedWebSources, searchedWebSources)
            if (turnSources.isNotEmpty()) {
                retainedTurnSources += turnSources
            }
            if (lastTextBlockIndex != null && (fetchedWebSources.isNotEmpty() || searchedWebSources.isNotEmpty())) {
                if (turnSources.isNotEmpty()) {
                    onEvent(
                        AgentEvent.AssistantBlockEnd(
                            round = round,
                            kind = AgentEvent.AssistantBlockKind.TEXT,
                            index = lastTextBlockIndex!!,
                            contentChars = lastTextBlockChars,
                            sources = turnSources,
                        ),
                    )
                }
                fetchedWebSources.clear()
                searchedWebSources.clear()
            }

            publishTranscript()

            // assistant 已自然结束时再检查 steering。这样补充消息不会丢掉刚完成的回答。
            if (purpose.allowsTools && forcedWrapUpReason == null && appendPendingSteeringOrSeal()) {
                round += 1
                continue
            }

            val content = assistantMessage.textContent.trim()
            if (content.isBlank() || content == "null") {
                val finishReason = assistantMessage.rawStopReason
                val message = if (finishReason.isNotBlank()) {
                    AppStrings.get(R.string.loop_err_empty_response_reason, "Model API returned an empty response on round %1\$d: %2\$s",
                        round,
                        finishReason,
                    )
                } else {
                    AppStrings.get(R.string.loop_err_empty_response, "Model API returned an empty response on round %1\$d",
                        round,
                        )
                }
                error(message)
            }

            publishTranscript()
            if (purpose.allowsTools) context.compact(final = true)
            val allSources = CitationFormatter.merge(retainedTurnSources + fetchedWebSources, searchedWebSources)
            onEvent(AgentEvent.RunFinished(round = round, contentChars = content.length))
            return Result(
                content = content,
                reasoningContent = reasoningSnapshot(),
                stopReason = forcedWrapUpReason ?: SubagentActivitySnapshot.STOP_COMPLETED,
                sources = allSources,
            )
        }
    }

    /**
     * 拒答或过滤会在流中途截断回复，半截正文、思考块和工具调用都不能进入上下文：
     * 带着被截断的签名块继续请求会被上游判定为改动了 thinking 块，同一会话随后每轮都会 400。
     * 因此不写入 history、不执行工具，直接结束本次运行，由用户改写请求或换模型。
     */
    private fun rejectContentFilter(response: ProviderResponse) {
        if (response.stopReason != AssistantStopReason.CONTENT_FILTER) return
        val explanation = response.assistantMessage.refusalExplanation
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        throw AgentModelFailure(
            "MODEL_CONTENT_FILTER",
            false,
            if (explanation != null) {
                AppStrings.get(R.string.loop_err_content_filter_detail, "The model provider blocked this reply and discarded incomplete output. Provider note: %1\$s Edit or delete the triggering request and retry, or switch models.",
                    explanation,
                )
            } else {
                AppStrings.get(R.string.loop_err_content_filter, "The model provider blocked this reply and discarded incomplete output. Edit or delete the triggering request and retry, or switch models.",
                )
            },
        )
    }

    private fun validateChatResponse(response: ProviderResponse) {
        val message = response.assistantMessage
        if (message.toolCalls.isNotEmpty()) return
        val content = message.textContent.trim()
        if (content.isNotBlank() && content != "null") return
        throw when (response.stopReason) {
            AssistantStopReason.OUTPUT_LIMIT ->
                AgentModelFailure(
                    "MODEL_OUTPUT_LIMIT",
                    false,
                    AppStrings.get(R.string.loop_err_output_limit, "Model output limit was exhausted without generating text. Check the output limit or lower reasoning effort.",
                    ),
                )
            else -> AgentModelFailure(
                "MODEL_EMPTY_RESPONSE",
                false,
                AppStrings.get(R.string.loop_err_empty_model_response, "The model returned neither text nor tool calls. Check the provider status.",
                ),
            )
        }
    }

    private fun appendPendingSteeringMessage(): Boolean {
        val supplement = runController.pollSteeringMessage() ?: return false
        appendMessageBeforePendingObservation(steeringMessage(supplement))
        context.userAppended()
        // 仅当上一段已经产出可见正文气泡时重置分段计时；纯工具段被插话纠偏时继续累加，避免丢账。
        if (hasAssistantTextInSegment) {
            turnMetrics.reset()
            hasAssistantTextInSegment = false
        }
        fetchedWebSources.clear()
        searchedWebSources.clear()
        return true
    }

    private fun appendPendingSteeringOrSeal(): Boolean {
        val supplement = runController.pollSteeringOrSeal() ?: return false
        appendMessageBeforePendingObservation(steeringMessage(supplement))
        context.userAppended()
        if (hasAssistantTextInSegment) {
            turnMetrics.reset()
            hasAssistantTextInSegment = false
        }
        fetchedWebSources.clear()
        searchedWebSources.clear()
        return true
    }

    private fun collectLocalWebSources(outcome: ToolOutcome) {
        val name = outcome.call.name
        if (name == AgentSubagentToolCatalog.TOOL_NAME) {
            val payload = runCatching { JSONObject(outcome.result.content) }.getOrNull() ?: return
            val sources = payload.optJSONArray("sources") ?: return
            for (index in 0 until sources.length()) {
                val item = sources.optJSONObject(index) ?: continue
                val url = item.optString("url")
                val title = if (item.isNull("title")) "" else item.optString("title")
                if (url.isNotBlank()) fetchedWebSources += CitationSource(url = url, title = title)
            }
            return
        }
        if (name != "fetch_url" && name != "web_search") return
        val payload = runCatching { JSONObject(outcome.result.content) }.getOrNull() ?: return
        if (!payload.optBoolean("ok", false)) return
        if (name == "fetch_url") {
            val url = payload.optString("final_url").ifBlank { payload.optString("requested_url") }
            val title = if (payload.isNull("title")) "" else payload.optString("title")
            if (url.isNotBlank()) fetchedWebSources += CitationSource(url = url, title = title)
            return
        }
        val results = payload.optJSONArray("results") ?: return
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val url = item.optString("url")
            val title = if (item.isNull("title")) "" else item.optString("title")
            if (url.isNotBlank()) searchedWebSources += CitationSource(url = url, title = title)
        }
    }

    private fun steeringPrompt(supplement: String): String =
        "User follow-up: $supplement\n\nContinue from the current task context. Do not repeat actions that are already done or verified."

    private fun steeringMessage(supplement: String): AgentMessage.User =
        AgentMessage.userText(
            text = steeringPrompt(supplement),
            messageId = "user-$operationId-supplement-${++supplementIndex}",
            origin = AgentUserTurnOrigin.STEERING,
        )

    private fun wrapUpReminderMessage(round: Int, text: String): AgentMessage.User =
        AgentMessage.userText(
            text = text,
            messageId = "user-$operationId-guard-$round-${++supplementIndex}",
            origin = AgentUserTurnOrigin.STEERING,
        )

    private fun toolBatchSignature(toolCalls: List<AgentModelClient.ToolCall>): String =
        toolCalls.joinToString("\u001f") { call ->
            "${call.name.trim()}:${call.argumentsJson.trim()}"
        }

    private fun executeToolBatch(
        round: Int,
        toolCalls: List<AgentModelClient.ToolCall>,
        stopReason: AssistantStopReason,
    ): List<ToolOutcome> {
        if (stopReason != AssistantStopReason.TOOL_USE) {
            return toolCalls.map { call ->
                when (stopReason) {
                    AssistantStopReason.OUTPUT_LIMIT -> rejectedToolOutcome(
                        round, call, "TRUNCATED_TOOL_CALL",
                        "The model hit the output length limit, so tool arguments may be incomplete. This call was not executed. Resubmit complete arguments.",
                    )
                    else -> rejectedToolOutcome(
                        round, call, "UNEXPECTED_TOOL_CALL",
                        "The model returned tool calls while stopping with ${stopReason.name}. This batch was not executed. Plan again.",
                    )
                }
            }
        }

        val outcomes = mutableListOf<ToolOutcome>()
        var index = 0
        while (index < toolCalls.size) {
            val current = toolCalls[index]
            if (current.name == AgentSubagentToolCatalog.TOOL_NAME && current.name in availableToolNames) {
                val parallelBatch = mutableListOf<AgentModelClient.ToolCall>()
                while (
                    index < toolCalls.size &&
                    toolCalls[index].name == AgentSubagentToolCatalog.TOOL_NAME &&
                    toolCalls[index].name in availableToolNames
                ) {
                    parallelBatch += toolCalls[index].copy(round = round)
                    index += 1
                }
                if (parallelBatch.size == 1) {
                    outcomes += executeTool(round, parallelBatch.single())
                } else {
                    outcomes += executeParallelSubagents(round, parallelBatch)
                }
            } else {
                outcomes += executeTool(round, current.copy(round = round))
                index += 1
            }
        }
        return outcomes
    }

    private fun executeParallelSubagents(
        round: Int,
        calls: List<AgentModelClient.ToolCall>,
    ): List<ToolOutcome> {
        runController.throwIfCancelled()
        calls.forEach { toolCall ->
            synchronized(toolBatchLock) {
                onEvent(
                    AgentEvent.ToolStarted(
                        round = round,
                        toolCallId = toolCall.id,
                        name = toolCall.name,
                        argsPreview = traceFormatter.summarizeArguments(toolCall),
                        command = traceFormatter.displayCommand(toolCall),
                    ),
                )
            }
        }
        val outcomes = runBlocking(Dispatchers.IO) {
            supervisorScope {
                calls.map { toolCall ->
                    async {
                        val toolStartMs = monotonicNowMs()
                        val result = try {
                            toolExecutor.execute(toolCall)
                        } catch (throwable: Exception) {
                            if (runController.isCancelled) {
                                AgentModelClient.ToolResult(
                                    content = JSONObject()
                                        .put("ok", false)
                                        .put("code", "SUBAGENT_CANCELLED")
                                        .put("message", "Stopped")
                                        .toString(),
                                )
                            } else {
                                AgentModelClient.ToolResult(
                                    content = JSONObject()
                                        .put("ok", false)
                                        .put("code", "TOOL_ERROR")
                                        .put("message", throwable.message ?: throwable.javaClass.simpleName)
                                        .toString(),
                                )
                            }
                        }
                        val elapsedMs = (monotonicNowMs() - toolStartMs).coerceAtLeast(0L)
                        synchronized(toolBatchLock) {
                            if (!runController.isCancelled) {
                                turnMetrics.recordToolMs(elapsedMs)
                                emitToolFinished(round, toolCall, result)
                                val updatedUsage = turnMetrics.snapshot()
                                if (!updatedUsage.isEmpty) {
                                    onEvent(AgentEvent.UsageReceived(round = round, usage = updatedUsage))
                                }
                            }
                        }
                        ToolOutcome(toolCall, result)
                    }
                }.awaitAll()
            }
        }
        runController.throwIfCancelled()
        return outcomes
    }

    private fun executeTool(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
    ): ToolOutcome {
        runController.throwIfCancelled()
        if (toolCall.name !in availableToolNames) {
            return rejectedToolOutcome(
                round = round,
                toolCall = toolCall,
                code = "TOOL_NOT_AVAILABLE",
                message = "This tool is not in the current capability catalog. Use a tool that is available now.",
            )
        }
        val roundCall = if (toolCall.round == round) toolCall else toolCall.copy(round = round)
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = roundCall.id,
                name = roundCall.name,
                argsPreview = traceFormatter.summarizeArguments(roundCall),
                command = traceFormatter.displayCommand(roundCall),
            )
        )

        val toolStartMs = monotonicNowMs()
        val result = try {
            toolExecutor.execute(roundCall)
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", "TOOL_ERROR")
                    .put("message", throwable.message ?: throwable.javaClass.simpleName)
                    .toString(),
            )
        }
        turnMetrics.recordToolMs((monotonicNowMs() - toolStartMs).coerceAtLeast(0L))

        emitToolFinished(round, roundCall, result)
        val updatedUsage = turnMetrics.snapshot()
        if (!updatedUsage.isEmpty) {
            onEvent(AgentEvent.UsageReceived(round = round, usage = updatedUsage))
        }
        return ToolOutcome(roundCall, result)
    }

    private fun rejectedToolOutcome(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        code: String,
        message: String,
    ): ToolOutcome {
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                argsPreview = traceFormatter.summarizeArguments(toolCall),
                command = traceFormatter.displayCommand(toolCall),
            )
        )
        val result = AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )
        emitToolFinished(round, toolCall, result)
        return ToolOutcome(toolCall, result)
    }

    private fun emitToolFinished(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ) {
        onEvent(
            AgentEvent.ToolFinished(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                resultSummary = traceFormatter.summarizeResult(toolCall, result),
                imageCount = result.images.size,
                imageBytes = result.images.sumOf { it.bytes },
                success = traceFormatter.isSuccessResult(result),
                command = result.command,
            )
        )
    }

    private fun appendToolImages(
        round: Int,
        outcomes: List<ToolOutcome>,
    ) {
        // 每个已完成结果立即落盘；图片观察仍统一放在完整工具批次之后。
        val imageOutcomes = outcomes.filter { outcome -> outcome.result.images.isNotEmpty() }
        if (imageOutcomes.isEmpty()) {
            return
        }

        // 工具截图是瞬时观察，不是会话资产。下一次思考消费后立即删除。
        if (provider.capabilities.toolResultImages) {
            pendingToolResultImages = imageOutcomes.associate { it.call.id to it.result.images }
        } else {
            val toolNames = imageOutcomes.map { it.call.name }.distinct().joinToString(", ")
            pendingToolImageMessage = AgentMessage.user(
                text = "Latest observation image(s) returned by tool(s): $toolNames.",
                images = imageOutcomes.flatMap { it.result.images },
                origin = AgentUserTurnOrigin.OBSERVATION,
            ).also(messages::add)
        }

        imageOutcomes.forEach { outcome ->
            onEvent(
                AgentEvent.ToolImagesAttached(
                    round = round,
                    toolName = outcome.call.name,
                    imageCount = outcome.result.images.size,
                    imageBytes = outcome.result.images.sumOf { it.bytes },
                )
            )
        }
    }

    private fun clearPendingToolImages() {
        pendingToolResultImages = emptyMap()
        val pending = pendingToolImageMessage ?: return
        pendingToolImageMessage = null
        val index = messages.indexOfLast { it === pending }
        if (index >= 0) {
            messages.removeAt(index)
        }
    }

    private fun ProviderEvent.toAgentEvent(round: Int): AgentEvent? =
        when (this) {
            ProviderEvent.RequestStarted -> AgentEvent.ProviderRequestStarted(round)
            is ProviderEvent.ResponseHeaders -> AgentEvent.ProviderResponseStarted(round, httpCode)
            is ProviderEvent.BlockStart -> AgentEvent.AssistantBlockStart(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
                startedAtEpochMs = if (kind == AssistantBlockKind.THINKING) System.currentTimeMillis() else null,
            )
            is ProviderEvent.BlockDelta -> AgentEvent.AssistantBlockDelta(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                deltaChars = delta.length,
                delta = delta,
            )
            is ProviderEvent.BlockEnd -> AgentEvent.AssistantBlockEnd(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
                contentChars = content.length,
                replacementContent = content.takeIf { replaceContent },
                elapsedMs = if (kind == AssistantBlockKind.THINKING) {
                    thinkingBlockStartMs.remove(round to index)
                        ?.let { startedAt -> (monotonicNowMs() - startedAt).coerceAtLeast(0L) }
                } else {
                    null
                },
                sources = sources,
            )
            is ProviderEvent.Usage -> AgentEvent.UsageReceived(round = round, usage = usage)
            is ProviderEvent.HostedToolStarted -> AgentEvent.HostedToolStarted(
                round = round,
                toolCallId = id,
                name = name,
            )
            is ProviderEvent.HostedToolFinished -> AgentEvent.HostedToolFinished(
                round = round,
                toolCallId = id,
                name = name,
                success = success,
            )
            is ProviderEvent.Completed -> null
        }

    private fun AssistantBlockKind.toRuntimeKind(): AgentEvent.AssistantBlockKind =
        when (this) {
            AssistantBlockKind.TEXT -> AgentEvent.AssistantBlockKind.TEXT
            AssistantBlockKind.THINKING -> AgentEvent.AssistantBlockKind.THINKING
            AssistantBlockKind.TOOL_CALL -> AgentEvent.AssistantBlockKind.TOOL_CALL
        }

    private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    private class TurnMetricsAccumulator {
        private var stepCount: Int = 0
        private var llmMs: Long = 0L
        private var toolMs: Long = 0L
        private var ttftMs: Long = 0L
        private var ttftSteps: Int = 0
        private var decodeMs: Long = 0L
        private var decodeTokens: Int = 0
        private var contextTokens: Int? = null
        private var inputTokens: Int? = null
        private var outputTokens: Int? = null
        private var reasoningTokens: Int? = null
        private var cachedTokens: Int? = null
        private var cacheWriteTokens: Int? = null

        fun reset() {
            stepCount = 0
            llmMs = 0L
            toolMs = 0L
            ttftMs = 0L
            ttftSteps = 0
            decodeMs = 0L
            decodeTokens = 0
            contextTokens = null
            inputTokens = null
            outputTokens = null
            reasoningTokens = null
            cachedTokens = null
            cacheWriteTokens = null
        }

        fun recordStep(
            stepLlmMs: Long,
            stepTtftMs: Long?,
            stepDecodeMs: Long?,
            stepUsage: AgentTokenUsage?,
            stepPromptTokens: Int? = null,
        ): AgentTokenUsage {
            stepCount += 1
            llmMs += stepLlmMs.coerceAtLeast(0L)
            if (stepTtftMs != null) {
                ttftMs += stepTtftMs.coerceAtLeast(0L)
                ttftSteps += 1
            }
            val stepOut = stepUsage?.outputTokens
            if (stepDecodeMs != null && stepOut != null && stepOut > 0) {
                decodeMs += stepDecodeMs.coerceAtLeast(0L)
                decodeTokens += stepOut
            }
            stepUsage?.contextTokens?.let { contextTokens = it }
            (stepPromptTokens ?: stepUsage?.inputTokens)?.let { inputTokens = (inputTokens ?: 0) + it }
            stepUsage?.outputTokens?.let { outputTokens = (outputTokens ?: 0) + it }
            stepUsage?.reasoningTokens?.let { reasoningTokens = (reasoningTokens ?: 0) + it }
            stepUsage?.cachedTokens?.let { cachedTokens = (cachedTokens ?: 0) + it }
            stepUsage?.cacheWriteTokens?.let { cacheWriteTokens = (cacheWriteTokens ?: 0) + it }
            return snapshot()
        }

        fun recordFailedAttempt(
            stepLlmMs: Long,
            stepUsage: AgentTokenUsage?,
            stepPromptTokens: Int? = null,
        ): AgentTokenUsage {
            llmMs += stepLlmMs.coerceAtLeast(0L)
            (stepPromptTokens ?: stepUsage?.inputTokens)?.let { inputTokens = (inputTokens ?: 0) + it }
            stepUsage?.outputTokens?.let { outputTokens = (outputTokens ?: 0) + it }
            stepUsage?.reasoningTokens?.let { reasoningTokens = (reasoningTokens ?: 0) + it }
            stepUsage?.cachedTokens?.let { cachedTokens = (cachedTokens ?: 0) + it }
            stepUsage?.cacheWriteTokens?.let { cacheWriteTokens = (cacheWriteTokens ?: 0) + it }
            return snapshot()
        }

        fun snapshot(): AgentTokenUsage = AgentTokenUsage(
            contextTokens = contextTokens,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoningTokens = reasoningTokens,
            cachedTokens = cachedTokens,
            cacheWriteTokens = cacheWriteTokens,
            requestKind = AgentTokenUsage.REQUEST_KIND_CHAT,
            stepCount = stepCount.takeIf { it > 0 },
            llmMs = llmMs.takeIf { stepCount > 0 || it > 0L },
            toolMs = toolMs.takeIf { it > 0L },
            ttftMs = ttftMs.takeIf { ttftSteps > 0 },
            ttftSteps = ttftSteps.takeIf { it > 0 },
            decodeMs = decodeMs.takeIf { decodeTokens > 0 && it > 0L },
            decodeTokens = decodeTokens.takeIf { decodeMs > 0L && it > 0 },
        )

        fun recordToolMs(elapsedMs: Long) {
            toolMs += elapsedMs.coerceAtLeast(0L)
        }
    }

    companion object {
        private const val REPEAT_BREAKER_WARN_AT = 3
        private const val REPEAT_BREAKER_FORCE_WRAP_UP = 6
    }
}
