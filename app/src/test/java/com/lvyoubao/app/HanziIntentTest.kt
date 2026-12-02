package com.lvyoubao.app

import com.lvyoubao.app.data.HanziIntent
import com.lvyoubao.app.data.HanziStrokes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [HanziIntent] / [HanziStrokes] 纯逻辑单测：笔顺问法抽取 + 笔画序号中文读法。 */
class HanziIntentTest {

    @Test
    fun match_commonAskPhrasings() {
        assertEquals(listOf("福"), HanziIntent.match("“福”字怎么写"))
        assertEquals(listOf("福"), HanziIntent.match("福字怎么写？"))
        assertEquals(listOf("你", "好"), HanziIntent.match("你好怎么写"))
        assertEquals(listOf("你", "好"), HanziIntent.match("你好这两个字怎么写"))
        assertEquals(listOf("你", "好"), HanziIntent.match("你好这几个字怎么写"))
        assertEquals(listOf("赢"), HanziIntent.match("赢这个字一笔一画怎么写"))
        assertEquals(listOf("春"), HanziIntent.match("请告诉我「春」字的笔顺"))
        assertEquals(listOf("山", "水"), HanziIntent.match("写一下‘山水’这两个字"))
        assertEquals(listOf("福"), HanziIntent.match("福字有几笔"))
        assertEquals(listOf("福"), HanziIntent.match("一笔一画写福"))
        assertEquals(listOf("永"), HanziIntent.match("永的笔画顺序"))
    }

    @Test
    fun match_rejectsNonStrokeQuestions() {
        // 这些「怎么写」不是问笔顺，必须放给大模型
        assertNull(HanziIntent.match("作文怎么写"))
        assertNull(HanziIntent.match("简历怎么写"))
        assertNull(HanziIntent.match("代码怎么写"))
        assertNull(HanziIntent.match("这个字怎么写"))
        assertNull(HanziIntent.match("今天天气怎么样"))
        assertNull(HanziIntent.match("hello 怎么写"))
        assertNull(HanziIntent.match("一共有几个字怎么写"))
    }

    @Test
    fun chineseNumber_readsStrokeOrdinals() {
        assertEquals("一", HanziStrokes.chineseNumber(1))
        assertEquals("七", HanziStrokes.chineseNumber(7))
        assertEquals("十", HanziStrokes.chineseNumber(10))
        assertEquals("十七", HanziStrokes.chineseNumber(17))
        assertEquals("二十", HanziStrokes.chineseNumber(20))
    }
}
