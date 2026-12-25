package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.agent.imagegen.ImageGenToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentFileToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import java.util.Locale
import org.json.JSONObject

/**
 * 子分身在执行器入口的能力护栏。
 *
 * 所有判断统一派生自领域工具目录与 [AgentToolRequirements] 唯一事实源，不在 Schema 层动态裁剪工具列表，
 * 以保证父会话与多个并发子分身之间共享一致的请求前缀缓存。
 */
internal object SubagentToolGuard {
    private val FILE_WRITE_TOOLS = setOf(
        "write_file",
        "edit_file",
    )

    private val DEVICE_STATE_WRITE_TOOLS: Set<String> =
        AgentPhoneToolCatalog.entries.filter { it.write }.mapTo(linkedSetOf()) { it.name } + setOf(
            "set_setting",
            "set_device_state",
            "app_state_control",
            "set_alarm",
            "set_timer",
            "set_volume",
            "media_control",
        )

    private val LEGACY_GUI_MUTATION_TOOLS = setOf(
        "release_gui",
        "input_text",
        "replace_text",
        "clear_text",
        "paste_text",
    )

    private val ROOT_EXCLUSIVE_TOOLS: Set<String> = buildSet {
        add("memory_write")
        addAll(CharacterMemoryTools.NAMES.filter { it.endsWith("_write") })
        add("skills_install_from_github")
        add("terminal_daemon")
        addAll(ScheduledTaskToolCatalog.manageNames)
        addAll(ScheduledTaskToolCatalog.selfRunNames)
        addAll(ImageGenToolCatalog.names)
    }

    fun evaluate(
        toolName: String,
        argumentsJson: String,
        readonly: Boolean,
    ): ToolExecutionDecision {
        val normalized = toolName.trim()
        if (normalized.isEmpty()) {
            return ToolExecutionDecision.Reject(
                code = "UNKNOWN_TOOL",
                message = "Tool name cannot be empty",
            )
        }
        if (normalized == AgentSubagentToolCatalog.TOOL_NAME ||
            normalized == AgentSubagentToolCatalog.LEGACY_PROFILE_TOOL_NAME
        ) {
            return ToolExecutionDecision.Reject(
                code = "SUBAGENT_DEPTH_EXCEEDED",
                message = "Already at subagent depth (depth=1/1); nested subagent dispatch is not allowed. Use the base tools to complete this subtask directly.",
            )
        }
        if (normalized in ROOT_EXCLUSIVE_TOOLS) {
            return ToolExecutionDecision.Reject(
                code = "MAIN_AGENT_ONLY",
                message = "Tool $normalized is reserved for the main session; subagents cannot call it. If it is needed, describe that in the final report and leave it to the main Agent.",
            )
        }
        if (!readonly) {
            return ToolExecutionDecision.Allow
        }

        if (normalized in FILE_WRITE_TOOLS && normalized in AgentFileToolCatalog.names) {
            return readonlyReject(normalized, "Read-only evidence mode cannot write or modify files")
        }
        if (normalized in AgentTerminalToolCatalog.names || normalized == "run_command") {
            return readonlyReject(normalized, "Read-only evidence mode cannot run terminal commands; use file search or structured read tools instead")
        }
        if (AgentToolRequirements.requiresGuiControl(normalized) || normalized in LEGACY_GUI_MUTATION_TOOLS) {
            return readonlyReject(normalized, "Read-only evidence mode cannot launch apps or operate the screen UI")
        }
        val resolvedName = AgentConsolidatedTools.resolveName(normalized, argumentsJson)
        if (resolvedName != null && resolvedName in DEVICE_STATE_WRITE_TOOLS) {
            val targetLabel = if (resolvedName != normalized) {
                val selector = runCatching {
                    val spec = AgentConsolidatedTools.find(normalized)
                    spec?.let { JSONObject(argumentsJson.ifBlank { "{}" }).optString(it.discriminator).trim() }
                }.getOrNull().orEmpty()
                if (selector.isNotEmpty()) "$normalized($selector)" else normalized
            } else {
                normalized
            }
            return readonlyReject(targetLabel, "Read-only evidence mode cannot change device state, calendar events, alarms, or notes")
        }
        if (normalized == AgentConsolidatedTools.DEVICE_CONTROL.name) {
            return readonlyReject(normalized, "Read-only evidence mode cannot change device state, calendar events, alarms, or notes")
        }
        if (normalized == "browser_use") {
            val action = runCatching { JSONObject(argumentsJson).optString("action").trim().lowercase() }
                .getOrDefault("")
            if (action in setOf("type", "fill", "select_option", "set_checked", "press_key", "handle_dialog")) {
                return readonlyReject(
                    "browser_use($action)",
                    "Read-only evidence mode cannot type into or submit web forms; only navigation, snapshots, text extraction, element lookup, and scrolling are allowed",
                )
            }
        }
        if (normalized == "app_functions") {
            val action = runCatching {
                JSONObject(argumentsJson.ifBlank { "{}" }).optString("action").trim().lowercase(Locale.ROOT)
            }.getOrDefault("")
            if (action != "list") {
                return readonlyReject(
                    if (action.isEmpty()) normalized else "$normalized($action)",
                    "Read-only evidence mode may only discover AppFunctions via app_functions(action=list); external app actions are not allowed",
                )
            }
        }
        if (normalized.startsWith("mcp_")) {
            return readonlyReject(normalized, "Read-only evidence mode cannot call MCP tools that may have external side effects")
        }
        return ToolExecutionDecision.Allow
    }

    private fun readonlyReject(target: String, detail: String): ToolExecutionDecision.Reject =
        ToolExecutionDecision.Reject(
            code = "SUBAGENT_READONLY_LOCKED",
            message = "$detail (blocked call: $target). If a write is needed, explain it in the final reply and leave it to the main Agent.",
        )
}
