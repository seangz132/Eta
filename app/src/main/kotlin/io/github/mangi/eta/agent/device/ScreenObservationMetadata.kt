package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.NodeSnapshotStatus
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.ObservedWindow
import java.util.Locale
import org.json.JSONObject

internal object ScreenObservationMetadata {
    fun mayUseUiAutomator(
        requested: Boolean,
        accessibilityConnected: Boolean,
        rootAvailable: Boolean,
        virtualDisplay: Boolean,
    ): Boolean = requested && !accessibilityConnected && rootAvailable && !virtualDisplay

    /**
     * 自动截图兜底判定：仅在主动 `observe_screen` 请求了节点树、未要求截图、最终树节点为 0、
     * 当前模型支持视觉且当前前台包未在截屏屏蔽名单中时触发，避免动作后默认观测或纯文本模型误截屏。
     */
    fun shouldAutoAttachScreenshot(
        includeScreenshotRequested: Boolean,
        includeUiTree: Boolean,
        uiNodeCount: Int,
        supportsImageInput: Boolean,
        isExcludedPackage: Boolean,
        allowAutoFallback: Boolean,
    ): Boolean = allowAutoFallback &&
        !includeScreenshotRequested &&
        includeUiTree &&
        uiNodeCount == 0 &&
        supportsImageInput &&
        !isExcludedPackage

    fun uiTreeStatus(
        requested: Boolean,
        accessibilityStatus: NodeSnapshotStatus?,
        dumpOutcome: ShellActionOutcomePolicy.Outcome?,
        nodeCount: Int,
    ): String = when {
        !requested -> "not_requested"
        accessibilityStatus != null -> accessibilityStatus.name.lowercase(Locale.ROOT)
        dumpOutcome == ShellActionOutcomePolicy.Outcome.TIMED_OUT -> "timeout"
        dumpOutcome == ShellActionOutcomePolicy.Outcome.FAILED -> "query_failed"
        dumpOutcome == ShellActionOutcomePolicy.Outcome.SUCCEEDED -> if (nodeCount > 0) "available" else "empty"
        else -> "service_unavailable"
    }

    fun focus(window: ObservedWindow?, uiAutomatorPackageName: String?): JSONObject {
        val packageName = if (window != null) window.packageName else uiAutomatorPackageName
        val observedPackageName = packageName?.takeIf(String::isNotBlank)
        return JSONObject()
            .put("package", observedPackageName.orEmpty())
            .put("component", "")
            .put(
                "source",
                when {
                    window != null -> "accessibility"
                    observedPackageName != null -> "uiautomator"
                    else -> "unavailable"
                },
            )
            .put("window_id", window?.windowId ?: JSONObject.NULL)
            .put("display_id", window?.displayId ?: JSONObject.NULL)
            .put("focused", window?.focused ?: JSONObject.NULL)
            .put("active", window?.active ?: JSONObject.NULL)
    }

    fun uiTreeNote(status: String, screenshotAttached: Boolean): String {
        val description = when (status) {
            "not_requested" -> "Node tree was not requested this time"
            "available" -> "Node tree available"
            "empty" -> "The window was read, but no usable nodes were found; this does not mean the app does not support the current display"
            "no_window" -> "The target display did not return an observable window"
            "root_unavailable" -> "The target window was found, but the root node cannot be read yet"
            "timeout" -> "Node query timed out"
            "busy" -> "The previous node query has not finished"
            "query_failed" -> "Node query failed"
            else -> "Accessibility service is unavailable; there is currently no node read channel"
        }
        if (status == "not_requested" || status == "available") return description
        return description + if (screenshotAttached) {
            "; use this screenshot to inspect the UI"
        } else {
            "; request a screenshot to confirm the current UI"
        }
    }
}
