package io.github.mangi.eta.agent.mcp

import android.util.Base64
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

internal class McpRunTool(
    val modelName: String,
    val server: McpServerSetting,
    val definition: McpToolDefinition,
    val bearerToken: String?,
)

/**
 * 一次 run 使用冻结的 MCP 工具目录，设置变更从下一次 run 生效。
 *
 * 启用工具数在 [DIRECT_TOOL_LIMIT] 以内时直接展开到模型工具数组；
 * 超出时自动切入 [McpCatalogTools] 目录模式，兼顾 Provider 工具上限与全量可达性。
 */
internal class McpRunSnapshot(
    val tools: List<McpRunTool>,
    val truncated: Boolean = false,
) {
    private val byModelName = tools.associateBy(McpRunTool::modelName)

    val usesCatalogMode: Boolean get() = tools.size > DIRECT_TOOL_LIMIT

    fun resolve(modelName: String): McpRunTool? = byModelName[modelName]

    fun serverSummaries(): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        tools.forEach { tool ->
            counts[tool.server.name] = (counts[tool.server.name] ?: 0) + 1
        }
        return counts.entries.map { it.key to it.value }
    }

    fun appendModelTools(destination: JSONArray) {
        if (usesCatalogMode) {
            McpCatalogTools.appendSchemas(this, destination)
            return
        }
        tools.forEach { tool ->
            val description = buildString {
                append("MCP server \"").append(tool.server.name).append("\" tools")
                tool.definition.description.trim().takeIf { it.isNotBlank() }?.let {
                    append(". ").append(it)
                }
            }
            destination.put(
                AgentToolSchema.function(
                    name = tool.modelName,
                    description = description,
                    parameters = parseSchemaObject(tool.definition.inputSchemaJson),
                ),
            )
        }
    }

    companion object {
        val EMPTY = McpRunSnapshot(emptyList())

        const val DIRECT_TOOL_LIMIT = 64
        const val MAX_SNAPSHOT_TOOLS = 4_096

        suspend fun load(): McpRunSnapshot {
            val loaded = mutableListOf<Pair<McpServerSetting, String?>>()
            val now = System.currentTimeMillis()
            McpServerRepository.enabledServers().forEach { configured ->
                val bearerToken = runCatching {
                    McpOAuthManager.resolveAccessToken(configured)
                }.getOrElse { failure ->
                    if (failure is McpOAuthException) {
                        AndroidAgentLogger.warn(
                            "MCP OAuth token unavailable for run: serverId=${configured.id} code=${failure.code}",
                        )
                    }
                    null
                }
                val needsRefresh = configured.lastProtocolVersion == null ||
                    configured.lastProtocolVersion == McpProtocolMode.LATEST &&
                    (configured.toolsExpireAt == null || configured.toolsExpireAt <= now)
                val canAttemptRefresh = configured.authorizationType != McpAuthorizationType.OAUTH ||
                    !bearerToken.isNullOrBlank()
                val server = if (needsRefresh && canAttemptRefresh) {
                    runCatching {
                        McpServerManager.discover(
                            server = configured,
                            bearerToken = bearerToken,
                            onUnauthorizedRefresh = { rejected ->
                                McpOAuthManager.refreshOnUnauthorized(configured, rejected)
                            },
                        ).also {
                            McpServerRepository.update(it)
                        }
                    }.getOrNull()
                        ?: if (configured.tools.isNotEmpty()) configured else return@forEach
                } else {
                    configured
                }
                loaded += server to bearerToken
            }
            val snapshot = fromServers(loaded)
            if (snapshot.usesCatalogMode) {
                AndroidAgentLogger.info(
                    "MCP run tools catalog mode: enabled=${snapshot.tools.size} " +
                        "servers=${snapshot.serverSummaries().size} direct_limit=$DIRECT_TOOL_LIMIT",
                )
            }
            if (snapshot.truncated) {
                AndroidAgentLogger.warn(
                    "MCP run tools snapshot truncated at safety limit=$MAX_SNAPSHOT_TOOLS",
                )
            }
            return snapshot
        }

        internal fun fromServers(entries: List<Pair<McpServerSetting, String?>>): McpRunSnapshot {
            val projected = mutableListOf<McpRunTool>()
            var truncated = false
            entries.forEach { (server, bearerToken) ->
                server.activeTools.forEach { tool ->
                    if (projected.size >= MAX_SNAPSHOT_TOOLS) {
                        truncated = true
                        return@forEach
                    }
                    projected += McpRunTool(
                        modelName = modelToolName(server.id, tool.name),
                        server = server,
                        definition = tool,
                        bearerToken = bearerToken,
                    )
                }
            }
            return McpRunSnapshot(projected, truncated = truncated)
        }

        internal fun parseSchemaObject(rawSchema: String): JSONObject =
            runCatching { JSONObject(rawSchema) }.getOrElse { JSONObject().put("type", "object") }

        private fun modelToolName(serverId: String, toolName: String): String {
            val serverPart = serverId.filter(Char::isLetterOrDigit).take(8).ifBlank { "server" }
            val normalized = toolName
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(30)
                .ifBlank { "tool" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$serverId\u0000$toolName".toByteArray())
                .take(4)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            return "mcp_${serverPart}_${normalized}_$digest"
        }
    }
}

internal class McpToolExecutor(
    private val snapshot: McpRunSnapshot,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    private val lifecycleLock = Any()
    private val clients = mutableMapOf<String, McpHttpClient>()
    private var closed = false

    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        if (snapshot.usesCatalogMode) {
            when (toolCall.name) {
                McpCatalogTools.SEARCH_TOOL -> return executeCatalogSearch(toolCall.argumentsJson)
                McpCatalogTools.CALL_TOOL -> return executeCatalogCall(toolCall.argumentsJson)
            }
        }
        val tool = snapshot.resolve(toolCall.name) ?: return failure(
            code = "UNKNOWN_MCP_TOOL",
            message = "MCP tools are not enabled for this run",
        )
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "MCP tool arguments are not a JSON object") }
        return invokeTool(tool, arguments)
    }

    fun contains(toolName: String): Boolean =
        snapshot.resolve(toolName) != null ||
            (snapshot.usesCatalogMode && McpCatalogTools.isMetaTool(toolName))

    override fun close() {
        val closing = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            clients.values.toList().also { clients.clear() }
        }
        closing.forEach { runCatching { it.close() } }
    }

    private fun executeCatalogSearch(argumentsJson: String): AgentModelClient.ToolResult {
        if (synchronized(lifecycleLock) { closed }) {
            return failure("MCP_EXECUTOR_CLOSED", "The MCP tool executor is closed")
        }
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "Search arguments are not a JSON object") }
        return AgentModelClient.ToolResult(content = McpCatalogTools.search(snapshot, args).toString())
    }

    private fun executeCatalogCall(argumentsJson: String): AgentModelClient.ToolResult {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "Call arguments are not a JSON object") }
        val targetName = args.optString("tool").trim()
        if (targetName.isEmpty()) {
            return failure("INVALID_ARGUMENT", "Missing required argument tool. Look it up first with ${McpCatalogTools.SEARCH_TOOL}.")
        }
        val serverFilter = args.optString("server").trim().takeIf(String::isNotEmpty)
        val toolArguments = when (val raw = args.opt("arguments")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> raw
            else -> return failure("INVALID_ARGUMENT", "Argument arguments must be a JSON object")
        }
        return when (val resolution = McpCatalogTools.resolveTarget(snapshot, targetName, serverFilter)) {
            is McpCatalogTools.Resolution.Matched -> invokeTool(resolution.tool, toolArguments)
            is McpCatalogTools.Resolution.Ambiguous -> AgentModelClient.ToolResult(
                content = McpCatalogTools.ambiguousPayload(resolution.candidates).toString(),
            )
            McpCatalogTools.Resolution.NotFound -> failure(
                code = "UNKNOWN_MCP_TOOL",
                message = "No enabled MCP tool found. Call ${McpCatalogTools.SEARCH_TOOL} first to confirm the name.",
            )
        }
    }

    private fun invokeTool(tool: McpRunTool, arguments: JSONObject): AgentModelClient.ToolResult {
        if (tool.server.authorizationType == McpAuthorizationType.OAUTH && tool.bearerToken.isNullOrBlank()) {
            return failure(
                code = "MCP_OAUTH_REAUTH_REQUIRED",
                message = "OAuth for MCP server \"${tool.server.name}\" is invalid or incomplete. Reauthorize it in Settings → MCP servers.",
            )
        }
        return runCatching {
            val client = synchronized(lifecycleLock) {
                if (closed) return failure("MCP_EXECUTOR_CLOSED", "The MCP tool executor is closed")
                clients[tool.server.id] ?: McpHttpClient(
                    server = tool.server,
                    bearerToken = tool.bearerToken,
                    onUnauthorizedRefresh = if (tool.server.authorizationType == McpAuthorizationType.OAUTH) {
                        { rejected -> McpOAuthManager.refreshOnUnauthorized(tool.server, rejected) }
                    } else {
                        null
                    },
                ).also { clients[tool.server.id] = it }
            }
            adaptResult(tool, client.callTool(tool.definition, arguments))
        }.getOrElse { failure ->
            when {
                failure is McpOAuthException && failure.requiresReauthorization -> failure(
                    code = "MCP_OAUTH_REAUTH_REQUIRED",
                    message = "OAuth for MCP server \"${tool.server.name}\" has expired. Reauthorize it in Settings → MCP servers.",
                )
                failure is McpHttpStatusException && isOAuthAuthFailure(tool.server, failure) -> failure(
                    code = "MCP_OAUTH_REAUTH_REQUIRED",
                    message = "MCP server \"${tool.server.name}\" needs OAuth authorization again. Reauthorize it in Settings → MCP servers.",
                )
                else -> failure("MCP_CALL_FAILED", "MCP tool call failed")
            }
        }
    }

    private fun isOAuthAuthFailure(server: McpServerSetting, failure: McpHttpStatusException): Boolean {
        if (server.authorizationType != McpAuthorizationType.OAUTH) return false
        if (failure.code == 401) return true
        if (failure.code == 403) {
            val challenge = failure.wwwAuthenticate?.let { McpOAuthClient.parseBearerChallenge(it.lines()) }
            return challenge?.error == "insufficient_scope"
        }
        return false
    }

    private fun adaptResult(tool: McpRunTool, result: JSONObject): AgentModelClient.ToolResult {
        val resultType = result.optString("resultType")
        if (resultType == "input_required") {
            return failure(
                code = "MCP_INPUT_REQUIRED_UNSUPPORTED",
                message = "This version does not support MCP tools requesting extra input during execution",
            )
        }
        if (tool.server.lastProtocolVersion == McpProtocolMode.LATEST && resultType != "complete") {
            return failure(
                code = "MCP_RESULT_TYPE_UNSUPPORTED",
                message = "The MCP tool returned an unsupported result type",
            )
        }
        val content = result.optJSONArray("content") ?: JSONArray()
        val textItems = JSONArray()
        val images = mutableListOf<AgentModelClient.ModelImage>()
        var textBytes = 0
        var imageBytes = 0
        var truncated = false
        var omittedItems = 0
        for (index in 0 until content.length()) {
            val item = content.optJSONObject(index) ?: continue
            when (item.optString("type")) {
                "text" -> {
                    val text = item.optString("text")
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (remaining > 0) {
                        val bounded = text.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < text.length) truncated = true
                    } else if (text.isNotEmpty()) {
                        truncated = true
                    }
                }
                "image" -> {
                    val mimeType = item.optString("mimeType")
                    val data = item.optString("data")
                    if (!mimeType.startsWith("image/") || data.isBlank()) {
                        omittedItems += 1
                        continue
                    }
                    val bytes = runCatching { Base64.decode(data, Base64.DEFAULT).size }.getOrNull()
                    if (bytes == null || bytes <= 0 || imageBytes + bytes > MAX_IMAGE_BYTES) {
                        omittedItems += 1
                        continue
                    }
                    images += AgentModelClient.ModelImage(
                        reference = "data:$mimeType;base64,$data",
                        mimeType = mimeType,
                        bytes = bytes,
                        source = "mcp",
                    )
                    imageBytes += bytes
                }
                "resource" -> {
                    val resource = item.optJSONObject("resource")
                    val resourceText = resource?.optString("text").orEmpty()
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (resourceText.isNotBlank() && remaining > 0) {
                        val bounded = resourceText.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < resourceText.length) truncated = true
                    } else if (resource?.has("blob") == true || resourceText.isNotBlank()) {
                        omittedItems += 1
                    }
                }
                "resource_link" -> {
                    val uri = item.optString("uri")
                    if (uri.isNotBlank()) {
                        val label = item.optString("name").ifBlank { item.optString("title") }
                        val rendered = if (label.isBlank()) uri else "$label: $uri"
                        val remaining = MAX_TEXT_BYTES - textBytes
                        if (remaining > 0) {
                            val bounded = rendered.takeUtf8Bytes(remaining)
                            textItems.put(bounded)
                            textBytes += bounded.toByteArray().size
                            if (bounded.length < rendered.length) truncated = true
                        } else {
                            truncated = true
                        }
                    } else {
                        omittedItems += 1
                    }
                }
                "audio" -> omittedItems += 1
                else -> omittedItems += 1
            }
        }
        val payload = JSONObject()
            .put("ok", !result.optBoolean("isError", false))
            .put("server", tool.server.name)
            .put("tool", tool.definition.name)
            .put("content", textItems)
        result.opt("structuredContent")?.takeUnless { it == JSONObject.NULL }?.let { structured ->
            val encoded = structured.toString()
            if (encoded.toByteArray().size <= MAX_STRUCTURED_BYTES) {
                payload.put("structured_content", structured)
            } else {
                truncated = true
            }
        }
        if (truncated) payload.put("truncated", true)
        if (omittedItems > 0) payload.put("omitted_items", omittedItems)
        if (result.optBoolean("isError", false)) payload.put("code", "MCP_TOOL_ERROR")
        return AgentModelClient.ToolResult(
            content = payload.toString(),
            images = images,
        )
    }

    private fun failure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    private companion object {
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_STRUCTURED_BYTES = 64 * 1024
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    }
}

internal fun String.takeUtf8Bytes(maxBytes: Int): String {
    if (toByteArray().size <= maxBytes) return this
    var low = 0
    var high = length
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
    }
    return substring(0, low)
}

internal class RoutingToolExecutor(
    private val local: AgentModelClient.ToolExecutor,
    private val mcp: McpToolExecutor,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult =
        if (mcp.contains(toolCall.name)) mcp.execute(toolCall) else local.execute(toolCall)

    override fun close() {
        runCatching { mcp.close() }
        (local as? AutoCloseable)?.let { runCatching { it.close() } }
    }
}
