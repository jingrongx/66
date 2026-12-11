package com.lvyoubao.app

import com.lvyoubao.app.ui.common.ContinuousConversation
import com.lvyoubao.app.ui.common.HandsFreeCallSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 免按通话的本地完整性先验（[HandsFreeCallSession.looksIncomplete]）。
 *
 * 它决定一句话要不要付一次语义裁决的往返（1~6 秒）：
 * - 判悬空 → 起裁决 + 静默预算兜底；裁决说完整立刻发，误判只多等 1~2 秒
 * - 判完整 → 立刻派发，一次网络往返都不加；误判则半句话发给模型，AI 答非所问
 *
 * 所以判据必须「宁可多等不可腰斩」：只收高置信悬空点，普通名词/形容词收尾一律当完整。
 */
class HandsFreeTurnTest {

    private fun dangling(text: String) = HandsFreeCallSession.looksIncomplete(text)

    // ---------- 完整句：绝不能判悬空（否则每句白等一次裁决） ----------

    @Test
    fun `完整问句判完整`() {
        assertFalse(dangling("今天天气怎么样"))
        assertFalse(dangling("明天几度"))
        assertFalse(dangling("现在几点了"))
        assertFalse(dangling("北京今天多少度"))
        assertFalse(dangling("明天会下雨吗"))
        assertFalse(dangling("帮我查一下北京到上海的高铁"))
        assertFalse(dangling("我想去北京"))
        assertFalse(dangling("这个多少钱"))
        assertFalse(dangling("谢谢你"))
        assertFalse(dangling("我知道了"))
        assertFalse(dangling("不用了"))
        assertFalse(dangling("你好"))
    }

    @Test
    fun `空串与单字判完整`() {
        assertFalse(dangling(""))
        assertFalse(dangling("   "))
        assertFalse(dangling("好"))
        assertFalse(dangling("是"))
    }

    // ---------- 悬空句：被停顿截断的半句，必须判悬空（否则腰斩） ----------

    @Test
    fun `量词收尾判悬空`() {
        assertTrue(dangling("我想订一张"))
        assertTrue(dangling("帮我查一下"))
        assertTrue(dangling("再来一点"))
        assertTrue(dangling("我要一个"))
        assertTrue(dangling("买一件"))
    }

    @Test
    fun `虚词与助动词收尾判悬空`() {
        assertTrue(dangling("从北京到"))
        assertTrue(dangling("明天会"))
        assertTrue(dangling("我想"))
        assertTrue(dangling("帮我查"))
        assertTrue(dangling("还有"))
        assertTrue(dangling("然后"))
        assertTrue(dangling("这个"))
        assertTrue(dangling("因为"))
    }

    @Test
    fun `句尾标点未闭合判悬空`() {
        assertTrue(dangling("我想订一张，"))
        assertTrue(dangling("第一是北京、"))
        assertTrue(dangling("比如："))
    }

    @Test
    fun `首尾空白不影响判定`() {
        assertTrue(dangling("  我想订一张  "))
        assertFalse(dangling("  今天天气怎么样  "))
    }

    /**
     * 误判悬空是**可接受**的：裁决会纠正它，最多多等 1~2 秒。
     * 这条测试把当前已知的误判钉住，将来若要收紧判据，先看这里。
     */
    @Test
    fun `已知的短回应误判悬空（裁决会纠正，代价 1 到 2 秒）`() {
        assertTrue(dangling("好的"))
        assertTrue(dangling("是的"))
        assertTrue(dangling("欢迎再来"))
    }

    @Test
    fun `句尾自动加句号或感叹号时不遮蔽悬空前缀与引导词`() {
        assertTrue(dangling("我想问一下。"))
        assertTrue(dangling("帮我查一下！"))
        assertTrue(dangling("请问一下."))
        assertTrue(dangling("第"))
        assertTrue(dangling("选。"))
        assertFalse(dangling("今天天气怎么样。"))
    }

    @Test
    fun `纯停播打断短语准确识别`() {
        assertTrue(HandsFreeCallSession.isPureInterruptPhrase("停"))
        assertTrue(HandsFreeCallSession.isPureInterruptPhrase("等一下。"))
        assertTrue(HandsFreeCallSession.isPureInterruptPhrase("别说了！"))
        assertFalse(HandsFreeCallSession.isPureInterruptPhrase("等一下明天几点出发"))
        assertFalse(HandsFreeCallSession.isPureInterruptPhrase("好的"))
    }

    @Test
    fun `ContinuousConversation 降采样与播后软静默提前起振符合预期`() {
        // 48k -> 16k 5-tap 降采样：直流信号保持幅值不变，长度缩小为 1/3
        val dc = ShortArray(15) { 1200 }
        val down = ContinuousConversation.downsampleBlock(dc, factor = 3)
        assertEquals(5, down.size)
        down.forEach { assertEquals(1200.toShort(), it) }

        // 播后前 160ms 内严格屏蔽尾音；超过 160ms 后突发陡升或连续两帧稳定人声即可提前起振
        assertFalse(
            ContinuousConversation.shouldSoftListenTrigger(
                sinceTtsEndMs = 100L,
                db = -20f,
                lastDb = -40f,
                bargeOnsetDb = -35f,
                voiceLike = true,
                consecutiveVoiceFrames = 2,
            ),
        )
        assertTrue(
            ContinuousConversation.shouldSoftListenTrigger(
                sinceTtsEndMs = 240L,
                db = -30f,
                lastDb = -30.5f,
                bargeOnsetDb = -35f,
                voiceLike = true,
                consecutiveVoiceFrames = 2,
            ),
        )
        assertFalse(
            ContinuousConversation.shouldSoftListenTrigger(
                sinceTtsEndMs = 240L,
                db = -30f,
                lastDb = -30.5f,
                bargeOnsetDb = -35f,
                voiceLike = true,
                consecutiveVoiceFrames = 1,
            ),
        )
    }
}
