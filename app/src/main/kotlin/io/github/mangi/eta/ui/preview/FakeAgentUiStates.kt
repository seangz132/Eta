package io.github.mangi.eta.ui.preview

import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentChatUiState
import io.github.mangi.eta.ui.model.AgentToolsUiState
import io.github.mangi.eta.ui.model.ConversationModeUi
import io.github.mangi.eta.ui.model.ConversationPaneUiState
import io.github.mangi.eta.ui.model.ConversationSummaryUi
import io.github.mangi.eta.ui.model.PermissionHealthItemUi
import io.github.mangi.eta.ui.model.PermissionHealthUiState
import io.github.mangi.eta.ui.model.PermissionStatusUi
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.TokenUsageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import io.github.mangi.eta.ui.model.ToolGroupUi
import io.github.mangi.eta.ui.model.ToolItemUi
import io.github.mangi.eta.ui.model.UserMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi

internal object FakeAgentUiStates {

    val conversations = ConversationPaneUiState(
        selectedConversationId = "c-001",
        searchQuery = "",
        conversations = listOf(
            ConversationSummaryUi(
                id = "c-001",
                title = "Let Eta operate the phone",
                preview = "Ready to take over the screen and tools, waiting for the next task",
                timeLabel = "Now",
                mode = ConversationModeUi.PhoneAgent,
                isPinned = true,
                isActiveRun = true,
            ),
            ConversationSummaryUi(
                id = "c-002",
                title = "Today's schedule and reminders",
                preview = "Check the weather, sync the calendar, and set a leave-home reminder",
                timeLabel = "10:41",
                mode = ConversationModeUi.Chat,
                isPinned = true,
            ),
            ConversationSummaryUi(
                id = "c-003",
                title = "Open Spotify and play Discover Weekly",
                preview = "Finished 4 tool calls in 8 seconds",
                timeLabel = "10:23",
                mode = ConversationModeUi.PhoneAgent,
            ),
            ConversationSummaryUi(
                id = "c-004",
                title = "Analyze the current page screenshot",
                preview = "Summarize the page structure and flag button hierarchy issues",
                timeLabel = "Yesterday",
                mode = ConversationModeUi.Chat,
            ),
            ConversationSummaryUi(
                id = "c-005",
                title = "Check the Alpine terminal environment",
                preview = "List available commands, Python/Node versions, and background jobs",
                timeLabel = "Fri",
                mode = ConversationModeUi.Terminal,
            ),
            ConversationSummaryUi(
                id = "c-006",
                title = "Tidy the Downloads folder every night",
                preview = "Scan files on a schedule and sort images, packages, and documents",
                timeLabel = "5-18",
                mode = ConversationModeUi.Automation,
            ),
        ),
    )

    val chatHome: AgentChatHomeUiState = AgentChatHomeUiState(
        messages = emptyList(),
        input = "",
        isStreaming = false,
        thinkingEnabled = false,
    )

    val chat = AgentChatUiState(
        messages = listOf(
            UserMessageUi(
                id = "m-01",
                content = "Open battery optimization in Settings",
            ),
            AgentMessageUi(
                id = "m-02",
                content = "The phone screen currently shows the **home screen**. Key details:\n\n| Item | Value |\n| --- | --- |\n| Time | 09:55 |\n| Network | 5G + Wi-Fi |\n| Battery | 68% |",
                usage = TokenUsageUi(
                    contextTokens = 17100,
                    inputTokens = 9000,
                    outputTokens = 111,
                    reasoningTokens = 8200,
                ),
            ),
            ThinkingMessageUi(
                id = "thinking-01",
                content = "The user wants me to inspect the current screen, so I should call observe_screen first, then summarize what is visible.",
                isStreaming = false,
                elapsedSeconds = 24,
                collapsed = true,
            ),
            ToolActivityMessageUi(
                id = "tools-01",
                toolName = "observe_screen",
                status = ToolActivityStatusUi.Success,
                argumentsSummary = "{\"include_screenshot\":true}",
                resultSummary = "ok=true, chars=1820, images=1",
                imageCount = 1,
            ),
        ),
        input = "",
        isStreaming = false,
        thinkingEnabled = true,
    )

    val permissionHealth = PermissionHealthUiState(
        items = listOf(
            PermissionHealthItemUi(
                id = "accessibility",
                title = "Accessibility service",
                summary = "Enabled. The agent can operate the UI",
                status = PermissionStatusUi.Available,
                primaryActionLabel = null,
            ),
            PermissionHealthItemUi(
                id = "overlay",
                title = "Display over other apps",
                summary = "Granted. The running overlay can be shown",
                status = PermissionStatusUi.Available,
                primaryActionLabel = null,
            ),
            PermissionHealthItemUi(
                id = "notification",
                title = "Notifications",
                summary = "Used for background task completion alerts",
                status = PermissionStatusUi.Available,
                primaryActionLabel = null,
            ),
            PermissionHealthItemUi(
                id = "location",
                title = "Location",
                summary = "Read only when the agent calls a tool",
                status = PermissionStatusUi.Available,
                primaryActionLabel = null,
            ),
            PermissionHealthItemUi(
                id = "root",
                title = "Root access",
                summary = "Not granted. Some terminal commands are limited",
                status = PermissionStatusUi.Warning,
                primaryActionLabel = "Check",
            ),
            PermissionHealthItemUi(
                id = "shizuku",
                title = "Shizuku",
                summary = "Not configured. ADB-level capabilities are unavailable",
                status = PermissionStatusUi.Disabled,
                primaryActionLabel = "Configure",
            ),
            PermissionHealthItemUi(
                id = "xposed",
                title = "Hook / Xposed",
                summary = "Framework inactive. System enhancements are unavailable",
                status = PermissionStatusUi.Missing,
                primaryActionLabel = "View",
            ),
            PermissionHealthItemUi(
                id = "background",
                title = "Background running",
                summary = "Battery optimization is still on, so long tasks may be interrupted",
                status = PermissionStatusUi.Warning,
                primaryActionLabel = "Settings",
            ),
        ),
    )

    val tools = AgentToolsUiState(
        groups = listOf(
            ToolGroupUi(
                id = "screen",
                title = "Screen actions",
                tools = listOf(
                    ToolItemUi("observe_screen", "Observe screen", "Read UI nodes and attach a screenshot when needed"),
                    ToolItemUi("tap_element", "Tap", "Tap a coordinate or element"),
                    ToolItemUi("long_press", "Long press", "Long-press a specific element"),
                    ToolItemUi("swipe", "Swipe", "Swipe, scroll, back, and similar gestures"),
                ),
            ),
            ToolGroupUi(
                id = "input",
                title = "Input and keys",
                tools = listOf(
                    ToolItemUi("input_text", "Type text", "Enter text at the current focus"),
                    ToolItemUi("paste_text", "Paste text", "Write text through the clipboard"),
                    ToolItemUi("wait_for_text", "Wait for text", "Wait until the UI shows specific text"),
                ),
            ),
            ToolGroupUi(
                id = "web",
                title = "Web browsing",
                tools = listOf(
                    ToolItemUi("browser_use", "Agent browser", "Browse off-screen and keep a session that can be taken over"),
                    ToolItemUi("browser_read", "Read page", "Extract the rendered page body"),
                    ToolItemUi("browser_interact", "Page interaction", "Find, tap, and type into elements"),
                    ToolItemUi("browser_screenshot", "Page screenshot", "Hand the web viewport to the vision model"),
                ),
            ),
            ToolGroupUi(
                id = "app",
                title = "Apps and URIs",
                tools = listOf(
                    ToolItemUi("get_current_context", "Time and location", "Read system time and last known location"),
                    ToolItemUi("launch_app", "Open app", "Launch an app by package name"),
                    ToolItemUi("open_uri", "Open with app", "Hand the URI to an external app"),
                ),
            ),
            ToolGroupUi(
                id = "terminal",
                title = "Terminal and files",
                tools = listOf(
                    ToolItemUi("terminal", "Terminal command", "Run shell in the Android/Alpine/Debian environment"),
                ),
            ),
        ),
    )
}
