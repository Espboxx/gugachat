package com.gugachat.app.domain

import com.gugachat.app.core.storage.AppSettings
import com.gugachat.app.core.util.CoreAppJson
import com.gugachat.app.data.chat.CampaignLaunchUseCase
import com.gugachat.app.domain.chat.ChatConversation
import com.gugachat.app.domain.chat.ChatMessage
import com.gugachat.app.domain.chat.ChatParams
import com.gugachat.app.domain.chat.ContextBuildInput
import com.gugachat.app.domain.chat.ContextBuilder
import com.gugachat.app.domain.chat.ConversationMode
import com.gugachat.app.domain.chat.MemoryCategory
import com.gugachat.app.domain.chat.MemoryExtractor
import com.gugachat.app.domain.chat.UserMemory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryIsolationAndExtractorTest {

    @Test
    fun unpinnedProfileAndRuleMemories_doNotUnconditionallyInjectIntoZone0() = runBlocking {
        val conv = ChatConversation(
            id = "conv-fresh",
            title = "新对话",
            mode = ConversationMode.chat,
            systemPrompt = "你是一个助手。",
            params = ChatParams(enableAutoMemory = true),
            createdAt = 1L,
            updatedAt = 1L,
        )
        val memories = listOf(
            UserMemory(
                id = "m-profile-unpinned",
                category = MemoryCategory.profile,
                content = "用户扮演的角色叫祖铮，是一位冷静的刑事律师。",
                pinned = false,
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            ),
            UserMemory(
                id = "m-rule-unpinned",
                category = MemoryCategory.rule,
                content = "每次回复必须以侦探口吻输出并附带心理活动。",
                pinned = false,
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        val msgs = listOf(
            ChatMessage(
                id = "u1",
                conversationId = conv.id,
                role = "user",
                content = "帮我写一封请假邮件，明天上午去医院复查。",
                createdAt = 2L,
                seq = 1,
            ),
        )

        val built = ContextBuilder.buildChatContext(
            ContextBuildInput(
                conversation = conv,
                messages = msgs,
                memories = memories,
                modelId = "deepseek-chat",
            ),
        )

        val sysText = built.wireMessages.firstOrNull { it.role == "system" }?.textContent.orEmpty()
        val userText = built.wireMessages.last { it.role == "user" }.textContent.orEmpty()
        assertFalse("Unpinned profile/rule must not unconditionally inject into Zone 0", sysText.contains("<user_core_memory>"))
        assertFalse("Unrelated topic must not recall unpinned RP profile", userText.contains("祖铮"))
        assertFalse("Unrelated topic must not recall unpinned rule", userText.contains("侦探口吻"))
        assertEquals(0, built.summary.memoryTokens)
        assertTrue(built.summary.recalledItems.isEmpty())
    }

    @Test
    fun pinnedCoreMemory_surfacesInRecallInspector_andSupportsTurnMute() = runBlocking {
        val conv = ChatConversation(
            id = "conv-core",
            title = "技术讨论",
            mode = ConversationMode.chat,
            systemPrompt = "你是助手。",
            params = ChatParams(enableAutoMemory = true),
            createdAt = 1L,
            updatedAt = 1L,
        )
        val pinnedMem = UserMemory(
            id = "mem-pin-1",
            category = MemoryCategory.rule,
            content = "回答尽量简洁，代码示例优先用 Kotlin。",
            pinned = true,
            enabled = true,
            createdAt = 1L,
            updatedAt = 1L,
            estimatedTokens = 22,
        )
        val msgs = listOf(
            ChatMessage(
                id = "u1",
                conversationId = conv.id,
                role = "user",
                content = "今天天气不错，随便聊聊。",
                createdAt = 2L,
                seq = 1,
            ),
        )

        val built = ContextBuilder.buildChatContext(
            ContextBuildInput(
                conversation = conv,
                messages = msgs,
                memories = listOf(pinnedMem),
                modelId = "deepseek-chat",
            ),
        )
        val sysText = built.wireMessages.firstOrNull { it.role == "system" }?.textContent.orEmpty()
        assertTrue(sysText.contains("<user_core_memory>"))
        assertTrue(sysText.contains("Kotlin"))
        assertTrue(
            "Core memory must be visible in Recall Inspector",
            built.summary.recalledItems.any { it.id == "mem-pin-1" && it.source == "user_memory_core" && it.triggerKind == "constant" },
        )
        assertEquals(built.summary.recalledItems.sumOf { it.estimatedTokens }, built.summary.recalledTotalTokens)

        // Muting the core memory for this turn removes it from both Zone 0 and archival recall
        val mutedBuilt = ContextBuilder.buildChatContext(
            ContextBuildInput(
                conversation = conv,
                messages = msgs,
                memories = listOf(pinnedMem),
                mutedRecallKeys = setOf("user_memory_core:mem-pin-1"),
                modelId = "deepseek-chat",
            ),
        )
        val mutedSys = mutedBuilt.wireMessages.firstOrNull { it.role == "system" }?.textContent.orEmpty()
        val mutedUser = mutedBuilt.wireMessages.last { it.role == "user" }.textContent.orEmpty()
        assertFalse(mutedSys.contains("<user_core_memory>"))
        assertFalse(mutedUser.contains("<recalled_user_memory>"))
        assertFalse(mutedBuilt.summary.recalledItems.any { it.id == "mem-pin-1" })
        assertEquals(0, mutedBuilt.summary.memoryTokens)
    }

    @Test
    fun crossSessionArchivalRecall_blocksGreetingsAndLooseSemanticFalsePositives() = runBlocking {
        val conv = ChatConversation(
            id = "conv-gate",
            title = "新对话",
            mode = ConversationMode.chat,
            params = ChatParams(enableAutoMemory = true),
            createdAt = 1L,
            updatedAt = 1L,
        )
        val memories = listOf(
            UserMemory(
                id = "mem-dev",
                category = MemoryCategory.project,
                content = "我正在开发 GuGuChat 原生安卓应用，使用 Jetpack Compose 与 Room 数据库。",
                pinned = false,
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            ),
            UserMemory(
                id = "mem-hobby",
                category = MemoryCategory.preference,
                content = "周末喜欢去杭州西湖边骑公路车并喝手冲咖啡。",
                pinned = false,
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )

        // 1) Short greeting (< 4 chars) must never trigger cross-session recall even with semantic score
        val greetingBuilt = ContextBuilder.buildChatContext(
            ContextBuildInput(
                conversation = conv,
                messages = listOf(
                    ChatMessage(id = "u0", conversationId = conv.id, role = "user", content = "你好", createdAt = 1L, seq = 1),
                ),
                memories = memories,
                precomputedSemanticScores = mapOf("mem-dev" to 0.85, "mem-hobby" to 0.80),
            ),
        )
        assertFalse(greetingBuilt.wireMessages.last().textContent.orEmpty().contains("<recalled_user_memory>"))
        assertTrue(greetingBuilt.summary.recalledItems.isEmpty())

        // 2) Loose semantic score (0.55 < 0.62 cross-session floor) on unrelated query must NOT trigger
        val looseSemanticBuilt = ContextBuilder.buildChatContext(
            ContextBuildInput(
                conversation = conv,
                messages = listOf(
                    ChatMessage(
                        id = "u1",
                        conversationId = conv.id,
                        role = "user",
                        content = "帮我把这段英文翻译成中文，语气正式一点。",
                        createdAt = 2L,
                        seq = 1,
                    ),
                ),
                memories = memories,
                precomputedSemanticScores = mapOf("mem-dev" to 0.55, "mem-hobby" to 0.52),
                minSemanticCosine = 0.50,
            ),
        )
        assertFalse(looseSemanticBuilt.wireMessages.last().textContent.orEmpty().contains("<recalled_user_memory>"))
        assertTrue(looseSemanticBuilt.summary.recalledItems.isEmpty())

        // 3) Directly relevant query with multiple matching terms recalls accurately
        val relevantBuilt = ContextBuilder.buildChatContext(
            ContextBuildInput(
                conversation = conv,
                messages = listOf(
                    ChatMessage(
                        id = "u2",
                        conversationId = conv.id,
                        role = "user",
                        content = "帮我优化 GuGuChat 的 Jetpack Compose 与 Room 列表性能。",
                        createdAt = 3L,
                        seq = 1,
                    ),
                ),
                memories = memories,
            ),
        )
        val relevantUserText = relevantBuilt.wireMessages.last().textContent.orEmpty()
        assertTrue(relevantUserText.contains("<recalled_user_memory>"))
        assertTrue(relevantUserText.contains("GuGuChat"))
        assertFalse(relevantUserText.contains("西湖"))
    }

    @Test
    fun memoryExtractor_neverAutoPinsAndForbidsRoleplayInPrompt() {
        val msgs = listOf(
            ChatMessage(id = "m1", conversationId = "c1", role = "user", content = "我们来玩角色扮演，我叫祖铮。", createdAt = 1L, seq = 1),
            ChatMessage(id = "m2", conversationId = "c1", role = "assistant", content = "好的祖铮，夜色深沉...", createdAt = 2L, seq = 2),
        )
        val prompt = MemoryExtractor.buildMemoryExtractionMessages(emptyList(), msgs)
        val sys = prompt.first().content.toString()
        val usr = prompt.last().content.toString()
        assertTrue(sys.contains("角色扮演"))
        assertTrue(sys.contains("pinned 必须为 false"))
        assertTrue(usr.contains("禁止从此提炼记忆"))

        val llmRaw = """
            [
              {"category":"profile","content":"用户日常开发主力语言是 Kotlin 和 TypeScript","aliases":["Kotlin","a","TS"],"pinned":true},
              {"category":"rule","content":"太短","pinned":true}
            ]
        """.trimIndent()
        val parsed = MemoryExtractor.parseExtractedMemories(llmRaw)
        assertEquals(1, parsed.size)
        assertFalse("Extracted memories must never be auto-pinned", parsed.first().pinned)
        assertEquals(listOf("Kotlin", "TS"), parsed.first().aliases)
    }

    @Test
    fun defaultChatParams_isolatesNewSessionsByDefaultAndKeepsRpNovelIsolatedEvenWhenOptedIn() {
        val defaultSettings = AppSettings()
        val chatDefault = CampaignLaunchUseCase.defaultChatParams(defaultSettings, ConversationMode.chat)
        val rpDefault = CampaignLaunchUseCase.defaultChatParams(defaultSettings, ConversationMode.rp)
        val novelDefault = CampaignLaunchUseCase.defaultChatParams(defaultSettings, ConversationMode.novel)

        assertFalse(chatDefault.enableAutoMemory)
        assertFalse(chatDefault.enableAutoMemoryExtract)
        assertFalse(rpDefault.enableAutoMemory)
        assertFalse(rpDefault.enableAutoMemoryExtract)
        assertFalse(novelDefault.enableAutoMemory)
        assertFalse(novelDefault.enableAutoMemoryExtract)

        val optedIn = AppSettings(
            defaultCrossSessionMemory = true,
            defaultAutoMemoryExtract = true,
        )
        val chatOptIn = CampaignLaunchUseCase.defaultChatParams(optedIn, ConversationMode.chat)
        val rpOptIn = CampaignLaunchUseCase.defaultChatParams(optedIn, ConversationMode.rp)
        val novelOptIn = CampaignLaunchUseCase.defaultChatParams(optedIn, ConversationMode.novel)

        assertTrue(chatOptIn.enableAutoMemory)
        assertTrue(chatOptIn.enableAutoMemoryExtract)
        assertFalse("RP must remain isolated from global memory by default", rpOptIn.enableAutoMemory)
        assertFalse(rpOptIn.enableAutoMemoryExtract)
        assertFalse("Novel must remain isolated from global memory by default", novelOptIn.enableAutoMemory)
        assertFalse(novelOptIn.enableAutoMemoryExtract)

        val extractWithoutShare = AppSettings(
            defaultCrossSessionMemory = false,
            defaultAutoMemoryExtract = true,
        )
        val chatNoShare = CampaignLaunchUseCase.defaultChatParams(extractWithoutShare, ConversationMode.chat)
        assertFalse(chatNoShare.enableAutoMemory)
        assertFalse(chatNoShare.enableAutoMemoryExtract)
    }

    @Test
    fun chatParamsLegacyJson_decodesSafelyWithAutoExtractDisabled() {
        val legacyJson = """{"temperature":0.8,"enableAutoMemory":true,"enableAutoConsolidate":true}"""
        val decoded = CoreAppJson.decodeFromString(ChatParams.serializer(), legacyJson)
        assertTrue(decoded.enableAutoMemory)
        assertFalse(decoded.enableAutoMemoryExtract)
        assertTrue(decoded.enableAutoConsolidate)
    }
}
