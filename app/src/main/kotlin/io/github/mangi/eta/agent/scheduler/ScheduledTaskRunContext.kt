package io.github.mangi.eta.agent.scheduler

import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

/**
 * 定时任务传递给 Runtime 的受控运行上下文（嵌入在 `AgentExternalArchivePayload.adapterPayload` 中）。
 *
 * 保持 `AgentRuntimeWire` 协议完全向后兼容，不新增破坏性顶层字段。
 */
internal data class ScheduledTaskRunContext(
    val taskId: String,
    val taskName: String,
    val runId: String,
    val triggerSource: ScheduledTaskTriggerSource,
    val deliveryMode: ScheduledTaskDeliveryMode,
    val showRunningNotification: Boolean = false,
    val sessionMode: ScheduledTaskSessionMode,
    val capabilities: ScheduledTaskCapabilities,
    val memo: String,
    val scheduledForAt: Long?,
    val startedAt: Long,
) {
    fun toAdapterPayload(): JSONObject = JSONObject()
        .put(KEY_MARKER, true)
        .put(KEY_TASK_ID, taskId)
        .put(KEY_TASK_NAME, taskName)
        .put(KEY_RUN_ID, runId)
        .put(KEY_TRIGGER_SOURCE, triggerSource.wireValue)
        .put(KEY_DELIVERY_MODE, deliveryMode.wireValue)
        .put(KEY_SHOW_RUNNING_NOTIFICATION, showRunningNotification)
        .put(KEY_SESSION_MODE, sessionMode.wireValue)
        .put(KEY_CAP_BROWSER, capabilities.browserTools)
        .put(KEY_CAP_DEVICE_READ, capabilities.deviceReadTools)
        .put(KEY_CAP_DEVICE_ACTION, capabilities.deviceActionTools)
        .put(KEY_CAP_TERMINAL, capabilities.terminalTools)
        .put(KEY_CAP_MCP, capabilities.mcpTools)
        .put(KEY_CAP_GUI, capabilities.guiTools)
        .put(KEY_MEMO, memo.take(ScheduledTask.MAX_MEMO_CHARS))
        .put(KEY_STARTED_AT, startedAt)
        .also { json ->
            scheduledForAt?.let { json.put(KEY_SCHEDULED_FOR_AT, it) }
        }

    /** 构建注入模型系统提示的无人值守运行契约与任务小记事本。 */
    fun buildSystemGuidance(zone: ZoneId = ZoneId.systemDefault()): String {
        val nowText = Instant.ofEpochMilli(startedAt).atZone(zone).format(DATETIME_FORMATTER)
        val triggerDesc = when (triggerSource) {
            ScheduledTaskTriggerSource.SCHEDULE -> "triggered automatically on schedule"
            ScheduledTaskTriggerSource.MANUAL -> "triggered by the user tapping Run now"
            ScheduledTaskTriggerSource.MISFIRE_CATCHUP -> {
                val scheduledText = scheduledForAt?.let {
                    Instant.ofEpochMilli(it).atZone(zone).format(DATETIME_FORMATTER)
                }.orEmpty()
                "delayed catch-up because the device was previously asleep or offline (originally scheduled for $scheduledText)"
            }
        }
        val deliveryDesc = when (deliveryMode) {
            ScheduledTaskDeliveryMode.ALWAYS ->
                "This task notifies after every completion: give a concise, clear final result with the key points first."
            ScheduledTaskDeliveryMode.ON_CHANGE ->
                "This task notifies only when a change is found: if nothing worth the user's attention has changed compared with the last task memo, " +
                    "call scheduled_task_report(outcome=\"no_change\", summary=\"briefly explain that nothing changed\") and end the reply; the system will stay silent and not disturb the user. " +
                    "If there is a material change or something that needs a reminder, update the task memo as needed, then call scheduled_task_report(outcome=\"deliver\", summary=\"1 to 2 sentence notification summary\") and output the full conclusion."
            ScheduledTaskDeliveryMode.SILENT ->
                "This task is silent archive: complete the work and records in the background; the system will not send a regular completion notification."
        }
        return buildString {
            append("[Unattended scheduled task mode]\n")
            append("You are running the user's scheduled task \"").append(taskName).append("\" automatically in the background (trigger: ").append(triggerDesc).append("; current local time: ").append(nowText).append(").\n")
            append("Execution rules:\n")
            append("1. This is an unattended run. Nobody is at the screen to answer follow-up questions. Deliver the final conclusion directly. Do not only give a plan, do not say \"OK, I'll look that up\", and do not ask the user clarifying questions. If a key condition or permission is missing, briefly state the blocker.\n")
            append("2. ").append(deliveryDesc).append('\n')
            append("3. You may use scheduled_task_update_memo to update this task's private memo (to save the last check cursor, already-reported items, or key state for comparison on the next run). Never write secrets or sensitive credentials.\n")
            if (!capabilities.guiTools) {
                append("4. This task does not enable app UI (GUI) actions. Complete it using only the currently available background tools.\n")
            }
            if (memo.isNotBlank()) {
                append("\n<scheduled_task_memo>\n")
                append(memo.take(ScheduledTask.MAX_MEMO_CHARS))
                append("\n</scheduled_task_memo>")
            }
        }
    }

    companion object {
        private const val KEY_MARKER = "scheduled_task"
        private const val KEY_TASK_ID = "task_id"
        private const val KEY_TASK_NAME = "task_name"
        private const val KEY_RUN_ID = "run_id"
        private const val KEY_TRIGGER_SOURCE = "trigger_source"
        private const val KEY_DELIVERY_MODE = "delivery_mode"
        private const val KEY_SHOW_RUNNING_NOTIFICATION = "show_running_notification"
        private const val KEY_SESSION_MODE = "session_mode"
        private const val KEY_CAP_BROWSER = "cap_browser"
        private const val KEY_CAP_DEVICE_READ = "cap_device_read"
        private const val KEY_CAP_DEVICE_ACTION = "cap_device_action"
        private const val KEY_CAP_TERMINAL = "cap_terminal"
        private const val KEY_CAP_MCP = "cap_mcp"
        private const val KEY_CAP_GUI = "cap_gui"
        private const val KEY_MEMO = "memo"
        private const val KEY_SCHEDULED_FOR_AT = "scheduled_for_at"
        private const val KEY_STARTED_AT = "started_at"

        private val DATETIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEE)", Locale.US)

        fun fromAdapterPayload(json: JSONObject?): ScheduledTaskRunContext? {
            if (json == null || !json.optBoolean(KEY_MARKER, false)) return null
            val taskId = json.optString(KEY_TASK_ID).trim()
            val runId = json.optString(KEY_RUN_ID).trim()
            if (taskId.isEmpty() || runId.isEmpty()) return null
            return ScheduledTaskRunContext(
                taskId = taskId,
                taskName = json.optString(KEY_TASK_NAME),
                runId = runId,
                triggerSource = ScheduledTaskTriggerSource.fromWireValue(json.optString(KEY_TRIGGER_SOURCE)),
                deliveryMode = ScheduledTaskDeliveryMode.fromWireValue(json.optString(KEY_DELIVERY_MODE)),
                showRunningNotification = json.optBoolean(KEY_SHOW_RUNNING_NOTIFICATION, false),
                sessionMode = ScheduledTaskSessionMode.fromWireValue(json.optString(KEY_SESSION_MODE)),
                capabilities = ScheduledTaskCapabilities(
                    browserTools = json.optBoolean(KEY_CAP_BROWSER, true),
                    deviceReadTools = json.optBoolean(KEY_CAP_DEVICE_READ, true),
                    deviceActionTools = json.optBoolean(KEY_CAP_DEVICE_ACTION, false),
                    terminalTools = json.optBoolean(KEY_CAP_TERMINAL, true),
                    mcpTools = json.optBoolean(KEY_CAP_MCP, true),
                    guiTools = json.optBoolean(KEY_CAP_GUI, false),
                ),
                memo = json.optString(KEY_MEMO),
                scheduledForAt = if (json.has(KEY_SCHEDULED_FOR_AT) && !json.isNull(KEY_SCHEDULED_FOR_AT)) {
                    json.optLong(KEY_SCHEDULED_FOR_AT)
                } else null,
                startedAt = json.optLong(KEY_STARTED_AT, System.currentTimeMillis()),
            )
        }
    }
}
