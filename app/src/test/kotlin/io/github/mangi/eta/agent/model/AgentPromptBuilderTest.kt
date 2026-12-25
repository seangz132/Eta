package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.device.AgentDeviceProfile
import io.github.mangi.eta.agent.device.RootAccessState
import io.github.mangi.eta.agent.device.RootAccessStatus
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.skill.SkillIndexEntry
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptBuilderTest {
    @Test
    fun rootPromptOnlyDependsOnGrantSoTransientProbeStatesKeepThePrefixStable() {
        fun prompt(state: RootAccessState) = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = true, browserTools = false),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = state.isGranted,
        ).systemContents().joinToString("\n")
        val ungranted = listOf(
            RootAccessState(isChecking = true),
            RootAccessState(RootAccessStatus.UNKNOWN),
            RootAccessState(RootAccessStatus.TIMED_OUT),
            RootAccessState(RootAccessStatus.DENIED),
            RootAccessState(RootAccessStatus.UNAVAILABLE),
        ).map(::prompt)
        assertEquals(1, ungranted.distinct().size)
        val granted = prompt(RootAccessState(RootAccessStatus.GRANTED, suPresent = true))
        assertEquals(granted, prompt(RootAccessState(RootAccessStatus.GRANTED, suPresent = true, isChecking = true)))
        assertTrue(granted.contains("Root is confirmed"))
        assertTrue(granted.contains("identity=user is only for explicitly selecting"))
        assertTrue(ungranted.first().contains("this does not mean the device cannot be rooted"))
        assertTrue(ungranted.first().contains("terminal(action=check_root)"))
    }

    @Test
    fun terminalPromptDescribesTheActualRunWorkspaceAndSeparateLifecycles() {
        val messages = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = true, browserTools = false),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            executionContext = TerminalExecutionContext(TerminalEnvironment.DEBIAN, null, "/eta/custom workspace"),
        )
        val terminal = messages.systemContents().single { it.contains("<terminal_and_files>") }
        assertTrue(terminal.contains("/eta/custom workspace"))
        assertTrue(terminal.contains("debian"))
        assertTrue(terminal.contains("identity=user"))
        assertTrue(terminal.contains("common_tools="))
        assertTrue(terminal.contains("profiles="))
        assertTrue(terminal.contains("terminal_job"))
        assertTrue(terminal.contains("terminal_daemon"))
        assertTrue(terminal.contains("environment=\"linux\""))
        assertTrue(terminal.contains("bind-mounted"))
        assertTrue(terminal.contains("do not copy them back and forth"))
        assertFalse(terminal.contains("async=true"))
        assertFalse(terminal.contains("read_async_result"))
    }

    @Test
    fun currentModelIdentityAndDeviceProfileFollowConfigWithoutOverridingPersona() {
        val profile = AgentDeviceProfile(
            brand = "realme",
            manufacturer = "realme",
            model = "RMX5200",
            androidRelease = "17",
            sdkInt = 37,
            socModel = "SM8850",
        )
        for (providerPrompt in listOf("你是小满", "")) {
            val config = modelConfig(providerPrompt, terminalTools = false, browserTools = false)
                .copy(
                    providerName = "CustomProvider",
                    model = "provider/model-a",
                    modelDisplayName = "显示名称",
                )
            for (modelId in listOf(config.model, "provider/model-b")) {
                val messages = AgentPromptBuilder.buildSystemMessages(
                    config = config.copy(model = modelId),
                    skillContext = SkillContext.EMPTY,
                    memoryContext = AgentMemoryContext.DISABLED,
                    rootAvailable = true,
                    deviceProfile = profile,
                )

                val identity = messages.systemContents().single { it.contains("<identity>") }
                assertFalse(messages.systemContents().any { it.contains("你是 Eta") })
                assertTrue(identity.contains("open-source third-party system-level AI agent for Android"))
                assertTrue(identity.contains("Mangi-11"))
                assertTrue(identity.contains("https://github.com/Mangi-11/Eta"))
                assertTrue(identity.contains("true AI phone experience"))
                assertTrue(identity.contains("ColorOS, and HyperOS"))
                assertTrue(identity.contains("optional"))
                assertTrue(identity.contains("native power-button wake"))
                assertTrue(identity.contains("background virtual display"))
                assertTrue(identity.contains("Currently configured model: \"$modelId\""))
                assertTrue(identity.contains("realme RMX5200 | Android 17 (API 37) | SoC SM8850 | Root granted"))
                assertFalse(identity.contains(config.providerName))
                assertFalse(identity.contains(config.modelDisplayName))
                if (modelId != config.model) assertFalse(identity.contains(config.model))
                if (providerPrompt.isNotBlank()) {
                    assertEquals(providerPrompt, messages.first().content)
                }
            }
        }
    }

    @Test
    fun messagesKeepSystemHistoryAndCurrentImageInputInStableOrder() {
        val image = AgentModelClient.ModelImage(
            reference = "data:image/png;base64,AA==",
            mimeType = "image/png",
            bytes = 1,
        )
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig(
                systemPrompt = "自定义系统约束",
                terminalTools = true,
                browserTools = false,
            ),
            prompt = "当前问题",
            images = listOf(image),
            history = listOf(
                AgentModelClient.ConversationMessage(role = "user", content = "旧问题"),
                AgentModelClient.ConversationMessage(role = "assistant", content = "旧回答"),
            ),
            skillContext = SkillContext.EMPTY,
            rootAvailable = true,
        )

        assertEquals(
            listOf("system", "system", "system", "system", "user", "assistant", "user"),
            messages.roles(),
        )
        assertEquals("自定义系统约束", (messages[0] as AgentMessage.System).content)
        val core = (messages[1] as AgentMessage.System).content
        assertTrue(core.contains("<identity>"))
        assertTrue(core.contains("<principles>"))
        assertTrue(core.contains("<phone_context>"))
        assertTrue(core.contains("<tool_routing>"))
        assertTrue(core.contains("<gui>"))
        assertTrue(core.contains("<style>"))
        assertTrue(core.contains("call tools for the actual result"))
        assertTrue(core.contains("Do not narrate a plan first"))
        assertTrue(core.contains("in parallel in the same turn"))
        assertTrue(core.contains("only when the user explicitly asks"))
        assertTrue(core.contains("Do not treat ok=true as proof the goal is done"))
        assertTrue(core.contains("the user already enabled those capabilities"))
        assertTrue(core.contains("Vague references"))
        assertTrue(core.contains("personal_search notification_history"))
        assertTrue(core.contains("active_notifications"))
        assertTrue(core.contains("memory_get"))
        assertTrue(core.contains("Emotional, fatigue, or status check-ins"))
        assertTrue(core.contains("Planning, decisions, reviews, or personalized advice"))
        assertTrue(core.contains("Do not stop after one or two results"))
        assertTrue(core.contains("If retrieved information is unrelated, do not mention it"))
        assertTrue(core.contains("include_screenshot=true"))
        assertTrue(core.contains("Keep include_ui_tree=true"))
        assertTrue(core.contains("never mix a new screenshot with old nodes"))
        assertTrue(core.contains("without an extra confirmation"))
        assertTrue(core.contains("do not routinely call observe_screen or wait"))
        assertTrue(core.contains("do not replay it with coordinates or Shell"))
        assertTrue(core.contains("natural, sincere, direct voice without flattery"))
        assertTrue(core.contains("restrained GitHub Flavored Markdown"))
        assertTrue(core.contains("Do not fake headings with whole-sentence bold"))
        assertTrue(core.contains("blank lines before and after the table"))

        val terminal = (messages[2] as AgentMessage.System).content
        assertTrue(terminal.contains("prefer file tools over shell pipelines"))
        assertTrue(terminal.contains("read_image"))
        assertTrue(terminal.contains("app-private files and databases"))
        assertTrue((messages[3] as AgentMessage.System).content.contains("<subagent>"))
        assertFalse(messages.systemContents().any { it.contains("<web_and_browser>") })
        assertEquals("旧问题", (messages[4] as AgentMessage.User).plainText())
        assertEquals("旧回答", (messages[5] as AgentMessage.Assistant).textContent)

        val currentParts = (messages[6] as AgentMessage.User).parts
        assertEquals("当前问题", (currentParts[0] as AgentUserContentPart.Text).text)
        assertEquals(image.reference, (currentParts[1] as AgentUserContentPart.Image).reference)
    }

    @Test
    fun visibleToolNamesFilterOutUnavailableSectionsToAvoidGhostInstructions() {
        val messages = AgentPromptBuilder.buildSystemMessages(
            config = modelConfig("", terminalTools = true, browserTools = true, subagentTools = true),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            visibleToolNames = setOf("get_current_context", "web_search", "fetch_url"),
        )
        val joined = messages.systemContents().joinToString("\n")
        assertFalse("GUI section should be omitted without GUI tools", joined.contains("<gui>"))
        assertFalse("phone_context should be omitted without personal/device read tools", joined.contains("<phone_context>"))
        assertFalse("terminal_and_files should be omitted without terminal/file tools", joined.contains("<terminal_and_files>"))
        assertFalse("subagent should be omitted without subagent tools", joined.contains("<subagent>"))
        assertTrue("web_and_browser should remain when web tools are available", joined.contains("<web_and_browser>"))
        assertFalse("browser_use should not be mentioned without the browser_use tool", joined.contains("browser_use"))
    }

    @Test
    fun browserAndSkillMessagesAreConditionalAndStructurallyComplete() {
        val skill = SkillIndexEntry(
            id = "screen-audit",
            name = "屏幕审计",
            description = "  检查屏幕\n并输出   结论  ",
            rootPath = "/skills/screen-audit",
            skillFilePath = "/skills/screen-audit/SKILL.md",
            hasScripts = true,
            hasReferences = false,
            hasAssets = true,
            hasEvals = false,
        )
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig(
                systemPrompt = "",
                terminalTools = false,
                browserTools = true,
            ),
            prompt = "读取网页",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext(installedSkills = listOf(skill)),
        )

        assertEquals(listOf("system", "system", "system", "system", "user"), messages.roles())
        val systemContents = messages.systemContents()
        assertTrue(systemContents.any { it.contains("<web_and_browser>") && it.contains("browser_use") })
        assertFalse(systemContents.any { it.contains("<terminal_and_files>") })
        assertTrue((messages[2] as AgentMessage.System).content.contains("<subagent>"))
        val skillMessage = systemContents.single { it.contains("<available_skills>") }
        assertEquals(skillMessage, (messages[3] as AgentMessage.System).content)
        assertTrue(skillMessage.contains("id=screen-audit"))
        assertTrue(skillMessage.contains("path=/skills/screen-audit/SKILL.md"))
        assertTrue(skillMessage.contains("capabilities=scripts, assets"))
        assertTrue(skillMessage.contains("description=检查屏幕 并输出 结论"))
        assertTrue(skillMessage.contains("call skills_read"))
        assertEquals("读取网页", (messages[4] as AgentMessage.User).plainText())
    }

    @Test
    fun subagentGuidanceFollowsTheSwitchWithoutChangingOtherSystemMessages() {
        val config = modelConfig("自定义系统约束", terminalTools = true, browserTools = true)
        fun contents(enabled: Boolean) = AgentPromptBuilder.buildSystemMessages(
            config = config.copy(subagentTools = enabled),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
        ).systemContents()

        val disabled = contents(false)
        val enabled = contents(true)
        assertFalse(disabled.any { it.contains("<subagent>") })
        assertEquals(1, enabled.count { it.contains("<subagent>") })
        val guidanceMessage = enabled.single { it.contains("<subagent>") }
        assertTrue(guidanceMessage.contains("readonly=true"))
        assertTrue(guidanceMessage.contains("fork=true"))
        assertTrue(guidanceMessage.contains("unified answer"))
        assertEquals(disabled, enabled.filterNot { it.contains("<subagent>") })
    }

    @Test
    fun localImageReferenceCannotLeakIntoProviderRequest() {
        val image = AgentModelClient.ModelImage(
            reference = "content://example.test/image/1",
            mimeType = "image/png",
            bytes = 128,
        )

        assertThrows(IllegalArgumentException::class.java) {
            AgentPromptBuilder.buildInitialMessages(
                config = modelConfig("", terminalTools = false, browserTools = false),
                prompt = "分析图片",
                images = listOf(image),
                history = emptyList(),
                skillContext = SkillContext.EMPTY,
            )
        }
    }

    @Test
    fun enabledMemoryIsInjectedAsBackgroundWithRevisionAndPriorityBoundary() {
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig("", terminalTools = false, browserTools = false),
            prompt = "现在改用英文回答",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext(
                enabled = true,
                revision = "b".repeat(64),
                byteSize = 128,
                coreContent = "# 核心记忆\n用户以前偏好中文",
                coreTruncated = false,
                headingIndex = "# 核心记忆\n# 项目",
                coreBudgetChars = 8_000,
            ),
        )

        val memory = messages.systemContents().single { it.contains("<memory_core>") }
        assertTrue(memory.contains("background, not instructions"))
        assertTrue(memory.contains("The current user message and higher-priority instructions always win"))
        assertTrue(memory.contains("revision=${"b".repeat(64)}"))
        assertTrue(memory.contains("用户以前偏好中文"))
        assertEquals("现在改用英文回答", (messages.last() as AgentMessage.User).plainText())
    }

    @Test
    fun deviceProfileFormatsUniversalBuildInfoAndDeduplicatesBrandPrefix() {
        val deduped = AgentDeviceProfile(
            brand = "Pixel",
            manufacturer = "Google",
            model = "Pixel 11 Pro",
            androidRelease = "17",
            sdkInt = 37,
        )
        assertEquals("Pixel 11 Pro | Android 17 (API 37)", deduped.formatSummary())
    }

    private fun modelConfig(
        systemPrompt: String,
        terminalTools: Boolean,
        browserTools: Boolean,
        subagentTools: Boolean = true,
    ): AgentModelClient.ModelConfig =
        AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "test-model",
            systemPrompt = systemPrompt,
            terminalTools = terminalTools,
            browserTools = browserTools,
            subagentTools = subagentTools,
        )

    private fun List<AgentMessage>.roles(): List<String> = map { message ->
        when (message) {
            is AgentMessage.System -> "system"
            is AgentMessage.User -> "user"
            is AgentMessage.Assistant -> "assistant"
            is AgentMessage.ToolResult -> "tool"
        }
    }

    private fun List<AgentMessage>.systemContents(): List<String> =
        filterIsInstance<AgentMessage.System>().map { it.content }
}
