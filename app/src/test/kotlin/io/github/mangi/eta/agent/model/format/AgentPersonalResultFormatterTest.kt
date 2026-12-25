package io.github.mangi.eta.agent.model.format

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AgentPersonalResultFormatterTest {
    @Test
    fun memoryGetPresentsNaturalQueryOrReadStatusWithoutRawLineOrByteNumbers() {
        val querySuccess = summarize("memory_get", """{"matched_lines":3,"line_count":500,"bytes":15000}""")
        assertEquals("Found 3 related memories", querySuccess)
        assertFalse(querySuccess!!.contains("lines"))
        assertFalse(querySuccess.contains("bytes"))

        val queryEmpty = summarize("memory_get", """{"matched_lines":0,"line_count":500,"bytes":15000}""")
        assertEquals("No related memories found", queryEmpty)

        val fullRead = summarize("memory_get", """{"line_count":200,"bytes":8000}""")
        assertEquals("Memory read", fullRead)
        assertFalse(fullRead!!.contains("lines"))
        assertFalse(fullRead.contains("bytes"))

        val partialRead = summarize("memory_get", """{"has_more":true,"line_count":200,"bytes":8000}""")
        assertEquals("Read first part of memory", partialRead)

        val charQuery = summarize("character_memory_get", """{"matched_lines":2}""")
        assertEquals("Found 2 related story entries", charQuery)
        val charEmpty = summarize("character_memory_get", """{"matched_lines":0}""")
        assertEquals("No related story memories found", charEmpty)
        val charRead = summarize("character_memory_get", """{}""")
        assertEquals("Story memory read", charRead)
    }

    @Test
    fun memoryWritePresentsActionConclusionWithoutByteOrLineCounts() {
        assertEquals("Memory saved", summarize("memory_write", """{"mode":"append","bytes":5000,"line_count":120}"""))
        assertEquals("Memory updated", summarize("memory_write", """{"mode":"replace_range","bytes":5000,"line_count":120}"""))
        assertEquals("Memory cleared", summarize("memory_write", """{"mode":"clear"}"""))

        assertEquals("Story memory saved", summarize("character_memory_write", """{"mode":"append"}"""))
        assertEquals("Story memory updated", summarize("character_memory_write", """{"mode":"replace_range"}"""))
        assertEquals("Story memory cleared", summarize("character_memory_write", """{"mode":"clear"}"""))
    }

    @Test
    fun memoryArgumentsAreCleanAndConcise() {
        assertEquals("Append memory", AgentPersonalResultFormatter.summarizeArguments("memory_write", """{"mode":"append","content":"abc"}"""))
        assertEquals("Update memory", AgentPersonalResultFormatter.summarizeArguments("memory_write", """{"mode":"replace_range","content":"abc"}"""))
        assertEquals("Clear memory", AgentPersonalResultFormatter.summarizeArguments("memory_write", """{"mode":"clear"}"""))
        assertEquals("Search memory", AgentPersonalResultFormatter.summarizeArguments("memory_get", """{"query":"coffee preference"}"""))
        assertEquals("Read memory", AgentPersonalResultFormatter.summarizeArguments("memory_get", """{}"""))

        assertEquals("Append story memory", AgentPersonalResultFormatter.summarizeArguments("character_memory_write", """{"mode":"append"}"""))
        assertEquals("Search story memory", AgentPersonalResultFormatter.summarizeArguments("character_memory_get", """{"query":"origin"}"""))
    }

    @Test
    fun personalSearchesPresentHumanReadableUnitsAndEmptyStates() {
        val cases = listOf(
            Triple("search_system_memories", "Found 3 system memories", "No related system memories found"),
            Triple("search_notes", "Found 3 notes", "No related notes found"),
            Triple("search_calendar_events", "Found 3 calendar events", "No related calendar events found"),
            Triple("search_contacts", "Found 3 contacts", "No matching contacts found"),
            Triple("search_messages", "Found 3 SMS messages", "No related messages found"),
            Triple("search_call_history", "Found 3 call logs", "No call records found"),
            Triple("search_saved_places", "Found 3 places", "No related places found"),
            Triple("search_personal_orders", "Found 3 orders", "No related orders found"),
            Triple("search_bills", "Found 3 bills", "No bill records found"),
            Triple("search_todos", "Found 3 todos", "No to-dos found"),
            Triple("search_flights", "Found 3 flights", "No flight itineraries found"),
            Triple("search_hotels", "Found 3 hotel bookings", "No booking records found"),
            Triple("search_trains", "Found 3 trains", "No train itineraries found"),
            Triple("search_daily_events", "Found 3 life events", "No life events found"),
            Triple("search_memory_collections", "Found 3 memory collections", "No memory collections found"),
            Triple("search_recordings", "Found 3 recordings", "No recordings found"),
            Triple("search_recording_summaries", "Found 3 recording summaries", "No recording summaries found"),
            Triple("recent_notifications", "Found 3 notifications", "No notifications found"),
            Triple("search_clipboard_history", "Found 3 clipboard items", "No clipboard entries found"),
            Triple("search_downloads", "Found 3 downloads", "No downloads found"),
            Triple("search_media", "Found 3 media files", "No related media files found"),
            Triple("search_qq_chat_images", "Found 3 chat images", "No chat images found"),
        )

        cases.forEach { (tool, expectedFound, expectedEmpty) ->
            val found = summarize(tool, """{"items":[{},{},{}]}""")
            assertEquals("Tool $tool found summary mismatch", expectedFound, found)
            val empty = summarize(tool, """{"items":[]}""")
            assertEquals("Tool $tool empty summary mismatch", expectedEmpty, empty)
        }
    }

    @Test
    fun personalSearchWithPaginationAndPartialScopePreservesIndicators() {
        val result = summarize("search_messages", """{"items":[{},{}],"has_more":true,"partial":true}""")
        assertEquals("Found 2 SMS messages · More available · Limited scope", result)
    }

    @Test
    fun verificationCodeAndSpecialTools() {
        assertEquals("Verification code read", summarize("read_sms_code", """{"items":[{"code":"123456"}]}"""))
        assertEquals("No recent verification code found", summarize("read_sms_code", """{"items":[]}"""))
        assertEquals("Details read", summarize("read_personal_item", """{"id":"1"}"""))
        assertEquals("Bills summarized", summarize("summarize_bills", """{"total":100}"""))
    }

    private fun summarize(toolName: String, json: String): String? =
        AgentPersonalResultFormatter.summarize(toolName, JSONObject(json).also {
            if (!it.has("ok")) it.put("ok", true)
        })
}
