package io.github.mangi.eta.agent.subagent

import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.AgentDeviceProfile
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.model.format.CitationSource
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.terminal.files.FileActivityPayload
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.SubagentSettings
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * 执行单次同构 `subagent` 委派调用：
 * - 通过全局公平信号量透明排队控制并发度，避免撞击服务商限流或撑爆手机进程内存与 Binder 池；
 * - 保持与父会话一致的 `System Prompt + Tools Schema` 前缀以复用服务端 KV Cache；
 * - 按单实例隔离离屏浏览器、屏幕 GUI 租约与终端会话，并将完整上下文冷持久化至 Room。
 */
internal class SubagentExecutor(
    private val appContext: Context? = null,
    private val parentRunId: String = "",
    private val sessionScopeKey: String,
    private val conversationId: String? = null,
    private val parentController: AgentRunController,
    private val settingsProvider: () -> SubagentSettings = { SubagentSettings() },
    private val configProvider: (forked: Boolean) -> AgentModelClient.ModelConfig,
    private val providerFactory: (AgentModelClient.ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
    private val capabilitiesProvider: () -> AgentToolCapabilities,
    private val scopedToolsFactory: (
        subagentId: String,
        childController: AgentRunController,
        resourceScope: SubagentResourceScope,
    ) -> AgentModelClient.ToolExecutor,
    private val skillContext: SkillContext,
    private val memoryContext: AgentMemoryContext,
    private val roleplayContext: RoleplayRunContext? = null,
    private val extraSystemContext: String = "",
    private val deviceProfile: AgentDeviceProfile? = null,
    private val additionalToolsProvider: () -> JSONArray,
    private val parentToolFilter: ((JSONArray) -> JSONArray)? = null,
    private val forkHistoryProvider: () -> List<AgentModelClient.ConversationMessage> = ::emptyList,
    private val executionContext: TerminalExecutionContext?,
    private val onProgress: (AgentEvent.SubagentProgress) -> Unit,
    private val concurrencyPool: SubagentConcurrencyPool = GLOBAL_CONCURRENCY_POOL,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    fun execute(
        parentRound: Int,
        toolCall: AgentModelClient.ToolCall,
    ): AgentModelClient.ToolResult {
        parentController.throwIfCancelled()
        val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "subagent arguments must be a valid JSON object")

        val rawPrompt = args.optString("prompt").trim()
        val description = args.optString("description").trim()
            .replace(Regex("\\s+"), " ")
            .takeUtf16Safe(120)
        if (rawPrompt.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "prompt cannot be empty")
        }
        if (description.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "description cannot be empty")
        }

        val resumeId = args.optString("resume").trim()
        val requestedName = args.optString("name").trim()
        val requestedFork = args.optBoolean("fork", false)
        val requestedReadonly = args.optBoolean("readonly", false)
        val isResume = resumeId.isNotEmpty()

        if (isResume && requestedFork) {
            return errorResult(
                "RESUME_WITH_FORK_UNAVAILABLE",
                "When resuming an existing subagent, fork=true cannot also be set; that subagent already keeps its own history.",
            )
        }
        if (isResume && requestedName.isNotEmpty() && requestedName != resumeId) {
            return errorResult(
                "RESUME_WITH_RENAME_UNAVAILABLE",
                "When resuming an existing subagent ($resumeId), its name cannot be changed (received name=\"$requestedName\"); omit name or keep it the same.",
            )
        }

        val childController = AgentRunController()
        val controllerBinding = parentController.register(childController::cancel)

        val record: SubagentSessionStore.SessionRecord
        val activeHandle: SubagentSessionStore.ActiveHandle
        try {
            if (isResume) {
                when (
                    val outcome = SubagentSessionStore.acquireForResume(
                        context = appContext,
                        sessionScopeKey = sessionScopeKey,
                        subagentId = resumeId,
                        parentRunId = parentRunId,
                        parentToolCallId = toolCall.id,
                        controller = childController,
                    )
                ) {
                    is SubagentSessionStore.AcquireResumeOutcome.Ready -> {
                        record = outcome.record
                        activeHandle = outcome.handle
                    }
                    SubagentSessionStore.AcquireResumeOutcome.AlreadyRunning -> {
                        controllerBinding.close()
                        return errorResult(
                            "SUBAGENT_ALREADY_RUNNING",
                            "Subagent $resumeId is currently running and cannot be resumed concurrently",
                        )
                    }
                    SubagentSessionStore.AcquireResumeOutcome.NotFound -> {
                        controllerBinding.close()
                        return errorResult(
                            "SUBAGENT_NOT_FOUND",
                            "No resumable subagent found: $resumeId (missing or not part of the current session)",
                        )
                    }
                }
            } else {
                val seedHistory = if (requestedFork) forkHistoryProvider() else emptyList()
                when (
                    val created = SubagentSessionStore.createNew(
                        context = appContext,
                        sessionScopeKey = sessionScopeKey,
                        conversationId = conversationId,
                        parentRunId = parentRunId,
                        parentToolCallId = toolCall.id,
                        requestedName = requestedName,
                        description = description,
                        prompt = rawPrompt,
                        readonly = requestedReadonly,
                        forked = requestedFork,
                        initialHistory = seedHistory,
                        controller = childController,
                    )
                ) {
                    is SubagentSessionStore.CreateOutcome.Created -> {
                        record = created.record
                        activeHandle = created.handle
                    }
                    is SubagentSessionStore.CreateOutcome.InvalidName -> {
                        controllerBinding.close()
                        return errorResult(
                            "INVALID_SUBAGENT_NAME",
                            "Subagent name \"${created.requestedName}\" is invalid: use 1–32 lowercase letters, digits, or hyphens (-), starting with a lowercase letter, and do not use the reserved name \"lead\".",
                        )
                    }
                    is SubagentSessionStore.CreateOutcome.DuplicateName -> {
                        controllerBinding.close()
                        val hint = if (created.currentlyRunning) {
                            "A subagent named \"${created.requestedName}\" is currently running; use a different name to start a new subtask in parallel."
                        } else {
                            "This session already has a subagent named \"${created.requestedName}\"; to continue from its prior context pass resume=\"${created.requestedName}\", or use a different name to start a new independent subagent."
                        }
                        return errorResult("DUPLICATE_SUBAGENT_NAME", hint)
                    }
                }
            }
        } catch (throwable: Throwable) {
            controllerBinding.close()
            throw throwable
        }

        val subagentId = record.subagentId
        val effectiveReadonly = if (isResume && args.has("readonly")) {
            // 续接时只允许收紧为只读，不允许将原本只读实例中途提权为可写。
            record.readonly || requestedReadonly
        } else {
            record.readonly
        }
        val effectiveForked = record.forked
        val modeLabel = SubagentActivitySnapshot.modeLabel(
            readonly = effectiveReadonly,
            forked = effectiveForked,
        )

        val settings = runCatching { settingsProvider() }.getOrDefault(SubagentSettings())
        val resolvedConfig = runCatching {
            configProvider(effectiveForked)
        }.getOrElse { throwable ->
            SubagentSessionStore.releaseActive(sessionScopeKey, subagentId)
            controllerBinding.close()
            return errorResult("SUBAGENT_CONFIG_ERROR", throwable.message ?: "Unable to load subagent model configuration")
        }

        val modelLabel = resolvedConfig.modelDisplayName.ifBlank { resolvedConfig.model }
        val tracker = StepTracker(
            subagentId = subagentId,
            modeLabel = modeLabel,
            description = description,
            prompt = rawPrompt.truncateWithEllipsis(MAX_SNAPSHOT_PROMPT_CHARS),
            model = modelLabel,
            resumed = isResume,
            readonly = effectiveReadonly,
            forked = effectiveForked,
            parentRunId = parentRunId,
            parentToolCallId = toolCall.id,
            sessionScopeKey = sessionScopeKey,
        )

        var lastEmitNanos = 0L
        var lastEmittedJson: String? = null
        fun publishSnapshot(force: Boolean): String {
            val now = nanoTime()
            if (!force && lastEmittedJson != null && now - lastEmitNanos < PROGRESS_THROTTLE_NANOS) {
                return lastEmittedJson.orEmpty()
            }
            val encoded = tracker.wireSnapshot().encodeForWire()
            if (!force && encoded == lastEmittedJson) {
                return encoded
            }
            lastEmitNanos = now
            lastEmittedJson = encoded
            onProgress(
                AgentEvent.SubagentProgress(
                    round = parentRound,
                    toolCallId = toolCall.id,
                    subagentId = subagentId,
                    subagentType = modeLabel,
                    snapshotJson = encoded,
                ),
            )
            return encoded
        }

        publishSnapshot(force = true)

        val resourceScope = SubagentResourceScope(
            parentBrowserKey = sessionScopeKey,
            parentRunId = parentRunId.ifBlank { sessionScopeKey },
            subagentId = subagentId,
            isCancelled = { childController.isCancelled || parentController.isCancelled },
        )
        val resourceCancelBinding = childController.register(resourceScope::close)

        var permit: AutoCloseable? = null
        return try {
            permit = concurrencyPool.acquire(
                maxConcurrent = settings.effectiveMaxConcurrent,
                isCancelled = { childController.isCancelled || parentController.isCancelled },
                onQueued = {
                    tracker.markQueued()
                    publishSnapshot(force = true)
                },
            )
            tracker.markRunning()
            publishSnapshot(force = true)

            val capabilitiesSnapshot = capabilitiesProvider()
            val effectiveUserPrompt = if (isResume) {
                rawPrompt
            } else {
                SubagentContextEnvelope.wrapInitialPrompt(
                    subagentId = subagentId,
                    description = description,
                    prompt = rawPrompt,
                    readonly = effectiveReadonly,
                    forked = effectiveForked,
                    rootAvailable = capabilitiesSnapshot.rootAvailable,
                    terminalToolsEnabled = resolvedConfig.terminalTools,
                    executionContext = executionContext,
                )
            }

            val scopedDelegate = scopedToolsFactory(subagentId, childController, resourceScope)
            val guardedToolExecutor = AgentModelClient.ToolExecutor { subCall ->
                childController.throwIfCancelled()
                when (
                    val decision = SubagentToolGuard.evaluate(
                        toolName = subCall.name,
                        argumentsJson = subCall.argumentsJson,
                        readonly = effectiveReadonly,
                    )
                ) {
                    ToolExecutionDecision.Allow ->
                        resourceScope.executeWithResourceGuards(subCall, scopedDelegate)
                    is ToolExecutionDecision.Reject ->
                        AgentModelClient.ToolResult(
                            content = JSONObject()
                                .put("ok", false)
                                .put("code", decision.code)
                                .put("message", decision.message)
                                .toString(),
                        )
                }
            }

            val response = AgentModelClient.complete(
                config = resolvedConfig,
                prompt = effectiveUserPrompt,
                toolExecutor = guardedToolExecutor,
                history = record.history,
                provider = providerFactory(resolvedConfig),
                runController = childController,
                skillContext = skillContext,
                memoryContext = memoryContext,
                roleplayContext = if (effectiveForked) roleplayContext else null,
                additionalTools = additionalToolsProvider(),
                executionContext = executionContext,
                capabilitiesProvider = capabilitiesProvider,
                sessionId = if (effectiveForked) sessionScopeKey else "$sessionScopeKey-$subagentId",
                operationId = "${toolCall.id}-$subagentId",
                extraSystemContext = extraSystemContext,
                deviceProfile = deviceProfile,
                toolFilter = parentToolFilter,
                maxRounds = settings.effectiveMaxSteps,
                repeatToolBreakerEnabled = true,
                onEvent = { childEvent ->
                    val force = tracker.onChildEvent(childEvent)
                    publishSnapshot(force = force)
                },
            )

            val updatedHistory = record.history +
                AgentModelClient.buildUserHistoryMessage(effectiveUserPrompt, emptyList()) +
                response.transcript
            val stopReason = response.stopReason.ifBlank { SubagentActivitySnapshot.STOP_COMPLETED }
            tracker.markCompleted(response.content, stopReason)
            SubagentSessionStore.settle(
                context = appContext,
                record = record.copy(readonly = effectiveReadonly),
                parentToolCallId = toolCall.id,
                description = description,
                prompt = rawPrompt,
                modelId = resolvedConfig.model,
                modelDisplayName = modelLabel,
                status = SubagentActivitySnapshot.STATUS_COMPLETED,
                stopReason = stopReason,
                updatedHistory = updatedHistory,
                fullSteps = tracker.fullSteps(),
                outputText = response.content,
                errorText = null,
                usage = tracker.currentUsage(),
                totalToolSteps = tracker.toolCount(),
                hasSensitiveReads = response.hasSensitiveReads,
            )
            val terminalSnapshot = publishSnapshot(force = true)

            val backgroundJobs = resourceScope.startedTerminalJobIds()
            AgentModelClient.ToolResult(
                content = buildCompletedResultJson(
                    subagentId = subagentId,
                    modeLabel = modeLabel,
                    resumed = isResume,
                    readonly = effectiveReadonly,
                    forked = effectiveForked,
                    description = description,
                    modelLabel = modelLabel,
                    stopReason = stopReason,
                    toolCalls = tracker.toolCount(),
                    summary = response.content,
                    sources = response.sources,
                    startedJobs = backgroundJobs,
                ),
                command = terminalSnapshot,
            )
        } catch (throwable: Throwable) {
            val userStoppedSingle = activeHandle.userCancelled.get() && !parentController.isCancelled
            val parentCancelled = parentController.isCancelled
            val cancelled = parentCancelled ||
                userStoppedSingle ||
                childController.isCancelled ||
                throwable is AgentRunCancelledException

            val partialTranscript = (throwable as? AgentModelExecutionException)?.transcript
            val updatedHistory = partialTranscript?.let { transcript ->
                val savedPrompt = if (isResume) rawPrompt else "[$description]\n$rawPrompt"
                record.history +
                    AgentModelClient.buildUserHistoryMessage(savedPrompt, emptyList()) +
                    transcript
            }
            val partialText = tracker.partialOutput()
            val stopReason = classifyFailureStopReason(
                throwable = throwable,
                userStoppedSingle = userStoppedSingle,
                parentCancelled = parentCancelled,
                cancelled = cancelled,
            )
            val errorMessage = when {
                userStoppedSingle -> AppStrings.get(R.string.subagent_status_stopped, "Stopped")
                cancelled -> AppStrings.get(R.string.subagent_status_stopped, "Stopped")
                else -> throwable.message ?: throwable.javaClass.simpleName
            }
            if (cancelled) {
                tracker.markCancelled(partialText, stopReason)
            } else {
                tracker.markFailed(errorMessage, partialText, stopReason)
            }

            SubagentSessionStore.settle(
                context = appContext,
                record = record.copy(readonly = effectiveReadonly),
                parentToolCallId = toolCall.id,
                description = description,
                prompt = rawPrompt,
                modelId = resolvedConfig.model,
                modelDisplayName = modelLabel,
                status = if (cancelled) {
                    SubagentActivitySnapshot.STATUS_CANCELLED
                } else {
                    SubagentActivitySnapshot.STATUS_FAILED
                },
                stopReason = stopReason,
                updatedHistory = updatedHistory,
                fullSteps = tracker.fullSteps(),
                outputText = partialText,
                errorText = errorMessage,
                usage = tracker.currentUsage(),
                totalToolSteps = tracker.toolCount(),
                hasSensitiveReads = false,
            )
            val terminalSnapshot = publishSnapshot(force = true)

            if (parentCancelled) {
                throw AgentRunCancelledException()
            }

            AgentModelClient.ToolResult(
                content = buildFailedResultJson(
                    subagentId = subagentId,
                    modeLabel = modeLabel,
                    resumed = isResume,
                    readonly = effectiveReadonly,
                    forked = effectiveForked,
                    description = description,
                    modelLabel = modelLabel,
                    cancelled = cancelled,
                    userStoppedSingle = userStoppedSingle,
                    stopReason = stopReason,
                    errorMessage = errorMessage,
                    partialOutput = partialText,
                    toolCalls = tracker.toolCount(),
                ),
                command = terminalSnapshot,
            )
        } finally {
            closeQuietly("permit") { permit?.close() }
            closeQuietly("resource_cancel_binding") { resourceCancelBinding.close() }
            closeQuietly("resource_scope") { resourceScope.close() }
            closeQuietly("controller_binding") { controllerBinding.close() }
            SubagentSessionStore.releaseActive(sessionScopeKey, subagentId)
        }
    }

    private inline fun closeQuietly(tag: String, block: () -> Unit) {
        runCatching(block).onFailure { err ->
            AndroidAgentLogger.warn("Subagent cleanup failed: resource=$tag type=${err.javaClass.simpleName}")
        }
    }

    private fun buildCompletedResultJson(
        subagentId: String,
        modeLabel: String,
        resumed: Boolean,
        readonly: Boolean,
        forked: Boolean,
        description: String,
        modelLabel: String,
        stopReason: String,
        toolCalls: Int,
        summary: String,
        sources: List<CitationSource>,
        startedJobs: List<String>,
    ): String = JSONObject()
        .put("ok", true)
        .put("subagent_id", subagentId)
        .put("subagent_type", modeLabel)
        .put("resumed", resumed)
        .put("readonly", readonly)
        .put("forked", forked)
        .put("description", description)
        .put("model", modelLabel)
        .put("status", SubagentActivitySnapshot.STATUS_COMPLETED)
        .put("stop_reason", stopReason)
        .put("tool_calls", toolCalls)
        .put("summary", summary)
        .apply {
            if (sources.isNotEmpty()) {
                val sourcesArray = JSONArray()
                sources.forEach { src ->
                    sourcesArray.put(
                        JSONObject()
                            .put("url", src.url)
                            .put("title", src.title),
                    )
                }
                put("sources", sourcesArray)
            }
            if (startedJobs.isNotEmpty()) {
                put("started_background_jobs", JSONArray(startedJobs))
            }
            if (stopReason == SubagentActivitySnapshot.STOP_MAX_STEPS) {
                put(
                    "notice",
                    "This subagent reached the per-run step limit (max_steps) and returned a handoff. If key steps remain, resume to continue.",
                )
            } else if (stopReason == SubagentActivitySnapshot.STOP_REPEAT_BREAKER) {
                put(
                    "notice",
                    "This subagent stopped after repeating the same tool call (repeat_breaker). To continue, resume with the missing input or a different execution path.",
                )
            }
            put(
                "resume_hint",
                "To follow up or continue from this subagent's existing context, call subagent(resume=\"$subagentId\", description=\"...\", prompt=\"...\").",
            )
        }
        .toString()

    private fun buildFailedResultJson(
        subagentId: String,
        modeLabel: String,
        resumed: Boolean,
        readonly: Boolean,
        forked: Boolean,
        description: String,
        modelLabel: String,
        cancelled: Boolean,
        userStoppedSingle: Boolean,
        stopReason: String,
        errorMessage: String,
        partialOutput: String,
        toolCalls: Int,
    ): String = JSONObject()
        .put("ok", false)
        .put(
            "code",
            when {
                userStoppedSingle -> "SUBAGENT_STOPPED_BY_USER"
                cancelled -> "SUBAGENT_CANCELLED"
                else -> "SUBAGENT_FAILED"
            },
        )
        .put("subagent_id", subagentId)
        .put("subagent_type", modeLabel)
        .put("resumed", resumed)
        .put("readonly", readonly)
        .put("forked", forked)
        .put("description", description)
        .put("model", modelLabel)
        .put(
            "status",
            if (cancelled) {
                SubagentActivitySnapshot.STATUS_CANCELLED
            } else {
                SubagentActivitySnapshot.STATUS_FAILED
            },
        )
        .put("stop_reason", stopReason)
        .put("tool_calls", toolCalls)
        .put("message", errorMessage)
        .apply {
            if (partialOutput.isNotBlank()) {
                put("partial_output", partialOutput)
            }
            if (userStoppedSingle) {
                // 用户主动停止单实例时故意不提供 resume_hint，避免主模型违背用户意图自动重启。
                put(
                    "next_step",
                    "The user manually stopped this subagent ($subagentId). Respect that intent and reply from the information already available. Do not restart or retry this subtask unless the user asks again.",
                )
            } else if (!cancelled) {
                val guidance = when (stopReason) {
                    SubagentActivitySnapshot.STOP_CONTENT_FILTER ->
                        "The upstream provider's content filter blocked this subtask output. Do not resume it unchanged; rewrite or split the task, or handle it directly in the main Agent."
                    SubagentActivitySnapshot.STOP_MAX_TOKENS ->
                        "The subtask hit the per-turn output length limit. Resume with subagent(resume=\"$subagentId\", description=\"$description\", prompt=\"Summarize the unfinished conclusion more briefly\")."
                    else ->
                        "Resume with subagent(resume=\"$subagentId\", description=\"$description\", prompt=\"Continue the unfinished work\"), or take over directly in the main Agent."
                }
                put("next_step", guidance)
                if (stopReason != SubagentActivitySnapshot.STOP_CONTENT_FILTER) {
                    put(
                        "resume_hint",
                        "subagent(resume=\"$subagentId\", description=\"$description\", prompt=\"Continue the unfinished work\")",
                    )
                }
            }
        }
        .toString()

    private fun classifyFailureStopReason(
        throwable: Throwable,
        userStoppedSingle: Boolean,
        parentCancelled: Boolean,
        cancelled: Boolean,
    ): String {
        if (userStoppedSingle) return SubagentActivitySnapshot.STOP_USER_CANCELLED
        if (parentCancelled || cancelled) return SubagentActivitySnapshot.STOP_PARENT_CANCELLED
        val modelFailure = (throwable as? AgentModelExecutionException)?.cause as? AgentModelFailure
            ?: (throwable as? AgentModelFailure)
        return when (modelFailure?.code) {
            "MODEL_OUTPUT_LIMIT" -> SubagentActivitySnapshot.STOP_MAX_TOKENS
            "MODEL_CONTENT_FILTER" -> SubagentActivitySnapshot.STOP_CONTENT_FILTER
            else -> SubagentActivitySnapshot.STOP_PROVIDER_ERROR
        }
    }

    private fun errorResult(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    /**
     * 进程级子分身公平排队信号量池。
     *
     * 支持运行时按最新的 `maxConcurrent` 设置动态伸缩许可上限，超额调用进入 FIFO 等待队列而非报错失败。
     */
    internal class SubagentConcurrencyPool {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private val waiters = ArrayDeque<Any>()
        private var activeCount = 0

        fun acquire(
            maxConcurrent: Int,
            isCancelled: () -> Boolean,
            onQueued: () -> Unit = {},
        ): AutoCloseable {
            val limit = maxConcurrent.coerceAtLeast(1)
            val fastAcquired = lock.withLock {
                if (isCancelled()) throw AgentRunCancelledException()
                if (activeCount < limit && waiters.isEmpty()) {
                    activeCount += 1
                    true
                } else {
                    false
                }
            }
            if (fastAcquired) {
                return PermitRelease()
            }

            onQueued()
            val token = Any()
            lock.withLock {
                waiters.addLast(token)
            }
            var acquired = false
            try {
                lock.withLock {
                    while (true) {
                        if (isCancelled()) {
                            waiters.remove(token)
                            condition.signalAll()
                            throw AgentRunCancelledException()
                        }
                        if (waiters.peekFirst() === token && activeCount < limit) {
                            waiters.removeFirst()
                            activeCount += 1
                            acquired = true
                            condition.signalAll()
                            break
                        }
                        condition.await(150L, TimeUnit.MILLISECONDS)
                    }
                }
                return PermitRelease()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                lock.withLock {
                    waiters.remove(token)
                    if (acquired) {
                        activeCount = (activeCount - 1).coerceAtLeast(0)
                    }
                    condition.signalAll()
                }
                throw AgentRunCancelledException()
            }
        }

        private inner class PermitRelease : AutoCloseable {
            private var released = false

            override fun close() {
                lock.withLock {
                    if (released) return
                    released = true
                    activeCount = (activeCount - 1).coerceAtLeast(0)
                    condition.signalAll()
                }
            }
        }
    }

    private class StepTracker(
        private val subagentId: String,
        private val modeLabel: String,
        private val description: String,
        private val prompt: String,
        private val model: String,
        private val resumed: Boolean,
        private val readonly: Boolean,
        private val forked: Boolean,
        private val parentRunId: String,
        private val parentToolCallId: String,
        private val sessionScopeKey: String,
    ) {
        private val lock = Any()
        private val steps = mutableListOf<SubagentStepSnapshot>()
        private var totalToolSteps = 0
        private var status = SubagentActivitySnapshot.STATUS_RUNNING
        private var stopReason = ""
        private var currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "Thinking…")
        private val roundTexts = linkedMapOf<Int, StringBuilder>()
        private var finalOutput = ""
        private var errorText: String? = null
        private var latestTurnUsage: AgentTokenUsage? = null
        private var pendingStepUsage: AgentTokenUsage? = null
        private var compactionInputTokens = 0
        private var compactionCachedTokens = 0
        private var compactionCacheWriteTokens = 0
        private var compactionOutputTokens = 0
        private var compactionReasoningTokens = 0
        private var compactionLlmMs = 0L

        fun markQueued() = synchronized(lock) {
            status = SubagentActivitySnapshot.STATUS_QUEUED
            currentAction = AppStrings.get(R.string.subagent_status_queued, "Queued…")
        }

        fun markRunning() = synchronized(lock) {
            if (status == SubagentActivitySnapshot.STATUS_QUEUED) {
                status = SubagentActivitySnapshot.STATUS_RUNNING
                currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "Thinking…")
            }
        }

        fun onChildEvent(event: AgentEvent): Boolean = synchronized(lock) {
            when (event) {
                is AgentEvent.RoundStarted -> {
                    status = SubagentActivitySnapshot.STATUS_RUNNING
                    pendingStepUsage = null
                    currentAction = if (event.round <= 1) {
                        AppStrings.get(R.string.subagent_i18n_action_thinking, "Thinking…")
                    } else {
                        AppStrings.get(R.string.subagent_i18n_action_thinking_round, "Thinking (round %1\$d)…", event.round)
                    }
                    true
                }

                is AgentEvent.AssistantBlockDelta -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (current.detail + event.delta).takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                            )
                        } else {
                            appendStepBounded(
                                SubagentStepSnapshot(
                                    id = stepId,
                                    kind = SubagentStepSnapshot.KIND_THINKING,
                                    title = AppStrings.get(R.string.subagent_i18n_step_thinking, "Thinking"),
                                    detail = event.delta.takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                    status = SubagentStepSnapshot.STATUS_RUNNING,
                                ),
                            )
                        }
                        currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "Thinking…")
                        false
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        roundTexts.getOrPut(event.round) { StringBuilder() }.append(event.delta)
                        currentAction = AppStrings.get(R.string.subagent_i18n_action_summarizing, "Summarizing report…")
                        false
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.AssistantBlockEnd -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (event.replacementContent ?: current.detail)
                                    .trim()
                                    .takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_SUCCESS,
                            )
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        if (event.replacementContent != null) {
                            roundTexts[event.round] = StringBuilder(event.replacementContent)
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.ToolStarted -> {
                    finishRunningThinkingSteps()
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val title = event.argsPreview.ifBlank { event.name }
                    val readableCommand = FileActivityPayload.decode(event.command)?.oneLineSummary()
                        ?: event.command?.trim().orEmpty()
                    val detail = readableCommand.takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                    if (steps.none { it.id == stepId }) {
                        totalToolSteps += 1
                        appendStepBounded(
                            SubagentStepSnapshot(
                                id = stepId,
                                kind = SubagentStepSnapshot.KIND_TOOL,
                                title = title,
                                detail = detail,
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                                toolName = event.name,
                            ),
                        )
                    }
                    currentAction = title
                    true
                }

                is AgentEvent.ToolFinished -> {
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val existingIndex = steps.indexOfLast { it.id == stepId }
                    val stepStatus = if (event.success == false) {
                        SubagentStepSnapshot.STATUS_FAILED
                    } else {
                        SubagentStepSnapshot.STATUS_SUCCESS
                    }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        val headDetail = FileActivityPayload.decode(event.command)?.oneLineSummary()
                            ?.takeIf { it.isNotBlank() }
                            ?: current.detail.takeIf { it.isNotBlank() }
                        val combinedDetail = listOfNotNull(
                            headDetail,
                            event.resultSummary.trim().takeIf { it.isNotBlank() },
                        ).joinToString("\n").takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                        steps[existingIndex] = current.copy(
                            status = stepStatus,
                            detail = combinedDetail,
                        )
                    }
                    currentAction = AppStrings.get(R.string.subagent_i18n_action_analyzing, "Analyzing results…")
                    true
                }

                is AgentEvent.ModelRetryScheduled -> {
                    val delaySeconds = (event.delayMs / 1_000).coerceAtLeast(1)
                    currentAction = AppStrings.get(R.string.subagent_i18n_action_retrying, "Model temporarily unavailable, retrying in %1\$ds (%2\$d/%3\$d)…",
                        delaySeconds,
                        event.attempt,
                        event.maxAttempts,
                    )
                    true
                }

                is AgentEvent.UsageReceived -> {
                    if (event.usage.stepCount != null) {
                        latestTurnUsage = event.usage
                        pendingStepUsage = null
                    } else {
                        pendingStepUsage = event.usage
                    }
                    false
                }

                is AgentEvent.ContextCompaction -> {
                    if (event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) {
                        event.usage?.let { usage ->
                            compactionInputTokens += usage.inputTokens ?: 0
                            compactionCachedTokens += usage.cachedTokens ?: 0
                            compactionCacheWriteTokens += usage.cacheWriteTokens ?: 0
                            compactionOutputTokens += usage.outputTokens ?: 0
                            compactionReasoningTokens += usage.reasoningTokens ?: 0
                            compactionLlmMs += usage.llmMs ?: 0L
                        }
                    }
                    false
                }

                else -> false
            }
        }

        fun markCompleted(content: String, reason: String) = synchronized(lock) {
            finishRunningThinkingSteps()
            status = SubagentActivitySnapshot.STATUS_COMPLETED
            stopReason = reason
            finalOutput = content.trim().takeUtf16Safe(MAX_PERSISTED_OUTPUT_CHARS)
            val tools = toolCount()
            currentAction = if (tools > 0) {
                AppStrings.get(R.string.subagent_completed_with_tools, "Completed · %1\$d tool calls", tools)
            } else {
                AppStrings.get(R.string.subagent_status_completed, "Completed")
            }
        }

        fun markFailed(error: String, partial: String, reason: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_FAILED
            stopReason = reason
            errorText = error.takeUtf16Safe(1_000)
            if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            currentAction = error.lineSequence().firstOrNull()?.takeUtf16Safe(80)
                ?: AppStrings.get(R.string.subagent_i18n_action_failed, "Execution failed")
        }

        fun markCancelled(partial: String, reason: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_CANCELLED
            stopReason = reason
            val stopped = AppStrings.get(R.string.subagent_status_stopped, "Stopped")
            errorText = stopped
            if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            currentAction = stopped
        }

        fun partialOutput(): String = synchronized(lock) {
            if (finalOutput.isNotBlank()) return finalOutput.takeLastUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            val streamed = roundTexts.values
                .map { it.toString().trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
                .takeLastUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
            if (streamed.isNotBlank()) return streamed
            val completedTools = steps.filter {
                it.kind == SubagentStepSnapshot.KIND_TOOL && it.status == SubagentStepSnapshot.STATUS_SUCCESS
            }.takeLast(8)
            if (completedTools.isEmpty()) return ""
            buildString {
                appendLine("[Completed step log]")
                completedTools.forEach { step ->
                    append("- ").append(step.title.ifBlank { step.toolName })
                    if (step.detail.isNotBlank()) {
                        append(": ").append(step.detail.lineSequence().firstOrNull().orEmpty().takeUtf16Safe(160))
                    }
                    appendLine()
                }
            }.trim().takeLastUtf16Safe(MAX_PARTIAL_OUTPUT_CHARS)
        }

        fun toolCount(): Int = synchronized(lock) { totalToolSteps }

        fun fullSteps(): List<SubagentStepSnapshot> = synchronized(lock) { steps.toList() }

        fun currentUsage(): SubagentUsageSnapshot? = synchronized(lock) { buildUsageSnapshotLocked() }

        fun wireSnapshot(): SubagentActivitySnapshot = synchronized(lock) {
            val liveOutput = if (finalOutput.isNotBlank()) {
                finalOutput.takeUtf16Safe(MAX_WIRE_OUTPUT_CHARS)
            } else {
                roundTexts.values.lastOrNull()?.toString()?.trim().orEmpty().takeLastUtf16Safe(MAX_WIRE_OUTPUT_CHARS)
            }
            val retainedSteps = steps.takeLast(MAX_WIRE_STEPS)
            SubagentActivitySnapshot(
                subagentId = subagentId,
                subagentType = modeLabel,
                description = description,
                prompt = prompt,
                model = model,
                resumed = resumed,
                readonly = readonly,
                forked = forked,
                status = status,
                stopReason = stopReason,
                currentAction = currentAction,
                steps = retainedSteps,
                output = liveOutput,
                error = errorText,
                usage = buildUsageSnapshotLocked(),
                totalToolSteps = totalToolSteps,
                omittedSteps = (steps.size - retainedSteps.size).coerceAtLeast(0),
                parentRunId = parentRunId,
                parentToolCallId = parentToolCallId,
                sessionScopeKey = sessionScopeKey,
            )
        }

        private fun appendStepBounded(step: SubagentStepSnapshot) {
            if (steps.size >= MAX_PERSISTED_STEPS) {
                steps.removeAt(0)
            }
            steps += step
        }

        private fun buildUsageSnapshotLocked(): SubagentUsageSnapshot? {
            val settled = latestTurnUsage
            val pending = pendingStepUsage
            val totalInput = (settled?.inputTokens ?: 0) + (pending?.inputTokens ?: 0) + compactionInputTokens
            val totalCached = (settled?.cachedTokens ?: 0) + (pending?.cachedTokens ?: 0) + compactionCachedTokens
            val totalCacheWrite = (settled?.cacheWriteTokens ?: 0) + (pending?.cacheWriteTokens ?: 0) + compactionCacheWriteTokens
            val totalOutput = (settled?.outputTokens ?: 0) + (pending?.outputTokens ?: 0) + compactionOutputTokens
            val totalReasoning = (settled?.reasoningTokens ?: 0) + (pending?.reasoningTokens ?: 0) + compactionReasoningTokens
            val totalLlmMs = (settled?.llmMs ?: 0L) + (pending?.llmMs ?: 0L) + compactionLlmMs
            return if (
                totalInput > 0 || totalCached > 0 || totalCacheWrite > 0 || totalOutput > 0 || totalLlmMs > 0L
            ) {
                SubagentUsageSnapshot(
                    inputTokens = totalInput,
                    cachedTokens = totalCached,
                    cacheWriteTokens = totalCacheWrite,
                    outputTokens = totalOutput,
                    reasoningTokens = totalReasoning,
                    llmMs = totalLlmMs,
                )
            } else {
                null
            }
        }

        private fun finishRunningThinkingSteps() {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.kind == SubagentStepSnapshot.KIND_THINKING &&
                    step.status == SubagentStepSnapshot.STATUS_RUNNING
                ) {
                    steps[index] = step.copy(status = SubagentStepSnapshot.STATUS_SUCCESS)
                }
            }
        }

        private fun finishAllRunningSteps(terminalStatus: String) {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.status == SubagentStepSnapshot.STATUS_RUNNING) {
                    steps[index] = step.copy(status = terminalStatus)
                }
            }
        }
    }

    companion object {
        private val GLOBAL_CONCURRENCY_POOL = SubagentConcurrencyPool()

        private const val PROGRESS_THROTTLE_NANOS = 200_000_000L
        private const val MAX_SNAPSHOT_PROMPT_CHARS = 4_000
        private const val MAX_STEP_DETAIL_CHARS = 2_000
        private const val MAX_WIRE_OUTPUT_CHARS = 12_000
        private const val MAX_PARTIAL_OUTPUT_CHARS = 16_000
        private const val MAX_PERSISTED_OUTPUT_CHARS = 64_000
        private const val MAX_WIRE_STEPS = 48
        private const val MAX_PERSISTED_STEPS = 256
    }
}
