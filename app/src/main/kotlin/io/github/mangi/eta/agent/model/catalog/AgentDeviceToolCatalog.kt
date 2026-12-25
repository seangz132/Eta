package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.ToolRiskGroup
import io.github.mangi.eta.agent.tool.device.SystemStateControls
import org.json.JSONArray
import org.json.JSONObject

/** 常用设备能力的结构化 schema；按风险组决定是否向模型公开。 */
internal object AgentDeviceToolCatalog {
    fun appendTo(
        tools: JSONArray,
        directTools: Boolean,
        sensitiveReadTools: Boolean,
        sensitiveActionTools: Boolean,
    ) {
        appendConsolidatedTools(
            tools = tools,
            directTools = directTools,
            sensitiveReadTools = sensitiveReadTools,
            sensitiveActionTools = sensitiveActionTools,
        )
        if (sensitiveReadTools) {
            AgentPersonalSearchToolCatalog.appendTo(tools)
        }
    }

    private fun appendConsolidatedTools(
        tools: JSONArray,
        directTools: Boolean,
        sensitiveReadTools: Boolean,
        sensitiveActionTools: Boolean,
    ) {
        fun isRiskAllowed(group: ToolRiskGroup): Boolean = when (group) {
            ToolRiskGroup.DIRECT -> directTools
            ToolRiskGroup.SENSITIVE_READ -> sensitiveReadTools
            ToolRiskGroup.SENSITIVE_ACTION -> sensitiveActionTools
        }
        listOf(
            deviceInfoSchema(),
            deviceControlSchema(),
            calendarSchema(),
            alarmSchema(),
            noteSchema(),
            personalSearchSchema(),
            personalActivitySchema(),
            readCredentialsSchema(),
        ).forEach { schema ->
            AgentConsolidatedTools.filterTool(schema) { member ->
                isRiskAllowed(member.riskGroup)
            }?.let(tools::put)
        }
    }

    private fun deviceInfoSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.DEVICE_INFO.name,
        description = "Read device status, network, app details, hardware toggles, display/sound, process rankings, system settings, or system logs. " +
            "Choose the query with target and pass only the matching parameters: app takes package_name; switch takes switch_target; " +
            "setting takes namespace+key; top_memory/top_storage may take limit; logcat may take filter and sampling parameters.",
        properties = properties(
            "target" to enumString(
                "Query item: status battery/memory/storage/system; network connectivity and current Wi-Fi (password not included); app specified app version/permissions; " +
                    "flashlight flashlight; display brightness/rotation/screen timeout; sound volume/ringer/Do Not Disturb; switch system toggle; " +
                    "hotspot personal hotspot; top_memory memory ranking; top_storage storage ranking; setting read Android Settings; logcat read system logs.",
                *AgentConsolidatedTools.DEVICE_INFO.selectors.toTypedArray(),
            ),
            "package_name" to string("Exact Android package name when target=app", 255),
            "permission_offset" to integer("Starting index of the requested permission list when target=app; default 0", 0, Int.MAX_VALUE),
            "permission_limit" to integer("Maximum number of permissions to return when target=app; default 100", 1, 200),
            "switch_target" to JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(SystemStateControls.targets))
                .put("description", "System toggle to query when target=switch"),
            "limit" to integer("Maximum number of results when target=top_memory/top_storage; default 10", 1, 30),
            "namespace" to enumString("Settings namespace when target=setting", "system", "secure", "global"),
            "key" to string("Exact settings key when target=setting", 200),
            "user_id" to userId(),
            "query" to string("Optional filter text when target=logcat", 200),
            "max_lines" to integer("Maximum matching lines to return when target=logcat; default 200. There is also a total character cap", 1, 500),
            "scan_lines" to integer("Maximum recent log lines to collect when target=logcat; default 2000", 1, 10_000),
            "pid" to integer("When target=logcat, collect only this process PID", 1, Int.MAX_VALUE),
            "tag" to string("Exact log tag when target=logcat", 100)
                .put("pattern", "^[A-Za-z0-9_.-]{1,100}$"),
            "level" to enumString("Minimum log level when target=logcat; default V", "V", "D", "I", "W", "E", "F"),
            "buffer" to enumString("Log buffer when target=logcat; default default", "main", "system", "crash", "events", "radio", "all", "default"),
            "since" to string("Start time when target=logcat, ISO 8601 with timezone", 64),
        ),
        "target",
    )

    private fun deviceControlSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.DEVICE_CONTROL.name,
        description = "Directly control device volume, media, flashlight, brightness, screen timeout, ringer, Do Not Disturb, hotspot, system toggles, system settings, or app state (stop/freeze/unfreeze) without the GUI. " +
            "Most changes are verified by readback. If verified=false or unconfirmed is returned, check status first and do not replay immediately.",
        properties = properties(
            "action" to enumString(
                "Control action: volume volume(stream+percent); media media(media_action); flashlight flashlight(enabled); " +
                    "brightness brightness(percent); screen_timeout screen-off seconds(seconds); sound_mode ringer(mode); " +
                    "dnd Do Not Disturb(mode); hotspot personal hotspot(enabled); switch system toggle(target+enabled); " +
                    "setting change Android Settings(namespace+key+value); app_state stop/freeze/unfreeze an app(package_name+app_action).",
                *AgentConsolidatedTools.DEVICE_CONTROL.selectors.toTypedArray(),
            ),
            "stream" to enumString("Volume stream when action=volume", "media", "alarm", "ring", "notification", "voice_call", "system"),
            "percent" to integer("Percentage from 0 to 100 when action=volume/brightness", 0, 100),
            "media_action" to enumString("Media action when action=media", "play", "pause", "play_pause", "next", "previous", "stop"),
            "enabled" to boolean("When action=flashlight/hotspot/switch, true turns on and false turns off"),
            "seconds" to integer("Auto screen-off seconds when action=screen_timeout", 15, 1800),
            "mode" to string("action=sound_mode uses normal/silent/vibrate; action=dnd uses off/priority/alarms/silent", 32),
            "target" to JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(SystemStateControls.targets))
                .put("description", "System toggle target when action=switch"),
            "namespace" to enumString("Settings namespace when action=setting", "system", "secure", "global"),
            "key" to string("Exact settings key when action=setting", 200),
            "value" to string("New value when action=setting", 2_000),
            "package_name" to string("Exact Android package name when action=app_state", 255),
            "app_action" to enumString("App state action when action=app_state", "force_stop", "freeze", "unfreeze"),
            "user_id" to userId(),
        ),
        "action",
    )

    private fun calendarSchema(): JSONObject {
        val batchItemSchema = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                properties(
                    "title" to string("Event title", 200),
                    "start_time" to string("ISO 8601 start time with offset", 64),
                    "end_time" to string("ISO 8601 end time with offset", 64),
                    "timezone" to string("IANA timezone, for example Asia/Shanghai", 80),
                    "all_day" to boolean("Whether this is an all-day event"),
                    "location" to string("Location", 500),
                    "description" to string("Description", 8_000),
                    "reminder_minutes" to JSONObject()
                        .put("type", "array")
                        .put("items", integer("Minutes before the event to remind", 0, 40_320))
                        .put("maxItems", 5)
                        .put("description", "List of reminder lead times in minutes"),
                ),
            )
            .put("required", JSONArray(listOf("title", "start_time", "end_time")))
            .put("additionalProperties", false)
        return strictFunction(
            name = AgentConsolidatedTools.CALENDAR.name,
            description = "Manage the live on-device calendar directly without the GUI. Create/update/delete must use real calendar_id/event_id values returned by the live API, " +
                "never a historical index ref. If the result is unconfirmed or times out, query first and do not create again.",
            properties = properties(
                "action" to enumString(
                    "Action: list_calendars lists writable calendars; search finds events (the time window must pass both start_time/end_time, at most 366 days); " +
                        "read reads details by event_id; create creates one event (all-day events use UTC midnight and an exclusive ending midnight); " +
                        "batch_create creates a batch (at most 30); update modifies one event (changing time requires both start and end times; recurring events are not modified); " +
                        "delete deletes (recurring events must pass scope=series).",
                    *AgentConsolidatedTools.CALENDAR.selectors.toTypedArray(),
                ),
                "calendar_id" to string("Writable calendar ID for create/batch_create; may be omitted if there is only one calendar", 19),
                "event_id" to string("Original event ID for read/update/delete", 36),
                "title" to string("Event title for create (required)/update", 200),
                "start_time" to string("ISO 8601 start time with offset (search window or create/update)", 64),
                "end_time" to string("ISO 8601 end time with offset (search window or create/update)", 64),
                "timezone" to string("IANA timezone, for example Asia/Shanghai", 80),
                "all_day" to boolean("Whether this is an all-day event"),
                "location" to string("Location", 500),
                "description" to string("Description", 8_000),
                "reminder_minutes" to JSONObject()
                    .put("type", "array")
                    .put("items", integer("Minutes before the event to remind", 0, 40_320))
                    .put("maxItems", 5)
                    .put("description", "Reminder lead times in minutes for create/update"),
                "events" to JSONObject()
                    .put("type", "array")
                    .put("minItems", 1)
                    .put("maxItems", 30)
                    .put("items", batchItemSchema)
                    .put("description", "Event list for batch_create (at most 30)"),
                "scope" to enumString("Delete scope for delete; recurring events must use series", "event", "series"),
                "query" to string("Optional keyword for search", 200),
                "limit" to integer("Maximum number of search results", 1, 30),
                "offset" to integer("Search pagination start", 0, 10_000),
                "sort" to enumString("Search sort order", "newest", "oldest"),
            ),
            "action",
        )
    }

    private fun alarmSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.ALARM.name,
        description = "Manage clock alarms and timers directly without the GUI. When relative time is involved, call get_current_context first to convert to local time. " +
            "Update/toggle/delete must first obtain an exact alarm_id via list_alarms; do not match by a fuzzy time. If the system does not accept a direct create, it may only open the clock page.",
        properties = properties(
            "action" to enumString(
                "Action: list_alarms lists alarms; list_timers lists running or paused timers; " +
                    "create_alarm creates an alarm (hour+minute); create_timer creates a timer (duration_seconds); " +
                    "update_time changes time (alarm_id+hour+minute); set_enabled toggles (alarm_id+enabled); delete deletes (alarm_id).",
                *AgentConsolidatedTools.ALARM.selectors.toTypedArray(),
            ),
            "alarm_id" to string("Original alarm ID for update_time/set_enabled/delete", 36),
            "hour" to integer("Local hour 0–23 (required for create_alarm/update_time; optional filter for list_alarms)", 0, 23),
            "minute" to integer("Minute 0–59 (required for create_alarm/update_time; optional filter for list_alarms)", 0, 59),
            "label" to string("Label for create_alarm/create_timer, at most 100 characters", 100),
            "repeat_days" to stringArray(
                "Repeat weekdays for create_alarm; omit to fire only the next occurrence",
                "mon", "tue", "wed", "thu", "fri", "sat", "sun",
            ),
            "vibrate" to boolean("Whether create_alarm should vibrate; default true"),
            "duration_seconds" to integer("Timer duration in seconds for create_timer, 1 to 86400", 1, 86_400),
            "enabled" to boolean("Target enabled state for set_enabled"),
            "enabled_only" to boolean("Whether list_alarms should return only enabled alarms; default true"),
            "query" to string("Optional label keyword for list_alarms", 200),
            "offset" to integer("Pagination start for list_alarms", 0, 10_000),
            "limit" to integer("Maximum results for list_alarms/list_timers; default 20", 1, 50),
        ),
        "action",
    )

    private fun noteSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.NOTE.name,
        description = "Manage ColorOS system notes. search prefers the original source and falls back to the historical index when unreadable (pass current_only=true when the latest state is required). " +
            "read/delete must use the original note_id UUID, never a historical index ref. If create is unconfirmed, do not create again. delete moves the note to the trash.",
        properties = properties(
            "action" to enumString(
                "Action: search finds notes; read reads content by note_id; create creates a note (content); delete moves a note to the trash by note_id.",
                *AgentConsolidatedTools.NOTE.selectors.toTypedArray(),
            ),
            "note_id" to string("Original note UUID for read/delete", 36),
            "title" to string("Optional title for create", 200),
            "content" to string("Note body for create", 20_000),
            "query" to string("Optional keyword for search", 200),
            "start_time" to string("Inclusive start time for search, ISO 8601 with offset", 64),
            "end_time" to string("Exclusive end time for search, ISO 8601 with offset", 64),
            "limit" to integer("Maximum number of search results", 1, 30),
            "offset" to integer("Search pagination start", 0, 10_000),
            "sort" to enumString("Search sort order", "newest", "oldest"),
            "current_only" to boolean("For search, use only the current original note source and do not fall back to the historical index"),
        ),
        "action",
    )

    private fun personalSearchSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.PERSONAL_SEARCH.name,
        description = "Search multi-source personal data on the phone (choose the source with source). Notifications: notification_history searches all notification history from the last 7 days " +
            "(including dismissed items; prefer this for recent messages); active_notifications searches only notifications currently remaining in the status bar. " +
            "Historical index sources return a ref that can be passed to read_personal_item for details. This does not read the Agent MEMORY.md (use memory_get); use calendar/note for events and notes.",
        properties = properties(
            "source" to enumString(
                "Data source: notification_history last-7-day notification history; active_notifications current status-bar notifications; messages SMS; contacts contacts; " +
                    "call_history calls; media gallery images (match=content searches historical image meaning and does not read the image itself); audio audio; recordings media-library recordings; " +
                    "files shared files (match=content searches the content index); downloads downloads; clipboard_history clipboard; " +
                    "qq_chat_images/wechat_chat_images chat image caches; coloros_recordings/recording_summaries ColorOS recordings and transcript summaries; " +
                    "system_memories Xiaobu memories; saved_places saved places; personal_orders orders (food delivery/parcels/tickets); " +
                    "bills bills; todos/calendar_todos to-dos; memory_collections memory collections; daily_events life events; flights/hotels/trains itinerary bookings.",
                *AgentConsolidatedTools.PERSONAL_SEARCH.selectors.toTypedArray(),
            ),
            "query" to string("Optional keyword", 200),
            "package_name" to string("Optional exact package-name filter for notification_history/active_notifications", 255),
            "max_age_hours" to integer("Lookback hours for notification_history; default 24", 1, 168),
            "start_time" to string("Inclusive start time, ISO 8601 with offset (for sources that support time filters)", 64),
            "end_time" to string("Exclusive end time, ISO 8601 with offset", 64),
            "limit" to integer("Maximum number of results", 1, 50),
            "offset" to integer("Pagination start (for index sources that support paging)", 0, 10_000),
            "sort" to enumString("Sort order (for index sources that support sorting)", "newest", "oldest"),
            "match" to enumString("For media/files, name searches the current filename and content searches the historical content index", "name", "content"),
        ),
        "source",
    )

    private fun personalActivitySchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.PERSONAL_ACTIVITY.name,
        description = "Read phone personal activity stats, health summaries, recent location, or current device environment state.",
        properties = properties(
            "kind" to enumString(
                "Type: app_usage summarizes app usage by foreground duration; recent_apps recently opened apps in time order; " +
                    "health steps/sleep/exercise/heart rate/weight/blood oxygen summary; location the system's existing recent location (does not wake GPS); " +
                    "environment lock screen/Do Not Disturb/ringer/audio output and external displays.",
                *AgentConsolidatedTools.PERSONAL_ACTIVITY.selectors.toTypedArray(),
            ),
            "max_age_hours" to integer("Lookback hours for app_usage/recent_apps; default 24", 1, 168),
            "package_name" to string("Optional exact package-name filter for recent_apps", 255),
            "days" to integer("Number of recent days for the health summary; default 7", 1, 30),
            "limit" to integer("Maximum results for app_usage/recent_apps; default 20", 1, 50),
        ),
        "kind",
    )

    private fun readCredentialsSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.READ_CREDENTIALS.name,
        description = "Read sensitive device credentials: a 4–8 digit verification code from recent SMS (full message body not included), or Wi-Fi names and passwords saved on the phone.",
        properties = properties(
            "kind" to enumString(
                "Type: sms_code extracts a verification code from recent SMS; wifi reads saved Wi-Fi passwords.",
                *AgentConsolidatedTools.READ_CREDENTIALS.selectors.toTypedArray(),
            ),
            "max_age_minutes" to integer("How many minutes of SMS to check when kind=sms_code; default 10", 1, 1_440),
            "ssid" to string("Optional exact Wi-Fi name when kind=wifi", 128),
            "limit" to integer("Maximum results when kind=wifi; default 20", 1, 50),
        ),
        "kind",
    )

    private fun strictFunction(
        name: String,
        description: String,
        properties: JSONObject,
        vararg required: String,
    ): JSONObject =
        AgentToolSchema.function(
            name = name,
            description = description,
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(required.toList()))
                .put("additionalProperties", false),
        )

    private fun properties(vararg entries: Pair<String, JSONObject>): JSONObject =
        JSONObject().also { target -> entries.forEach { (name, schema) -> target.put(name, schema) } }

    private fun string(description: String, maxLength: Int? = null): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("description", description)
            .also { schema -> maxLength?.let { schema.put("maxLength", it) } }

    private fun boolean(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    private fun userId(): JSONObject =
        integer("Android user ID; defaults to the user Eta belongs to. Other users or work profiles return USER_SCOPE_UNSUPPORTED", 0, Int.MAX_VALUE)

    private fun integer(description: String, minimum: Int, maximum: Int): JSONObject =
        JSONObject()
            .put("type", "integer")
            .put("minimum", minimum)
            .put("maximum", maximum)
            .put("description", description)

    private fun enumString(description: String, vararg values: String): JSONObject =
        string(description).put("enum", JSONArray(values.toList()))

    private fun stringArray(description: String, vararg values: String): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("items", enumString(description, *values))
            .put("uniqueItems", true)
            .put("maxItems", 7)
            .put("description", description)
}
