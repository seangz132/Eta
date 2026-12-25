package io.github.mangi.eta.agent.scheduler

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 定时任务相关的模型工具 Schema。
 *
 * - 常规对话中暴露 [TOOL_MANAGE]（`scheduled_tasks`），支持自然语言创建、查看、开关、修改、删除与立即试跑；
 * - 无人值守定时任务执行期间隐藏创建能力以防递归自繁殖，仅暴露自作用域的 [TOOL_UPDATE_MEMO] 与 [TOOL_REPORT]。
 */
internal object ScheduledTaskToolCatalog {
    const val TOOL_MANAGE = "scheduled_tasks"
    const val TOOL_UPDATE_MEMO = "scheduled_task_update_memo"
    const val TOOL_REPORT = "scheduled_task_report"

    val manageNames = setOf(TOOL_MANAGE)
    val selfRunNames = setOf(TOOL_UPDATE_MEMO, TOOL_REPORT)

    fun appendManageTool(tools: JSONArray) {
        tools.put(manageToolSchema())
    }

    fun appendSelfRunTools(tools: JSONArray) {
        tools.put(updateMemoToolSchema())
        tools.put(reportToolSchema())
    }

    private fun manageToolSchema(): JSONObject {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("list", "create", "update", "delete", "run_now")))
                    .put(
                        "description",
                        "Action type: list lists all scheduled tasks; create creates a new scheduled task; update modifies an existing task or toggles it; delete deletes a task; run_now runs a task once immediately.",
                    ),
            )
            .put(
                "task_id",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 128)
                    .put("description", "Target task ID (required for update / delete / run_now)."),
            )
            .put(
                "name",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 80)
                    .put("description", "Short, clear task name (for example \"Daily evening briefing\" or \"Product restock monitor\")."),
            )
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 8000)
                    .put("description", "Complete self-contained instruction given to background Eta on each trigger; write the goal, data sources, and delivery format as clearly as possible."),
            )
            .put(
                "trigger_kind",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("once", "daily", "weekdays", "weekly", "interval", "cron")))
                    .put("description", "Trigger frequency: once one-shot, daily every day, weekdays weekdays, weekly by weekday, interval fixed interval, cron custom 5-field expression."),
            )
            .put(
                "hour",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 0)
                    .put("maximum", 23)
                    .put("description", "Local hour (0-23), used by daily / weekdays / weekly."),
            )
            .put(
                "minute",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 0)
                    .put("maximum", 59)
                    .put("description", "Local minute (0-59), used by daily / weekdays / weekly."),
            )
            .put(
                "days_of_week",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 7))
                    .put("description", "Repeat weekday list (1=Monday .. 7=Sunday), used by weekly."),
            )
            .put(
                "interval_minutes",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", ScheduledTaskScheduleCalculator.MIN_INTERVAL_MINUTES)
                    .put("maximum", ScheduledTaskScheduleCalculator.MAX_INTERVAL_MINUTES)
                    .put("description", "Fixed interval in minutes (minimum 5 minutes), used by interval."),
            )
            .put(
                "delay_minutes",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 43_200)
                    .put("description", "Relative delay in minutes for a one-shot task (for example 60 means 1 hour later), used by once."),
            )
            .put(
                "trigger_at",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 64)
                    .put("description", "Absolute trigger time for a one-shot task (ISO-8601 or local yyyy-MM-dd HH:mm), used by once."),
            )
            .put(
                "cron",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 80)
                    .put("description", "Standard 5-field Cron expression (minute hour day month weekday, for example '0 9 * * 1-5'), used by cron."),
            )
            .put(
                "delivery_mode",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("always", "on_change", "silent")))
                    .put("description", "Notification mode: always notify after every completion (briefings/reminders); on_change notify only when a change is found (monitoring/inspection); silent archive quietly."),
            )
            .put(
                "show_running_notification",
                JSONObject()
                    .put("type", "boolean")
                    .put("description", "Whether to show a foreground progress notification and status-bar chip while the task is running; default false (silent background run, sending a result notification after completion according to delivery_mode)."),
            )
            .put(
                "session_mode",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("isolated", "dedicated")))
                    .put("description", "Session ownership: isolated archives each run independently without flooding the main chat (default); dedicated files runs into a fixed dedicated conversation channel."),
            )
            .put(
                "enabled",
                JSONObject()
                    .put("type", "boolean")
                    .put("description", "Whether this scheduled task is enabled (create defaults to true; update can pause or resume)."),
            )
            .put(
                "allow_gui",
                JSONObject()
                    .put("type", "boolean")
                    .put("description", "Whether background operation of third-party app UIs (GUI) is allowed; default false so locked-screen runs stay silent and safe."),
            )
            .put(
                "timeout_seconds",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 30)
                    .put("maximum", 1800)
                    .put("description", "Wall-clock timeout in seconds for a single run (default 300)."),
            )

        return AgentToolSchema.function(
            name = TOOL_MANAGE,
            description = "Manage Eta scheduled tasks on this device: list, create, update, toggle, delete, or immediately trial-run a scheduled task. " +
                "Use this tool when the user asks to run work on a schedule, every day, every week, at a fixed interval, a few minutes later, or at a given clock time, or asks to turn work just completed into a scheduled task. " +
                "If the time is unclear before creating, confirm briefly. After creating or updating, tell the user in plain English the schedule, notification mode, and next run time.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(listOf("action"))),
        )
    }

    private fun updateMemoToolSchema(): JSONObject {
        val properties = JSONObject()
            .put(
                "content",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 16_000)
                    .put("description", "Full text to save as this task's latest private memo (for example the last check timestamp, latest item ID, or price baseline; pass an empty string to clear)."),
            )
        return AgentToolSchema.function(
            name = TOOL_UPDATE_MEMO,
            description = "Update the current scheduled task's private memo (Task Memo) to persist this check's cursor, status, or already-reported summary so the next scheduled run can compare and avoid duplicate reminders. Never write secrets or sensitive credentials.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(listOf("content"))),
        )
    }

    private fun reportToolSchema(): JSONObject {
        val properties = JSONObject()
            .put(
                "outcome",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("deliver", "no_change")))
                    .put("description", "deliver means there is a result that should notify the user; no_change means the inspection found nothing worth attention, and the system will stay silent without sending a notification."),
            )
            .put(
                "summary",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 300)
                    .put("description", "A 1- to 2-sentence concise conclusion summary used for the notification preview and run timeline."),
            )
        return AgentToolSchema.function(
            name = TOOL_REPORT,
            description = "Report this run's structured delivery conclusion to the scheduled-task scheduler: in change-only reminder mode, always pass outcome=\"no_change\" to stay silent when nothing changed; when the user should be notified, pass outcome=\"deliver\" and provide a concise notification summary.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(listOf("outcome", "summary"))),
        )
    }
}
