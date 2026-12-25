package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

internal object AgentTerminalToolCatalog {
    val names = setOf("terminal", "terminal_job", "terminal_daemon")

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "terminal",
                description = "Run a Shell command by providing command directly. Default environment, identity, and working directory are described in this run's context. " +
                    "When Shell state such as cd or environment variables must be preserved, first call action=open, then run commands through session_id, and finally action=close. " +
                    "A one-shot command is reaped when it finishes; do not background it with &. Use terminal_job for long-running or background commands, and terminal_daemon for background services that must survive across runs. " +
                    "Prefer the matching file tools for reading, writing, editing, and searching known files.",
                parameters = parameters(
                    commandProperties()
                        .put("action", action("exec", "open", "close", "check_root")
                            .put("description", "Default exec runs a command; open creates a persistent Shell; close ends the session; check_root uses a fixed su -c 'id -u' to detect and refresh Root authorization, does not need command, and may show a system authorization prompt."))
                        .put("session_id", text("Session ID returned by open. exec reuses the session directory, environment, and identity; to change directory, run cd inside the session.")),
                ),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "terminal_job",
                description = "Start a background command that can keep running after this reply ends. start returns job_id immediately and sends a system notification on completion or failure; the returned completion_notifications_enabled indicates whether notifications are currently available. " +
                    "list shows jobs, read shows current status and logs, wait waits when a result is needed, and stop terminates a job. " +
                    "Logs are saved to a file and read returns output_path. If the preview is truncated, use read_file to page through the full log. " +
                    "Background commands use an independent Shell and do not inherit a terminal session. After starting, you can continue other work or reply to the user without polling.",
                parameters = parameters(
                    executionProperties()
                        .put("action", action("start", "list", "read", "wait", "stop"))
                        .put("command", text("Full command for start to run."))
                        .put("description", text("Optional short job description used in lists and completion notifications."))
                        .put("timeout_ms", integer("Command runtime limit for start; default 600000 milliseconds; 0 means no timeout."))
                        .put("job_id", text("Job ID returned by start or list; used by read, wait, and stop."))
                        .put("active_only", bool("Whether list should return only running jobs; default true."))
                        .put("max_bytes", integer("Number of trailing log bytes returned by read; default 16000, maximum 65536. The full log is stored at output_path."))
                        .put("wait_ms", integer("Maximum wait for wait in milliseconds; default 30000, maximum 60000. A wait timeout does not stop the command.")),
                    "action",
                ),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "terminal_daemon",
                description = "Manage background services that must survive across Agent runs, such as a web server. start launches the service and returns task_id, " +
                    "list shows tasks, logs reads logs, and stop stops a task. The service is not reaped automatically when the current run ends, " +
                    "but it may still stop because the process exits, the system reclaims it, permissions change, or the device restarts.",
                parameters = parameters(
                    executionProperties()
                        .put("action", action("start", "list", "logs", "stop"))
                        .put("command", text("Command for start to run, using Shell syntax supported by the actual environment."))
                        .put("task_id", text("Task ID returned by start or list; used by logs and stop.")),
                    "action",
                ),
            ),
        )
    }

    private fun executionProperties(): JSONObject = JSONObject()
        .put("environment", text("Execution environment (default android; pass linux for development, scripts, package management, or Linux paths).")
            .put("enum", JSONArray(listOf("android", "linux"))))
        .put("identity", text("Optional host identity (android defaults to root when Root is granted, otherwise user; linux emulates root without host privileges).")
            .put("enum", JSONArray(listOf("user", "root"))))
        .put("cwd", text("Optional working directory; defaults to the current environment workspace."))

    private fun commandProperties(): JSONObject = executionProperties()
        .put("command", text("Command to run, using Shell syntax supported by the actual environment."))
        .put("timeout_ms", integer("Command timeout in milliseconds; default 30000, maximum 180000. A timeout terminates the command; a session command timeout also closes the session."))
        .put("merge_stderr", bool("Whether to merge stderr into stdout; default false."))

    private fun parameters(properties: JSONObject, vararg required: String): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", properties)
        .put("required", JSONArray(required.toList()))
        .put("additionalProperties", false)

    private fun action(vararg values: String): JSONObject = text("Action to perform.")
        .put("enum", JSONArray(values.toList()))

    private fun text(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun bool(description: String) = JSONObject().put("type", "boolean").put("description", description)
    private fun integer(description: String) = JSONObject().put("type", "integer").put("description", description)
}
