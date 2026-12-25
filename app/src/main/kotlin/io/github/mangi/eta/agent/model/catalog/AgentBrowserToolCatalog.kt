package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

internal object AgentBrowserToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "browser_use",
                description = "Operate Eta's shared built-in Agent browser; this does not switch to an external browser. The default viewport is desktop (1280×800). Each call performs exactly one action. Typically navigate first, then use snapshot to get a compact interactive semantic tree and short refs (e1/f1:e1) for click/fill/select_option/set_checked, or use get_readable to extract body text. For complex visual UIs, call screenshot(annotate=true) to overlay numbered labels. Use set_viewport_mode(mode=\"mobile\") when you need a phone layout. Use open_uri when a URI must be handed explicitly to an external app.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "The single browser action to perform on this call.")
                                    .put(
                                        "enum",
                                        JSONArray()
                                            .put("navigate")
                                            .put("snapshot")
                                            .put("get_readable")
                                            .put("get_text")
                                            .put("find_elements")
                                            .put("click")
                                            .put("fill")
                                            .put("type")
                                            .put("select_option")
                                            .put("set_checked")
                                            .put("press_key")
                                            .put("scroll")
                                            .put("swipe")
                                            .put("screenshot")
                                            .put("get_page_info")
                                            .put("go_back")
                                            .put("go_forward")
                                            .put("reload")
                                            .put("wait_for")
                                            .put("wait_for_selector")
                                            .put("handle_dialog")
                                            .put("set_viewport_mode"),
                                    ),
                            )
                            .put(
                                "url",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "URL to open for navigate."),
                            )
                            .put(
                                "ref",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Short element reference returned by snapshot (for example e1 or cross-frame f1:e1); prefer this over a CSS selector."),
                            )
                            .put(
                                "snapshot_id",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "snapshot_id paired with ref, used to verify the page has not gone stale."),
                            )
                            .put(
                                "selector",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "CSS selector used by click, fill, type, select_option, set_checked, get_text, find_elements, or wait_for."),
                            )
                            .put(
                                "scope",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("viewport").put("document"))
                                    .put("description", "snapshot scan range: viewport (default; prefer the current viewport) or document."),
                            )
                            .put(
                                "filter_role",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Filter snapshot by semantic role (for example button, link, textbox)."),
                            )
                            .put(
                                "filter_text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Filter snapshot by visible name or text keyword."),
                            )
                            .put(
                                "limit",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Maximum number of snapshot elements to return (default 90, maximum 150)."),
                            )
                            .put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Text to enter for fill/type, text to wait for with wait_for, or prompt reply text for handle_dialog. Sent only to the tool and not shown in the run summary."),
                            )
                            .put(
                                "submit",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "Whether fill or type should submit the containing form after input; default false."),
                            )
                            .put(
                                "append",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "For type, whether to append to the existing value instead of replacing it; default false."),
                            )
                            .put(
                                "click_type",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("single").put("double").put("long"))
                                    .put("description", "click type: single (default), double, or long."),
                            )
                            .put(
                                "safe_visual",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "When clicking by coordinates, whether to first probe the hit point and nearby interactive elements to avoid missing the target; default false."),
                            )
                            .put(
                                "coordinate_x",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Viewport X coordinate for click, fill, or type; used together with coordinate_y."),
                            )
                            .put(
                                "coordinate_y",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Viewport Y coordinate for click, fill, or type; used together with coordinate_x."),
                            )
                            .put(
                                "value",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "select_option by option value."),
                            )
                            .put(
                                "label",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "select_option by visible option label."),
                            )
                            .put(
                                "index",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "select_option by 0-based index."),
                            )
                            .put(
                                "checked",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "Target checked state for set_checked."),
                            )
                            .put(
                                "key",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "press_key key name (for example Enter, Tab, Escape, Backspace, ArrowDown)."),
                            )
                            .put(
                                "amount",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Scroll amount in pixels for scroll."),
                            )
                            .put(
                                "direction",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("up").put("down").put("left").put("right"))
                                    .put("description", "Direction for scroll (up/down) or swipe (up/down/left/right)."),
                            )
                            .put(
                                "start_x",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "swipe start X (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "start_y",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "swipe start Y (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "end_x",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "swipe end X (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "end_y",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "swipe end Y (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "duration_ms",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "swipe duration in milliseconds; default 340."),
                            )
                            .put(
                                "offset",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Starting offset for snapshot, get_readable, or get_text; default 0."),
                            )
                            .put(
                                "max_chars",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Maximum text characters returned by get_readable or get_text."),
                            )
                            .put(
                                "read_image",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "Whether screenshot should attach the image for the model to inspect; default true."),
                            )
                            .put(
                                "annotate",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "Whether screenshot should overlay numbered badges on interactive elements (Set-of-Marks) on a copy of the image; default false."),
                            )
                            .put(
                                "crop_x",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "screenshot crop start X (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "crop_y",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "screenshot crop start Y (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "crop_width",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "screenshot crop width (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "crop_height",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "screenshot crop height (normalized 0..1 or pixels)."),
                            )
                            .put(
                                "role",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Semantic role of the target element wait_for should wait for."),
                            )
                            .put(
                                "name",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Name keyword of the target element wait_for should wait for."),
                            )
                            .put(
                                "url_contains",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Substring wait_for should wait for in the current page URL."),
                            )
                            .put(
                                "state",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("visible").put("hidden").put("enabled").put("present").put("absent"))
                                    .put("description", "Expected condition state for wait_for; default visible."),
                            )
                            .put(
                                "stable_ms",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Debounce milliseconds the wait_for condition must remain true; default 0."),
                            )
                            .put(
                                "accept",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "For handle_dialog, confirm (true) or dismiss (false) the page dialog."),
                            )
                            .put(
                                "mode",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("mobile").put("desktop"))
                                    .put("description", "Target viewport mode for set_viewport_mode: desktop (default) or mobile."),
                            )
                            .put(
                                "timeout_ms",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Timeout in milliseconds for navigate, wait_for, or wait_for_selector."),
                            ),
                    )
                    .put("required", JSONArray().put("action")),
            ),
        )
    }
}
