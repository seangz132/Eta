package io.github.mangi.eta.agent.context

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import org.json.JSONArray
import org.json.JSONObject

/** 模型面对领域名称；索引资源与协议仅在这里映射，不成为公开工具参数。 */
internal object PersonalSearchTools {
    data class Search(
        val name: String,
        val source: String,
        @StringRes private val titleRes: Int,
        private val titleFallback: String,
        @StringRes private val descriptionRes: Int,
        private val descriptionFallback: String,
    ) {
        val title: String
            get() = AppStrings.get(titleRes, titleFallback)

        val description: String
            get() = AppStrings.get(descriptionRes, descriptionFallback)
    }

    val searches =
        listOf(
            Search(
                name = "search_bills",
                source = "bills",
                titleRes = R.string.tool_cat_search_bills_title,
                titleFallback = "Search bills",
                descriptionRes = R.string.tool_cat_search_bills_desc,
                descriptionFallback = "Find bill records by merchant, content, and time.",
            ),
            Search(
                name = "search_todos",
                source = "todos",
                titleRes = R.string.tool_cat_search_todos_title,
                titleFallback = "Search todo clues",
                descriptionRes = R.string.tool_cat_search_todos_desc,
                descriptionFallback = "Search todo clues extracted from personal information. Records without a recognized time cannot match a time filter.",
            ),
            Search(
                name = "search_calendar_todos",
                source = "calendar_todos",
                titleRes = R.string.tool_cat_search_calendar_todos_title,
                titleFallback = "Search calendar todos",
                descriptionRes = R.string.tool_cat_search_calendar_todos_desc,
                descriptionFallback = "Search calendar todos and their planned times.",
            ),
            Search(
                name = "search_memory_collections",
                source = "collections",
                titleRes = R.string.tool_cat_search_memory_collections_title,
                titleFallback = "Search memory collections",
                descriptionRes = R.string.tool_cat_search_memory_collections_desc,
                descriptionFallback = "Find saved memory collections. Business time filtering is not supported.",
            ),
            Search(
                name = "search_daily_events",
                source = "events",
                titleRes = R.string.tool_cat_search_daily_events_title,
                titleFallback = "Search life events",
                descriptionRes = R.string.tool_cat_search_daily_events_desc,
                descriptionFallback = "Find life events recorded or inferred by the system. Inferences are not treated as confirmed facts.",
            ),
            Search(
                name = "search_flights",
                source = "flights",
                titleRes = R.string.tool_cat_search_flights_title,
                titleFallback = "Search flight itineraries",
                descriptionRes = R.string.tool_cat_search_flights_desc,
                descriptionFallback = "Search itineraries by flight, airport, and scheduled departure time.",
            ),
            Search(
                name = "search_hotels",
                source = "hotels",
                titleRes = R.string.tool_cat_search_hotels_title,
                titleFallback = "Search hotel bookings",
                descriptionRes = R.string.tool_cat_search_hotels_desc,
                descriptionFallback = "Search bookings by hotel, address, order, and check-in time.",
            ),
            Search(
                name = "search_trains",
                source = "trains",
                titleRes = R.string.tool_cat_search_trains_title,
                titleFallback = "Search train itineraries",
                descriptionRes = R.string.tool_cat_search_trains_desc,
                descriptionFallback = "Search itineraries by train number, station, and departure time.",
            ),
        )
    val names =
        searches.mapTo(linkedSetOf()) { it.name } + setOf("read_personal_item", "summarize_bills")
    val aliases =
        mapOf(
            "search_coloros_notes" to "search_notes",
            "search_coloros_memories" to "search_system_memories",
        )

    fun canonical(name: String): String = aliases[name] ?: name

    fun isIndexedSearch(name: String): Boolean = searches.any { it.name == name }
}

internal class IndexedPersonalSearch(private val service: PersonalContextQueryService) {
    fun execute(name: String, arguments: JSONObject, fallback: Boolean = false): JSONObject? {
        val request = JSONObject(arguments.toString())
        val source =
            when (name) {
                "search_media" ->
                    if (request.optString("match", "name") == "content") "photos" else return null
                "search_files" ->
                    if (request.optString("match", "name") == "content") "files" else return null
                "search_notes" -> if (fallback) "notes" else return null
                "search_system_memories" ->
                    if (hasExtendedFilter(request)) "memories" else return null
                "summarize_bills" -> "bills"
                "read_personal_item" -> {
                    val reference = request.opt("ref") as? String ?: return invalid()
                    val parts = reference.split(':')
                    if (
                        parts.size != 3 ||
                            parts[0] != "eta-index" ||
                            PersonalContextSources.find(parts[1]) == null ||
                            !Regex("[0-9]{1,19}").matches(parts[2]) ||
                            parts[2].toLongOrNull() == null ||
                            request.length() != 1
                    )
                        return invalid()
                    request.remove("ref")
                    request.put("id", parts[2])
                    parts[1]
                }
                else ->
                    PersonalSearchTools.searches.firstOrNull { it.name == name }?.source
                        ?: return null
            }
        request.remove("match")
        request.remove("current_only")
        request
            .put("source", source)
            .put(
                "action",
                when (name) {
                    "read_personal_item" -> "read"
                    "summarize_bills" -> "bill_summary"
                    else -> "search"
                },
            )
        return service.execute(request).put("tool", name).also { result ->
            val items = result.optJSONArray("items") ?: JSONArray()
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                item
                    .optString("id")
                    .takeIf { it.toLongOrNull() != null }
                    ?.let {
                        item.put("ref", "eta-index:$source:$it")
                    }
            }
            result.put("reference_scope", "Index refs are for reading only; changing the original app record requires rechecking the original object ID")
        }
    }

    private fun hasExtendedFilter(args: JSONObject) =
        listOf("start_time", "end_time", "offset", "sort").any(args::has)

    private fun invalid() =
        JSONObject()
            .put("ok", false)
            .put("code", "INVALID_ARGUMENT")
            .put("message", "Provide the complete ref returned by the query result")
}
