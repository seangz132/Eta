package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 声明给主 Agent 的同构 `subagent` 委派工具 Schema。
 *
 * 不预设硬编码职业角色，通过 `readonly` 与 `fork` 两个正交原语控制副作用边界与上下文继承，
 * 使主会话与子分身共享一致的系统提示与工具前缀缓存。
 */
internal object AgentSubagentToolCatalog {
    const val TOOL_NAME = "subagent"
    /** 保留历史工具名常量仅用于旧会话日志摘要兼容渲染，不再向模型发布该工具。 */
    const val LEGACY_PROFILE_TOOL_NAME = "subagent_profile"

    val names = setOf(TOOL_NAME)

    fun appendSchemas(tools: JSONArray) {
        tools.put(schema())
    }

    fun schema(): JSONObject {
        val description = "Dispatch an independent subagent to run a focused subtask and return a summarized result, keeping lengthy intermediate tool output out of the parent context. " +
            "Independent subtasks can be called in parallel in the same turn. readonly=true enables a read-only sandbox, suitable for multi-source search and evidence gathering; " +
            "fork=true inherits completed turns of the current conversation and reuses the prefix cache; fork=false starts with a clean context."
        val properties = JSONObject()
            .put(
                "description",
                JSONObject()
                    .put("type", "string")
                    .put("minLength", 1)
                    .put("maxLength", 120)
                    .put("description", "Short task title shown on the timeline (3–8 words, in the user's language)."),
            )
            .put(
                "name",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 32)
                    .put(
                        "description",
                        "Optional semantic short name, unique in the current conversation: 1–32 lowercase letters, digits, or hyphens, starting with a lowercase letter (for example \"crash-log\" or \"ui-fixer\"); cannot be \"lead\". If omitted, defaults to \"agent-1\", \"agent-2\".",
                    ),
            )
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("minLength", 1)
                    .put("maxLength", 24_000)
                    .put("description", "Task instructions for the subagent: when fork=false, state the goal, paths, scope, and acceptance criteria; when fork=true or using resume, write only incremental instructions."),
            )
            .put(
                "readonly",
                JSONObject()
                    .put("type", "boolean")
                    .put(
                        "description",
                        "Optional (default false). Set true to enable an executor-level read-only sandbox that blocks file writes, terminal execution, device changes, and screen gestures; suitable for research and evidence gathering.",
                    ),
            )
            .put(
                "fork",
                JSONObject()
                    .put("type", "boolean")
                    .put(
                        "description",
                        "Optional (default false). When true, inherit all completed turns of the current conversation up to this turn and reuse the cache; cannot be used together with resume.",
                    ),
            )
            .put(
                "resume",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 64)
                    .put(
                        "description",
                        "Optional. Pass a subagent_id previously returned in the current conversation (for example \"crash-log\" or \"agent-1\") to continue that context.",
                    ),
            )
        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("required", JSONArray(listOf("description", "prompt")))
            .put("additionalProperties", false)
        return AgentToolSchema.function(
            name = TOOL_NAME,
            description = description,
            parameters = parameters,
        )
    }
}
