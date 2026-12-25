package io.github.mangi.eta.agent.imagegen

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * AI 生图与图像编辑统一工具 Schema。
 *
 * 仅在用户在「设置 → AI 生图」启用后注入模型工具列表，避免未配置时占用上下文 Token。
 */
internal object ImageGenToolCatalog {
    const val TOOL_NAME = "generate_image"

    val names: Set<String> = setOf(TOOL_NAME)

    fun appendTo(target: JSONArray) {
        val properties = JSONObject()
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put(
                        "description",
                        "Detailed image generation or editing prompt describing the subject, composition, style, lighting, mood, and any text that must be rendered precisely in the image.",
                    ),
            )
            .put(
                "aspect_ratio",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("auto", "1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3")))
                    .put("description", "Image aspect ratio; pass auto when unspecified so the user's default setting is used."),
            )
            .put(
                "resolution",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("1K", "2K", "4K", "8K")))
                    .put("description", "Optional resolution tier; omit unless high resolution is explicitly requested so the user's default configuration is used."),
            )
            .put(
                "count",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 4)
                    .put("description", "Number of images to generate; default 1, maximum 4."),
            )
            .put(
                "reference_images",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string"))
                    .put(
                        "description",
                        "Optional list of images for image-to-image, local editing, or style reference. May pass \"latest_user_image\" (the user's most recently sent image), \"latest_generated_image\" (the most recently generated image in this conversation), a generated image ID (img_...), or an absolute local image path.",
                    ),
            )
        target.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "Use the user's configured AI image model to generate a new image from a prompt, or to edit an image or transfer style based on reference images. Generated images are shown directly in the chat UI; do not invent image links in the reply.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(listOf("prompt"))),
            ),
        )
    }
}
