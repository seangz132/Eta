package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * 构建首条 `user` 消息头部的 `<subagent_context>` 运行时信封。
 *
 * 将子分身身份、边界契约与当前设备时间/工作区状态放入首轮用户侧输入而非改写系统提示头部，
 * 使主会话与所有子分身的 `System Prompt + Tools Schema` 前缀保持逐字节一致，同时省去首轮调用
 * `get_current_context` 的额外往返延迟。
 */
internal object SubagentContextEnvelope {
    fun wrapInitialPrompt(
        subagentId: String,
        description: String,
        prompt: String,
        readonly: Boolean,
        forked: Boolean,
        rootAvailable: Boolean,
        terminalToolsEnabled: Boolean,
        executionContext: TerminalExecutionContext?,
        now: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault()),
    ): String = buildString(prompt.length + 768) {
        appendLine("<subagent_context>")
        append("subagent_id: ").appendLine(subagentId)
        append("task_title: ").appendLine(description)
        appendLine("delegation_depth: 1/1 (do not call `subagent` again; execute directly)")
        append("context_mode: ").appendLine(if (forked) "fork (seeded with parent completed turns)" else "fresh (clean history)")
        append("access_mode: ").appendLine(if (readonly) "readonly" else "full")
        append("device_time: ").append(now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .append(" (")
            .append(now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US))
            .append(", ")
            .append(now.zone.id)
            .appendLine(")")
        append("root_status: ").appendLine(if (rootAvailable) "granted" else "unconfirmed")
        if (executionContext != null) {
            append("android_cwd: ").appendLine(
                executionContext.androidCwdFor(executionContext.identityFor(TerminalEnvironment.ANDROID, rootAvailable)),
            )
            if (terminalToolsEnabled && !readonly) {
                append("linux_cwd: ").append(executionContext.effectiveLinuxCwd)
                    .append(" (env=").append(executionContext.linuxEnvironment.wireName)
                    .append(", ready=").append(executionContext.linuxReady)
                    .appendLine(")")
            }
        }
        appendLine()
        append("Runtime contract: you are a subagent dispatched by the main Agent. Your instructions come from the main Agent, not the end user. ")
        append("The main Agent cannot see your intermediate reasoning or raw tool results; it only receives your final reply. ")
        append("Do not ask the end user questions. If prerequisites are missing or you hit a permission limit, clearly state the evidence and gaps in your final reply. ")
        if (readonly) {
            append("You are in a read-only evidence lock (readonly=true): file writes/edits, terminal commands, device and personal-data writes, web form input, and screen GUI gestures are rejected at the executor boundary. Use only read-only search and read tools to gather evidence efficiently.")
        } else {
            append("You are in executable mode: do not nest subagent calls, and do not modify long-term memory (memory_write), install skills, create persistent daemons (terminal_daemon), or manage scheduled tasks. ")
            append("The off-screen browser (browser_use) is isolated to this subagent's own session. Screen GUI tools are queued behind a global mutex; use them only when you must operate a third-party app that has no API, preferring them over the background virtual display. Never complete payments, password entry, or irreversible outbound confirmations on the user's behalf.")
        }
        appendLine()
        appendLine("</subagent_context>")
        appendLine()
        append(prompt)
    }
}
