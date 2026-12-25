package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

/** 公开网页搜索与静态正文读取不改变共享浏览器会话。 */
internal object AgentWebToolCatalog {
    fun appendTo(tools: JSONArray, includeSearch: Boolean = true) {
        if (includeSearch) tools.put(AgentToolSchema.function(
            name = "web_search",
            description = "Search public web pages and return titles, links, and snippets. Supports site:, -site:, and quoted syntax. Call fetch_url when you need the full text. Report rate limits or verification challenges as they occur.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("query", text("Keywords or question to search for.", 2_000))
                    .put("max_results", integer("Maximum number of results to return; default 5.", 1, 10).put("default", 5)))
                .put("required", JSONArray().put("query"))
                .put("additionalProperties", false),
        ))
        tools.put(AgentToolSchema.function(
            name = "fetch_url",
            description = "Read the static body of an HTTP(S) page (does not execute JS and does not inherit browser login state). On the first call, pass url. For continuation, pass only the returned document_id and next_offset_chars; if the cache has expired, pass url again. Use browser_use when login or dynamic interaction is required.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("url", text("HTTP(S) URL for the first read; mutually exclusive with document_id.", 8_192))
                    .put("document_id", text("Document ID previously returned in this run; mutually exclusive with url. Used to read the same cached body.", 128))
                    .put("offset_chars", integer("Starting character offset in the body; default 0. For continuation, use the previous next_offset_chars.", 0, Int.MAX_VALUE).put("default", 0))
                    .put("max_chars", integer("Maximum body characters for this page; default 12000.", 1_000, 16_000).put("default", 12_000)))
                .put("additionalProperties", false),
        ))
    }

    private fun text(description: String, maxLength: Int): JSONObject =
        JSONObject().put("type", "string").put("minLength", 1).put("maxLength", maxLength)
            .put("description", description)

    private fun integer(description: String, minimum: Int, maximum: Int): JSONObject =
        JSONObject().put("type", "integer").put("minimum", minimum).put("maximum", maximum)
            .put("description", description)
}
