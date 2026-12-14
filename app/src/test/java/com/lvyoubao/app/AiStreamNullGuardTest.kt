package com.lvyoubao.app

import com.lvyoubao.app.data.AiClient
import com.lvyoubao.app.data.AiSettings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.123 回归：服务商流里的 JSON null 不许变成文字。
 *
 * 真机现象（2026-12-14，机器人 v0.9.122）：回答开头多出「null」——「null你好呀，我在呢～」，还被 TTS 念了出来。
 * 根因是 DeepSeek 思考模式的流里 `"content": null` 被 `(as? JsonPrimitive)?.content` 读成了字面量 "null"
 * （kotlinx 的 JsonNull 也是 JsonPrimitive）。下面的行都是 PC 直连抓到的真实形状。
 */
class AiStreamNullGuardTest {

    /** 拼一行流式 data 载荷，字段布局照抄 DeepSeek 真实响应 */
    private fun chunk(delta: String, finish: String? = null, extra: String = ""): String =
        """{"id":"c","object":"chat.completion.chunk","created":1,"model":"deepseek-flash",""" +
            """"system_fingerprint":"fp","choices":[{"index":0,"delta":$delta,"logprobs":null,""" +
            """"finish_reason":${finish?.let { "\"$it\"" } ?: "null"}}]$extra}"""

    // ---------- parseStreamLine：流式一行 ----------

    @Test
    fun thinkingStreamNeverLeaksNullIntoText() {
        // 思考模式：开头块和每个思考增量都带 "content": null，每个正文增量都带 "reasoning_content": null
        val lines = listOf(
            chunk("""{"role":"assistant","content":null,"reasoning_content":""}"""),
            chunk("""{"content":null,"reasoning_content":"The user"}"""),
            chunk("""{"content":null,"reasoning_content":" said "}"""),
            chunk("""{"content":"你好","reasoning_content":null}"""),
            chunk("""{"content":"呀，我在呢～","reasoning_content":null}"""),
            chunk("""{"content":"","reasoning_content":null,"title":"你好问候"}""", finish = "stop",
                extra = ""","usage":{"completion_tokens_details":{"reasoning_tokens":2}}"""),
        )
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val titles = mutableListOf<String>()
        for (line in lines) {
            val ev = AiClient.parseStreamLine(line)!!
            ev.content?.let { text.append(it) }
            ev.reasoning?.let { reasoning.append(it) }
            ev.title?.let { titles += it }
        }
        assertEquals("你好呀，我在呢～", text.toString())
        assertEquals("The user said ", reasoning.toString())
        assertEquals(listOf("你好问候"), titles)
    }

    @Test
    fun openingChunkWithoutReasoningStaysSilent() {
        // 真机上漏出单个 null 的那一轮：模型开了思考但一个思考增量都没吐，全流只有开头块带 "content": null
        val opening = AiClient.parseStreamLine(chunk("""{"role":"assistant","content":null,"reasoning_content":""}"""))!!
        assertNull(opening.content)
        assertNull(opening.reasoning)
        val first = AiClient.parseStreamLine(chunk("""{"content":"你好","reasoning_content":null}"""))!!
        assertEquals("你好", first.content)
        assertNull(first.reasoning)
    }

    @Test
    fun nonThinkingStreamIsUnchanged() {
        assertNull(AiClient.parseStreamLine(chunk("""{"role":"assistant","content":""}"""))!!.content)
        assertEquals("你好", AiClient.parseStreamLine(chunk("""{"content":"你好"}"""))!!.content)
    }

    @Test
    fun unparseableOrIrrelevantLinesAreSkipped() {
        assertNull(AiClient.parseStreamLine("not json"))
        assertNull(AiClient.parseStreamLine("""{"usage":{}}"""))
        assertNull(AiClient.parseStreamLine("""{"choices":[]}"""))
        assertNull(AiClient.parseStreamLine("""{"choices":[{"index":0,"delta":null}]}"""))
    }

    @Test
    fun toolCallNullFieldsAreNotReadAsText() {
        val delta = """{"role":"assistant","content":null,""" +
            """"tool_calls":[{"index":0,"id":"call_1","type":"function",""" +
            """"function":{"name":"search_poi","arguments":null}}]}"""
        val ev = AiClient.parseStreamLine(chunk(delta))!!
        assertNull(ev.content)
        val tc = ev.toolCalls.single()
        assertEquals(0, tc.index)
        assertEquals("call_1", tc.id)
        assertEquals("search_poi", tc.name)
        assertEquals("", tc.arguments)
    }

    @Test
    fun refusalNeedsARealRefusalField() {
        // "refusal": null 是「没有拒答」，以前会被读成非空的 "null" 而整轮判成风控拒答
        assertFalse(AiClient.parseStreamLine(chunk("""{"content":"你好","refusal":null}"""))!!.refused)
        assertTrue(AiClient.parseStreamLine(chunk("""{"content":"","refusal":null}""", finish = "refusal"))!!.refused)
        assertTrue(AiClient.parseStreamLine(chunk("""{"content":"","refusal":"不能回答"}"""))!!.refused)
    }

    @Test
    fun serverToolUseIsCountedFromUsage() {
        val ev = AiClient.parseStreamLine(
            chunk("""{"content":""}""", finish = "stop",
                extra = ""","usage":{"server_tool_use":{"tool_search":2,"tool_fetch":null,"tool_image_search":0}}"""),
        )!!
        assertArrayEquals(intArrayOf(2, 0, 0), ev.serverToolUse)
    }

    // ---------- AnswerFieldStreamer：流式剥壳 ----------

    private fun stream(vararg deltas: String): String {
        val out = StringBuilder()
        val streamer = AiClient.AnswerFieldStreamer { out.append(it) }
        deltas.forEach { streamer.feed(it) }
        return out.toString()
    }

    @Test
    fun plainTextStreamsVerbatimFromTheFirstChar() {
        assertEquals("你好呀，我在呢～", stream("你好", "呀，", "我在呢～"))
    }

    @Test
    fun wordsStartingLikeNullAreNeitherHeldNorStripped() {
        // 以前把 n/nu/nul… 当成「连吐 null」的前缀押住，连排的还要整段替换；现在正文原样流
        assertEquals("no problem", stream("n", "o ", "problem"))
        assertEquals("null 是编程里的空值", stream("null ", "是编程里的空值"))
    }

    @Test
    fun jsonEnvelopeStreamsOnlyTheAnswerValue() {
        assertEquals("今天晴天。", stream("""{"answer":"今""", """天晴天。","steps":["a"],""", """"action":null}"""))
    }

    @Test
    fun envelopeHeadWithoutBraceIsNotSpoken() {
        assertEquals("你好呀", stream("ans", "wer:", "你好呀"))
        assertEquals("你好呀", stream("\"answer\":", "\"你好呀\""))
    }

    @Test
    fun fencedPlainTextKeepsItsFirstCharacters() {
        // 以前拿整段（含 ``` 围栏）清洗、却按原文下标截取：围栏被清掉后下标错位，开头「你好呀」被吞掉
        assertEquals("你好呀，我在呢～", stream("``", "`json\n你好呀，我在呢～"))
    }

    @Test
    fun textToolCallIsSuppressed() {
        assertEquals("", stream("<tool_", "search>deepseek_web_search</tool_search>"))
    }

    // ---------- parseReply：终稿 ----------

    private fun reply(content: String) = AiClient(AiSettings()).parseReply(content)

    @Test
    fun plainTextAnswerIsKeptVerbatim() {
        assertEquals("你好呀，我在呢～", reply("你好呀，我在呢～").answer)
        // 正文里的 null 是模型自己写的字（比如解释编程概念），不再被当成退化输出剥掉
        assertEquals("null 表示空值。", reply("null 表示空值。").answer)
    }

    @Test
    fun jsonEnvelopeIsParsed() {
        val r = reply("""{"answer":"今天晴天。","steps":[],"action":null}""")
        assertEquals("今天晴天。", r.answer)
        assertNull(r.action)
    }

    @Test
    fun blankAnswerBecomesHonestRetryHint() {
        assertEquals(AiClient.DEGENERATE_ANSWER, reply("   ").answer)
        assertEquals(AiClient.DEGENERATE_ANSWER, reply("<tool_call>deepseek_web_search</tool_call>{\"query\":\"x\"}").answer)
    }
}
