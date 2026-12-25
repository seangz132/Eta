package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

internal object AgentToolSchema {
    fun coordinateSpace(): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("enum", JSONArray().put("normalized").put("screen").put("screenshot"))
            .put(
                "description",
                "Required. normalized (recommended): x and y are 0–999, as a fraction of the full screen; use this when looking at a screenshot, independent of image scaling. " +
                    "screen: real screen pixels; ui_nodes center/bounds use this coordinate space. " +
                    "screenshot: raw pixels of the most recent attached image; use only when you are sure you are looking at the unscaled original.",
            )

    fun function(
        name: String,
        description: String,
        parameters: JSONObject,
    ): JSONObject =
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("parameters", parameters),
            )
}
