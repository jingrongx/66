package com.lvyoubao.app

import com.lvyoubao.app.ui.spark.SparkChatStore
import com.lvyoubao.app.ui.spark.SparkMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * 全双工一轮落库回归（v0.9.80）：通话里把同一句话隔一阵再问一遍（「现在几点了」连问三次），
 * user 行不能被去重吞掉——否则 LLM 历史出现连续两条 assistant，
 * 之后每次文本问答都被服务商 422 拒掉（an assistant message should follow a user message）。
 */
class SparkChatStoreDuplexTurnTest {

    @Before
    fun reset() = SparkChatStore.resetForTest()

    @After
    fun cleanUp() = SparkChatStore.resetForTest()

    private fun history() = SparkChatStore.historyBudget(1_000_000)

    @Test
    fun `同一句话隔 45 秒再问一遍 user 行照落`() {
        SparkChatStore.appendDuplexTurn("现在几点了", "现在是 22:34。", nowMs = 0)
        SparkChatStore.appendDuplexTurn("现在几点了", "现在是 22:35。", nowMs = 45_000)
        assertEquals(listOf("user", "assistant", "user", "assistant"), history().map { it.role })
        assertEquals(
            listOf("现在几点了", "现在是 22:34。", "现在几点了", "现在是 22:35。"),
            history().map { it.text },
        )
    }

    @Test
    fun `本机秒回先落了一张回答卡也不影响`() {
        // 通话里的本机命令：handleCallCommand 先 appendMessage 落回答卡，再 onCommitTurn
        SparkChatStore.appendDuplexTurn("现在几点了", "现在是 22:34。", nowMs = 0)
        SparkChatStore.append(SparkMessage("assistant", "现在是 22:35。"))
        SparkChatStore.appendDuplexTurn("现在几点了", "现在是 22:35。", nowMs = 45_000)
        assertEquals(listOf("user", "assistant", "user", "assistant"), history().map { it.role })
    }

    @Test
    fun `同一轮整体重发吞掉`() {
        SparkChatStore.appendDuplexTurn("讲个故事", "从前有座山。", nowMs = 0)
        SparkChatStore.appendDuplexTurn("讲个故事", "从前有座山。", nowMs = 3_000)
        assertEquals(listOf("user", "assistant"), history().map { it.role })
    }

    @Test
    fun `20 秒内同一句又来一条回答并进上一张卡`() {
        SparkChatStore.appendDuplexTurn("现在几点了", "现在是 22:34。", nowMs = 0)
        SparkChatStore.appendDuplexTurn("现在几点了", "现在是 22:35。", nowMs = 8_000)
        assertEquals(listOf("user", "assistant"), history().map { it.role })
        assertEquals("现在是 22:34。\n现在是 22:35。", SparkChatStore.messages.value[1].text)
    }

    @Test
    fun `分段回答补全上一张卡不另起一轮`() {
        SparkChatStore.appendDuplexTurn("讲个故事", "从前有座山，", nowMs = 0)
        SparkChatStore.appendDuplexTurn("讲个故事", "从前有座山，山里有座庙。", nowMs = 2_000)
        assertEquals(listOf("user", "assistant"), history().map { it.role })
        assertEquals("从前有座山，山里有座庙。", SparkChatStore.messages.value[1].text)
    }
}
