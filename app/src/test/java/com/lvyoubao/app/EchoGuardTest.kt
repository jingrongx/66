package com.lvyoubao.app

import com.lvyoubao.app.ui.common.EchoGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 免按通话回声内容比对：转写与最近播出文本重合即丢弃，杜绝「自己问自己答」 */
class EchoGuardTest {

    @Test
    fun `整段重合判回声`() {
        val spoken = "从这里出发，全程约十二公里，预计需要三十分钟，途中会经过人民公园。"
        assertTrue(EchoGuard.looksLikeEcho("全程约12公里", spoken))
        assertTrue(EchoGuard.looksLikeEcho("预计需要三十分钟", spoken))
        // 标点与空白不影响
        assertTrue(EchoGuard.looksLikeEcho("经过人民公园。", spoken))
    }

    @Test
    fun `错字多但主体重合也算回声`() {
        val spoken = "泰山海拔约一千五百四十五米，是五岳之首。"
        // ASR 把喇叭音转错几个字，最长公共子串仍占大头
        assertTrue(EchoGuard.looksLikeEcho("泰山海拔约1545米，是五岳之首", spoken))
        assertTrue(EchoGuard.looksLikeEcho("海拔约一千五百四十五米", spoken))
        // 散落错字/跳字：双字 bigram 覆盖率仍高，兜底判为回声
        assertTrue(EchoGuard.looksLikeEcho("今天晴浪转朵云，适合外出散步", "今天晴朗转多云，非常适合外出散步。"))
    }

    @Test
    fun `用户新问题不误杀`() {
        val spoken = "从这里出发，全程约十二公里，预计需要三十分钟。"
        assertFalse(EchoGuard.looksLikeEcho("那附近有什么好吃的饭馆吗", spoken))
        assertFalse(EchoGuard.looksLikeEcho("帮我记一下明天早上八点吃药", spoken))
        // 只沾到个别字（「出发」「里」）不构成回声
        assertFalse(EchoGuard.looksLikeEcho("出发去机场要多久", spoken))
    }

    @Test
    fun `短转写不判防误杀`() {
        val spoken = "好的，已经帮你记下来了。"
        // 「已经帮你」4字以内临界以下不判；碎片词由碎片过滤负责
        assertFalse(EchoGuard.looksLikeEcho("好的", spoken))
        assertFalse(EchoGuard.looksLikeEcho("嗯", spoken))
    }

    @Test
    fun `播出文本为空不判`() {
        assertFalse(EchoGuard.looksLikeEcho("现在几点了", ""))
        assertFalse(EchoGuard.looksLikeEcho("现在几点了", "。。。，"))
    }

    @Test
    fun `归一化丢数字与数字汉字`() {
        assertEquals("abc你好", EchoGuard.normalize("A-b,c…12！你好？"))
        assertEquals("公里", EchoGuard.normalize("12公里"))
        assertEquals("公里", EchoGuard.normalize("十二公里"))
    }

    @Test
    fun `最长公共子串`() {
        assertEquals(4, EchoGuard.longestCommonSubstring("abcdxyz", "xyzabcd"))
        assertEquals(0, EchoGuard.longestCommonSubstring("abc", "xyz"))
    }

    @Test
    fun `断句裁判回复解析`() {
        assertEquals(true, com.lvyoubao.app.data.VoicePolish.parseCompleteness("完整"))
        assertEquals(true, com.lvyoubao.app.data.VoicePolish.parseCompleteness(" 语义完整 "))
        assertEquals(false, com.lvyoubao.app.data.VoicePolish.parseCompleteness("不完整"))
        // 「不完整」优先于「完整」命中
        assertEquals(false, com.lvyoubao.app.data.VoicePolish.parseCompleteness("这句话不完整"))
        assertEquals(null, com.lvyoubao.app.data.VoicePolish.parseCompleteness("好的，这是一段话"))
        assertEquals(null, com.lvyoubao.app.data.VoicePolish.parseCompleteness(null))
    }
}
