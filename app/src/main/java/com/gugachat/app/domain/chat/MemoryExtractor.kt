package com.gugachat.app.domain.chat

import com.gugachat.app.core.util.CoreAppJson
import com.gugachat.app.data.api.WireChatMessageDto
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.math.max

@Serializable
private data class ExtractedMemoryDto(
    val category: String = "other",
    val content: String = "",
    val aliases: List<String> = emptyList(),
    val pinned: Boolean = false,
)

object MemoryExtractor {
    fun estimateUserMemoryTokens(content: String, modelId: String? = null): Int {
        if (content.isBlank()) return 0
        return max(6, TokenEstimator.estimateText(content, modelId) + 6)
    }

    fun buildMemoryExtractionMessages(
        existingMemories: List<UserMemory>,
        recentMessages: List<ChatMessage>,
    ): List<WireChatMessageDto> {
        val existingBlock = if (existingMemories.isEmpty()) {
            "(暂无已有记忆)"
        } else {
            existingMemories.take(40).joinToString("\n") { "- [${it.category.name}] ${it.content}" }
        }
        val turnsBlock = recentMessages
            .filter { it.deletedAt == null && it.role != "system" && it.content.isNotBlank() }
            .takeLast(6)
            .joinToString("\n\n") { m ->
                val cap = if (m.role == "user") 900 else 360
                val speaker = if (m.role == "user") "USER" else "ASSISTANT (仅供参考上下文，禁止从此提炼记忆)"
                "$speaker: ${m.content.take(cap)}"
            }

        val sys = """
            你是极其克制的跨会话长期记忆提取器。只能从 USER 本人的真实发言中，提取跨对话长期有效的【用户个人特征、长期偏好、常用技术栈或固定回答习惯】。
            严格规则：
            1. 宁缺毋滥：只提取用户在现实中明确陈述的长期稳定事实。不确定是否跨对话适用时，一律不要提取。
            2. 严禁提取以下内容（会导致新对话串戏）：
               - 角色扮演、剧本、小说、人设卡中的虚构角色名、设定、剧情或世界观；
               - 用户粘贴/上传的文档、文章、代码或资料中的他人信息与临时上下文；
               - 仅针对当前单次任务的临时要求、临时口吻/扮演指令或一次性问答主题；
               - AI 助手自身的回复内容或推测。
            3. 避免与“已有记忆”重复。
            4. 每条简明扼要（15-60字），只返回合法 JSON 数组，且 pinned 必须为 false：
               [{"category":"preference|profile|project|rule|other","content":"...","aliases":["别名"],"pinned":false}]
            5. 若无明确新增的长期个人信息，直接返回 []。
        """.trimIndent()
        val usr = "已有记忆：\n$existingBlock\n\n最近对话：\n$turnsBlock"
        return listOf(
            WireChatMessageDto.text("system", sys),
            WireChatMessageDto.text("user", usr),
        )
    }

    fun parseExtractedMemories(raw: String): List<UserMemory> {
        val jsonArr = LlmJsonExtractor.extractFirstJsonArray(raw) ?: return emptyList()
        val dtos = try {
            CoreAppJson.decodeFromString<List<ExtractedMemoryDto>>(jsonArr)
        } catch (_: Exception) {
            return emptyList()
        }
        val now = System.currentTimeMillis()
        return dtos.mapNotNull { dto ->
            val text = dto.content.trim().take(200)
            if (text.length < 4) return@mapNotNull null
            val cat = parseCategory(dto.category)
            UserMemory(
                id = UUID.randomUUID().toString(),
                category = cat,
                content = text,
                aliases = dto.aliases.map { it.trim() }.filter { it.length >= 2 }.distinct().take(6),
                // Never allow LLM extraction to auto-pin into unconditional Zone 0 Core Memory
                pinned = false,
                enabled = true,
                createdAt = now,
                updatedAt = now,
                estimatedTokens = estimateUserMemoryTokens(text),
            )
        }
    }

    fun mergeExtractedMemories(
        existing: List<UserMemory>,
        extracted: List<UserMemory>,
        maxTotal: Int = 200,
    ): Pair<List<UserMemory>, Int> {
        val merged = existing.toMutableList()
        var added = 0
        for (item in extracted) {
            val normNew = CjkSearch.normalizeForSearch(item.content)
            val dup = merged.any { cur ->
                val normCur = CjkSearch.normalizeForSearch(cur.content)
                normCur == normNew ||
                    (normNew.length >= 10 && normCur.contains(normNew)) ||
                    (normCur.length >= 10 && normNew.contains(normCur))
            }
            if (!dup && merged.size < maxTotal) {
                merged.add(item)
                added++
            }
        }
        return merged to added
    }

    private fun parseCategory(raw: String): MemoryCategory =
        when (raw.trim().lowercase()) {
            "preference" -> MemoryCategory.preference
            "profile" -> MemoryCategory.profile
            "project" -> MemoryCategory.project
            "rule" -> MemoryCategory.rule
            else -> MemoryCategory.other
        }
}
