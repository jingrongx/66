package com.lvyoubao.app

import com.lvyoubao.app.data.AiClient
import com.lvyoubao.app.ui.common.TtsPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.92 泄漏防护回归：模型违规写进正文的工具调用文本（<tool_search> 新形态）、
 * 信封字段名（被 TTS 念出 "answer"）、emoji 手势（👉 被念出来）三路都要拦干净。
 */
class AiLeakGuardTest {

    // ---------- stripToolCallText：终稿兜底剥工具调用文本 ----------

    @Test
    fun toolSearchWrapperIsStrippedCompletely() {
        // v0.9.92 真机实拍的漏卡形态：<tool_search> 包裹 + <tool_name>/<tool_arguments> 内层标签
        val leaked = "<tool_search><tool_name>deepseek_web_search</tool_name>" +
            "<tool_arguments>{\"query\": \"Beyond 长城 歌曲 下架 原因\"}</tool_arguments></tool_search>"
        assertEquals("", AiClient.stripToolCallText(leaked))
    }

    @Test
    fun toolCallVariantsAreStrippedAndDanglingTagsCleaned() {
        assertEquals("", AiClient.stripToolCallText("<tool_call>deepseek_web_search</tool_call>{\"query\":\"x\"}"))
        assertEquals("", AiClient.stripToolCallText("<tool_call>{\"name\":\"deepseek_web_search\",\"arguments\":{\"query\":\"x\"}}</tool_call>"))
        // 没闭合的孤立标签也剥掉，但普通正文不动
        assertEquals("正在帮您查询", AiClient.stripToolCallText("<tool_search>正在帮您查询"))
        assertEquals("正常回答不受影响。", AiClient.stripToolCallText("正常回答不受影响。"))
    }

    // ---------- stripReasoningDisplay：思考链里的工具调用演练不上屏 ----------

    @Test
    fun reasoningHidesUnclosedToolBlock() {
        val reasoning = "用户问的是下架原因，我需要先检索一下。\n<tool_search><tool_name>deepseek_web_search</tool_name>"
        assertEquals("用户问的是下架原因，我需要先检索一下。", AiClient.stripReasoningDisplay(reasoning))
        // 正在逐字到达的半截标签也藏住
        assertEquals("想一下", AiClient.stripReasoningDisplay("想一下<tool_sea"))
        // 普通思考内容原样保留
        val plain = "这道题要先算长城的修建年代，再对照专辑发行时间。"
        assertEquals(plain, AiClient.stripReasoningDisplay(plain))
    }

    // ---------- stripMarkdown：信封字段头不再漏进卡片 ----------

    @Test
    fun envelopeFieldHeadsAreStrippedFromAnswerLines() {
        assertTrue(AiClient.stripMarkdown("\"answer\": \"《长城》收录于1992年。\"").contains("《长城》收录于1992年。"))
        assertEquals("《长城》收录于1992年。", AiClient.stripMarkdown("answer：《长城》收录于1992年。"))
        assertEquals("要点一", AiClient.stripMarkdown("\"steps\":[\"要点一"))
    }

    @Test
    fun stripMarkdownStillKeepsTableAndDiagramStructure() {
        val table = "| 车次 | 出发 |\n|---|---|\n| G485 | 08:30 |"
        assertTrue(AiClient.stripMarkdown(table).contains("|---|---|"))
        val diagram = "```mermaid\nflowchart TD\nA[长城] --> B[1992年]\n```"
        assertTrue(AiClient.stripMarkdown(diagram).contains("```mermaid"))
    }

    // ---------- TtsPlayer.spokenClean：emoji 与字段名不进播报 ----------

    @Test
    fun emojiAndSymbolsAreStrippedFromSpeech() {
        // 👉 是 v0.9.92 真机实拍被念出来的手势；⚠️ 带 FE0F 变体选择符
        assertEquals("需要我逐句解读一下吗？", TtsPlayer.spokenClean("👉 需要我逐句解读一下吗？"))
        assertEquals("注意保暖。", TtsPlayer.spokenClean("⚠️ 注意保暖。"))
        assertEquals("明天有雨", TtsPlayer.spokenClean("☔ 明天有雨"))
        // 中文与常用全角标点不受影响
        assertEquals("长城，收录于1992年。", TtsPlayer.spokenClean("长城，收录于1992年。"))
    }

    @Test
    fun envelopeFieldHeadIsStrippedFromSpeech() {
        assertEquals("《长城》是1992年的歌。", TtsPlayer.spokenClean("\"answer\": \"《长城》是1992年的歌。"))
        assertEquals("《长城》是1992年的歌。", TtsPlayer.spokenClean("answer：《长城》是1992年的歌。"))
        assertEquals("要点一，要点二", TtsPlayer.spokenClean("\"steps\":[\"要点一，要点二"))
    }

    // ---------- 信封形态探测配套（stripMarkdown 终稿侧保证 + 播报侧双保险） ----------

    @Test
    fun fencedEnvelopeAndMissingBraceVariantsEndUpClean() {
        // ```json 围栏包信封 / 漏左花括号，终稿剥头后正文都在、字段名不再出现
        val fenced = "```json\n{\"answer\": \"长城是1992年发行的。\", \"steps\": []}\n```"
        assertTrue(AiClient.stripMarkdown(fenced).contains("长城是1992年发行的。"))
        val noBrace = "\"answer\": \"长城是1992年发行的。\", \"steps\": []"
        val noBraceClean = AiClient.stripMarkdown(noBrace)
        assertTrue(noBraceClean.contains("长城是1992年发行的。"))
        assertFalse(noBraceClean.contains("answer"))
    }
}
