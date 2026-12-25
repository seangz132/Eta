package io.github.mangi.eta.agent.roleplay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

internal object CharacterCardCodec {
    const val MAX_CARD_BYTES = 16 * 1024 * 1024
    private val json = Json { prettyPrint = true }
    private val textFields = listOf(
        "name", "description", "personality", "scenario", "first_mes", "mes_example",
        "creator_notes", "system_prompt", "post_history_instructions", "creator", "character_version",
    )

    fun create(name: String): CharacterCard = decodeJson(JsonObject(mapOf("name" to JsonPrimitive(name))).toString())

    fun decodeBytes(bytes: ByteArray): CharacterCard {
        if (bytes.size > MAX_CARD_BYTES) throw CharacterCardException("CARD_TOO_LARGE", "Character card exceeds the 16 MiB limit")
        val source = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (failure: CharacterCodingException) {
            throw CharacterCardException("CARD_INVALID_UTF8", "Character card must use valid UTF-8 encoding", failure)
        }
        return decodeJson(source)
    }

    fun decodeJson(source: String): CharacterCard {
        if (source.toByteArray(Charsets.UTF_8).size > MAX_CARD_BYTES) throw CharacterCardException("CARD_TOO_LARGE", "Character card exceeds the 16 MiB limit")
        val root = try {
            json.parseToJsonElement(source.removePrefix("\uFEFF")) as? JsonObject
        } catch (failure: IllegalArgumentException) {
            throw CharacterCardException("CARD_INVALID_JSON", "Character card JSON is invalid", failure)
        } ?: throw CharacterCardException("CARD_INVALID_JSON", "Character card must be a JSON object")
        val spec = root.text("spec")
        if (spec.isNotEmpty() && spec !in setOf("chara_card_v2", "chara_card_v3")) {
            throw CharacterCardException("CARD_UNSUPPORTED_SPEC", "Unsupported character card specification")
        }
        val originalData = if (spec.isEmpty()) root else root["data"] as? JsonObject
            ?: throw IllegalArgumentException("Character card is missing the data object")
        require(originalData.text("name").isNotBlank()) { "Character card is missing a name" }
        textFields.forEach { field ->
            val value = originalData[field]
            require(value == null || value is JsonPrimitive && value.isString) { "Character card field $field must be text" }
        }
        listOf("tags", "alternate_greetings", "group_only_greetings").forEach { field ->
            val value = originalData[field]
            require(value == null || value is JsonArray && value.all { it is JsonPrimitive && it.isString }) {
                "Character card field $field must be a text array"
            }
        }
        require(originalData["extensions"] == null || originalData["extensions"] is JsonObject) { "Character extensions format is invalid" }
        require(originalData["character_book"] == null || originalData["character_book"] is JsonObject) { "Character world book format is invalid" }
        (originalData["character_book"] as? JsonObject)?.let(::validateBook)
        if (spec.isNotEmpty()) return CharacterCard(root)
        val data = originalData.toMutableMap().apply {
            textFields.forEach { putIfAbsent(it, JsonPrimitive("")) }
            if (spec.isEmpty() && originalData["creator_notes"] == null) {
                put("creator_notes", JsonPrimitive(originalData.text("creatorcomment")))
            }
            putIfAbsent("alternate_greetings", JsonArray(emptyList()))
            putIfAbsent("tags", JsonArray(emptyList()))
            putIfAbsent("extensions", JsonObject(emptyMap()))
        }
        return CharacterCard(JsonObject(root.toMutableMap().apply {
            put("spec", JsonPrimitive(spec.ifEmpty { "chara_card_v2" }))
            put("spec_version", root["spec_version"] ?: JsonPrimitive(if (spec == "chara_card_v3") "3.0" else "2.0"))
            put("data", JsonObject(data))
        }))
    }

    fun encodeJson(card: CharacterCard): String = json.encodeToString(JsonObject.serializer(), card.raw)

    fun exportView(card: CharacterCard, version: Int): String {
        require(version == 2 || version == 3)
        val fields = card.data.toMutableMap()
        textFields.forEach { fields.putIfAbsent(it, JsonPrimitive("")) }
        fields.putIfAbsent("tags", JsonArray(emptyList()))
        fields.putIfAbsent("alternate_greetings", JsonArray(emptyList()))
        fields.putIfAbsent("extensions", JsonObject(emptyMap()))
        if (version == 3) fields.putIfAbsent("group_only_greetings", JsonArray(emptyList()))
        val root = card.raw.toMutableMap().apply {
            put("spec", JsonPrimitive("chara_card_v$version"))
            put("spec_version", JsonPrimitive("$version.0"))
            put("data", JsonObject(fields))
            // 旧卡可能同时带顶层镜像，导出时保持同名字段一致。
            textFields.forEach { key -> if (containsKey(key)) fields[key]?.let { put(key, it) } }
        }
        return json.encodeToString(JsonObject.serializer(), JsonObject(root))
    }

    private fun validateBook(book: JsonObject) {
        listOf("scan_depth", "token_budget").forEach { field ->
            book[field]?.let { value ->
                require(value is JsonPrimitive && !value.isString && value.intOrNull?.let { it >= 0 } == true) { "World book $field must be a non-negative integer" }
            }
        }
        book["recursive_scanning"]?.let { value ->
            require(value is JsonPrimitive && !value.isString && value.booleanOrNull != null) { "World book recursive scanning setting is invalid" }
        }
        require(book["extensions"] == null || book["extensions"] is JsonObject) { "World book extensions format is invalid" }
        val entries = book["entries"] ?: return
        require(entries is JsonArray) { "World book entries must be an array" }
        entries.forEachIndexed { index, value ->
            require(value is JsonObject) { "World book entry ${index + 1} is not an object" }
            listOf("keys", "secondary_keys").forEach { field ->
                value[field]?.let { keys ->
                    require(keys is JsonArray && keys.all { it is JsonPrimitive && it.isString }) { "World book entry ${index + 1} has an invalid keyword format" }
                }
            }
            value["content"]?.let { require(it is JsonPrimitive && it.isString) { "World book content must be text" } }
            listOf("enabled", "constant", "selective", "case_sensitive", "use_regex").forEach { field ->
                value[field]?.let { flag -> require(flag is JsonPrimitive && !flag.isString && flag.booleanOrNull != null) { "World book entry ${index + 1} has an invalid toggle format" } }
            }
            listOf("insertion_order", "priority").forEach { field ->
                value[field]?.let { number -> require(number is JsonPrimitive && !number.isString && number.doubleOrNull?.isFinite() == true) { "World book entry ${index + 1} has an invalid order or priority" } }
            }
            require(value["extensions"] == null || value["extensions"] is JsonObject) { "World book entry extensions format is invalid" }
        }
    }
}
