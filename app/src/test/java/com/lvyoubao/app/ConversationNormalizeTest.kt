package com.lvyoubao.app

import com.lvyoubao.app.data.OutMessage
import com.lvyoubao.app.data.normalizeConversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** 发送前历史规整回归（v0.9.80）：assistant 必须紧跟 user，否则严格校验的服务商整条请求 422 */
class ConversationNormalizeTest {

    private fun u(t: String) = OutMessage("user", t)
    private fun a(t: String) = OutMessage("assistant", t)
    private fun s(t: String) = OutMessage("system", t)

    @Test
    fun `连续 assistant 并成一条`() {
        val out = normalizeConversation(
            listOf(s("系统"), u("现在几点了"), a("现在是 22:34。"), a("现在是 22:35。"), u("一只猫的力气有多大"), a("猫的力气不大")),
        )
        assertEquals(listOf("system", "user", "assistant", "user", "assistant"), out.map { it.role })
        assertEquals("现在是 22:34。\n现在是 22:35。", out[2].text)
    }

    @Test
    fun `开头落单 assistant 丢弃`() {
        val out = normalizeConversation(listOf(s("系统"), s("情境"), a("你好呀"), u("问题"), a("回答")))
        assertEquals(listOf("system", "system", "user", "assistant"), out.map { it.role })
    }

    @Test
    fun `主动播报夹在问答之间并进前一条回答`() {
        // 「充好电啦」这类不跟在提问后面的播报
        val out = normalizeConversation(listOf(u("一"), a("答一"), a("充好电啦"), u("二"), a("答二")))
        assertEquals(listOf("user", "assistant", "user", "assistant"), out.map { it.role })
        assertEquals("答一\n充好电啦", out[1].text)
    }

    @Test
    fun `连续 user 不动 带图消息原样保留`() {
        val withImage = OutMessage("user", "看看这个", images = listOf("data:image/jpeg;base64,AA=="))
        val msgs = listOf(s("系统"), withImage, u("补充一句"), a("回答"))
        assertSame(msgs, normalizeConversation(msgs))
    }

    @Test
    fun `已合规原样返回同一个对象`() {
        val msgs = listOf(s("系统"), OutMessage("latest_reminder", "头"), u("一"), a("答一"), u("二"))
        assertSame(msgs, normalizeConversation(msgs))
    }
}
