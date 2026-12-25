package io.github.mangi.eta.agent.model.catalog

import org.json.JSONObject

/** 只声明当前会话的历史检索，不允许模型指定其他会话身份。 */
internal object AgentConversationToolCatalog {
    const val READ_HISTORY = "conversation_history"

    fun schema(): JSONObject = AgentToolSchema.function(
        name = READ_HISTORY,
        description = "Search or expand the full persistent history of the current conversation, including earlier messages folded away by context compaction. " +
            "When query is provided, search by keyword and return matching snippets with message_index, offset, and total_chars. " +
            "When query is omitted, expand a specified message by message_index and offset, or page through messages in order. Continue with next_message_index and next_offset. " +
            "A continued read stays on the same history snapshot; starting from zero refreshes it. Do not treat a paged snippet as the complete history. Transient images and thinking signatures are not stored in persistent history.",
        parameters = JSONObject().put("type", "object").put("properties", JSONObject()
            .put("query", JSONObject().put("type", "string").put("maxLength", 500))
            .put("message_index", JSONObject().put("type", "integer").put("minimum", 0))
            .put("offset", JSONObject().put("type", "integer").put("minimum", 0))
            .put("max_chars", JSONObject().put("type", "integer").put("minimum", 256).put("maximum", 8000))),
    )
}
