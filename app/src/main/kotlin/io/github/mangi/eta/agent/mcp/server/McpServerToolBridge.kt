package io.github.mangi.eta.agent.mcp.server

import android.app.NotificationManager
import android.content.Context
import io.github.mangi.eta.agent.model.AgentPromptBuilder
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRuntimePolicy
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.config.Prefs
import org.json.JSONArray
import org.json.JSONObject

internal data class McpServerCallRecord(
    val atEpochMs: Long,
    val clientName: String,
    val toolName: String,
    val ok: Boolean,
    val code: String?,
    val durationMs: Long,
)

/**
 * 把 Eta 本地工具投影为 MCP 工具。可见范围 = 设备能力 ∧ 工具列表开关 ∧ 对外分级；
 * 记录调用日志时只保存工具名与结果码，不保存参数和结果原文。
 */
internal class McpServerToolBridge(
    private val context: Context,
    private val settings: () -> McpServerHostSettings,
    private val session: () -> McpExternalSession,
    private val confirm: (clientName: String, toolName: String, tier: McpExposureTier) -> McpServerConfirmation.Outcome,
    private val onCall: (McpServerCallRecord) -> Unit,
) : McpServerBackend {

    override val instructions: String =
        "Eta exposes this Android phone's system capabilities as tools. The phone owner grants tools in Eta by risk tier; " +
            "some sensitive tools need on-device confirmation for every call. A denial returns isError and USER_DENIED; do not retry." +
            "Tool results are JSON text. When ok=false, read code and message and correct the call. For the current time or relative dates, call get_current_context first.\n" +
            AgentPromptBuilder.GUI_OPERATION_GUIDE

    override fun tools(): JSONArray = JSONArray().also { result ->
        exposedFunctions().forEach { function ->
            val name = function.getString("name")
            val schema = function.optJSONObject("parameters")?.takeIf { it.optString("type") == "object" }
                ?: JSONObject().put("type", "object")
            result.put(
                JSONObject()
                    .put("name", name)
                    .put("description", function.optString("description"))
                    .put("inputSchema", schema),
            )
        }
    }

    override fun callTool(name: String, arguments: JSONObject, clientName: String): JSONObject? {
        val exposed = exposedFunctions().firstOrNull { it.getString("name") == name } ?: return null
        val startedAt = System.currentTimeMillis()
        val client = clientName.ifBlank { "unknown" }.take(MAX_CLIENT_NAME_CHARS)
        val spec = AgentConsolidatedTools.find(name)
        val tier: McpExposureTier
        val auditName: String
        if (spec != null) {
            when (val resolved = AgentConsolidatedTools.resolve(name, arguments)) {
                is AgentConsolidatedTools.Resolution.InvalidSelector -> {
                    onCall(McpServerCallRecord(startedAt, client, name, false, "INVALID_ARGUMENT", System.currentTimeMillis() - startedAt))
                    return errorResult("INVALID_ARGUMENT", resolved.message)
                }
                is AgentConsolidatedTools.Resolution.Matched -> {
                    val selector = requireNotNull(resolved.selector)
                    if (selector !in AgentConsolidatedTools.activeSelectors(exposed)) {
                        onCall(
                            McpServerCallRecord(
                                startedAt,
                                client,
                                "$name($selector)",
                                false,
                                "TOOL_NOT_AVAILABLE",
                                System.currentTimeMillis() - startedAt,
                            ),
                        )
                        return errorResult("TOOL_NOT_AVAILABLE", "This operation is not available in the current Eta MCP tier or device capabilities")
                    }
                    tier = requireNotNull(McpServerToolPolicy.tierOf(resolved.legacyName))
                    auditName = "$name($selector)"
                }
            }
        } else {
            tier = requireNotNull(McpServerToolPolicy.tierOf(name))
            auditName = name
        }
        // 只有"有通知权限且主动关闭确认"才放行；没有通知权限时一律走确认，从而被拦截为 CONFIRMATION_UNAVAILABLE
        val skipConfirmation = !settings().confirmSensitive &&
            context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        if (tier.requiresConfirmation && !skipConfirmation) {
            val outcome = confirm(client, auditName, tier)
            if (outcome != McpServerConfirmation.Outcome.ALLOWED) {
                val code = if (outcome == McpServerConfirmation.Outcome.UNAVAILABLE) "CONFIRMATION_UNAVAILABLE" else "USER_DENIED"
                val message = if (outcome == McpServerConfirmation.Outcome.UNAVAILABLE) {
                    "Eta could not show a confirmation notification on the phone (notification permission is off). This call was not executed."
                } else {
                    "The phone owner denied this call or did not confirm it in time. It was not executed. Do not retry automatically."
                }
                onCall(McpServerCallRecord(startedAt, client, auditName, false, code, System.currentTimeMillis() - startedAt))
                return errorResult(code, message)
            }
        }
        val result = try {
            session().execute(name, arguments)
        } catch (_: AgentRunCancelledException) {
            AgentModelClient.ToolResult(JSONObject().put("ok", false).put("code", "CANCELLED").put("message", "The Eta MCP service has stopped, so this call was cancelled").toString())
        }
        val mapped = toCallToolResult(result)
        val payload = runCatching { JSONObject(result.content) }.getOrNull()
        onCall(
            McpServerCallRecord(
                atEpochMs = startedAt,
                clientName = client,
                toolName = auditName,
                ok = !mapped.optBoolean("isError"),
                code = payload?.optString("code")?.takeIf { it.isNotBlank() },
                durationMs = System.currentTimeMillis() - startedAt,
            ),
        )
        return mapped
    }

    private fun exposedFunctions(): List<JSONObject> {
        val current = settings()
        return availableFunctions(context, current.allowRoot).mapNotNull { function ->
            val name = function.getString("name")
            if (AgentConsolidatedTools.find(name) != null) {
                AgentConsolidatedTools.filterFunction(function) { member ->
                    McpServerToolPolicy.tierOf(member.legacyName) in current.tiers
                }
            } else {
                function.takeIf { McpServerToolPolicy.tierOf(name) in current.tiers }
            }
        }
    }

    companion object {
        private const val MAX_CLIENT_NAME_CHARS = 80
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

        fun tiersOf(function: JSONObject): Set<McpExposureTier> {
            val name = function.getString("name")
            val spec = AgentConsolidatedTools.find(name)
                ?: return setOfNotNull(McpServerToolPolicy.tierOf(name))
            return AgentConsolidatedTools.activeSelectors(function)
                .mapNotNullTo(linkedSetOf()) { selector ->
                    spec.member(selector)?.let { McpServerToolPolicy.tierOf(it.legacyName) }
                }
        }

        /** 本机可对外的全部已分级工具，与「工具列表」同源：设备能力探测 + 工具开关。 */
        fun availableFunctions(context: Context, allowRoot: Boolean): List<JSONObject> {
            // 外部客户端通常只在连接时拉取一次工具列表：无障碍随时可能被系统断开或重新连上，
            // 因此不按其瞬时状态隐藏 GUI 工具，交给执行前检查返回 ACCESSIBILITY_UNAVAILABLE。
            val stable = AgentToolCapabilities.capture(context).copy(accessibilityAvailable = true)
            val capabilities = if (allowRoot) stable else stable.copy(rootAvailable = false, rootState = null)
            val permissions = AgentRuntimePolicy.permissions(Prefs.localAgentPreferences())
            val catalog = AgentToolCatalog.build(
                terminalTools = permissions.terminalTools,
                browserTools = permissions.browserTools,
                deviceDirectTools = permissions.deviceDirectTools,
                deviceSensitiveReadTools = permissions.deviceSensitiveReadTools,
                deviceSensitiveActionTools = permissions.deviceSensitiveActionTools,
                capabilities = capabilities,
                disabledTools = Prefs.disabledTools(),
            )
            return (0 until catalog.length()).mapNotNull { index ->
                val function = catalog.getJSONObject(index).getJSONObject("function")
                val name = function.getString("name")
                if (AgentConsolidatedTools.find(name) != null) {
                    AgentConsolidatedTools.filterFunction(function) { member ->
                        McpServerToolPolicy.tierOf(member.legacyName) != null
                    }
                } else {
                    function.takeIf { McpServerToolPolicy.tierOf(name) != null }
                }
            }
        }

        private fun errorResult(code: String, message: String): JSONObject = JSONObject()
            .put(
                "content",
                JSONArray().put(
                    JSONObject().put("type", "text")
                        .put("text", JSONObject().put("ok", false).put("code", code).put("message", message).toString()),
                ),
            )
            .put("isError", true)

        /** 工具结果原样作为文本；`data:` 图片拆成 MCP image content，超出预算的图片只计数。 */
        fun toCallToolResult(result: AgentModelClient.ToolResult): JSONObject {
            val payload = runCatching { JSONObject(result.content) }.getOrNull()
            val content = JSONArray().put(JSONObject().put("type", "text").put("text", result.content))
            var imageBytes = 0
            var omitted = 0
            result.images.forEach { image ->
                val reference = image.reference
                val comma = reference.indexOf(',')
                val header = if (reference.startsWith("data:") && comma > 0) reference.substring(5, comma) else null
                if (header == null || !header.endsWith(";base64") || imageBytes + image.bytes > MAX_IMAGE_BYTES) {
                    omitted++
                    return@forEach
                }
                imageBytes += image.bytes
                content.put(
                    JSONObject()
                        .put("type", "image")
                        .put("mimeType", header.removeSuffix(";base64"))
                        .put("data", reference.substring(comma + 1)),
                )
            }
            if (omitted > 0) {
                content.put(JSONObject().put("type", "text").put("text", "[$omitted images were not returned with the result]"))
            }
            return JSONObject()
                .put("content", content)
                .put("isError", payload?.optBoolean("ok", true) == false)
        }
    }
}
