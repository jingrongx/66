package com.lvyoubao.app

import com.lvyoubao.app.data.HanziGlyph
import com.lvyoubao.app.data.HanziStrokes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.util.zip.GZIPInputStream

/**
 * 内置笔顺数据（assets/hanzi 下的 .hzz gzip 分片）解析回归：
 * 直接读仓库里的分片，验证格式、笔画数、顺序名（含「横撇/横钩」「点2→点」两个消歧点）。
 */
class HanziStrokeDataTest {

    private fun shardText(char: String): String {
        val cp = char.codePointAt(0)
        val name = (cp and 0xFF).toString(16).padStart(2, '0') + ".hzz"
        val file = listOf(
            File("src/main/assets/hanzi/$name"),
            File("app/src/main/assets/hanzi/$name"),
        ).firstOrNull { it.exists() } ?: error("找不到分片 $name（单测工作目录不是 app 模块？）")
        return GZIPInputStream(FileInputStream(file)).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun glyph(char: String): HanziGlyph =
        HanziStrokes.findGlyph(shardText(char), char) ?: error("分片里没有 $char")

    @Test
    fun data_commonCharactersParseWithStrokeNames() {
        val ni = glyph("你")
        assertEquals(7, ni.strokes.size)
        assertEquals(
            listOf("撇", "竖", "撇", "横撇", "竖钩", "撇", "点"),
            ni.strokes.map { it.name },
        )
        assertTrue(ni.strokes.all { it.path.startsWith("M") && it.median.size >= 4 })

        // cnchar 的「点2」要归一成「点」
        assertEquals("点", glyph("火").strokes.first().name)
        // 同是字母 e：写=横钩，你=横撇，靠中线尾段长度区分
        assertEquals("横钩", glyph("写").strokes[1].name)
        assertEquals("横撇", glyph("你").strokes[3].name)
        assertEquals("横撇", glyph("好").strokes[3].name)
        // 笔画数多的字
        val ying = glyph("赢")
        assertEquals(17, ying.strokes.size)
        assertEquals("点", ying.strokes.last().name)
    }

    @Test
    fun data_mediansAndPathsAreWellFormed() {
        listOf("你", "好", "福", "春", "山", "水").forEach { ch ->
            val g = glyph(ch)
            assertNotNull(g)
            assertTrue("$ch 笔画为空", g.strokes.isNotEmpty())
            g.strokes.forEach { s ->
                assertTrue("$ch 中线不成对", s.median.isNotEmpty() && s.median.size % 2 == 0)
                assertTrue("$ch 笔画名缺失", s.name.isNotBlank())
            }
        }
    }

    @Test
    fun narration_readsEveryStrokeInOrder() {
        val glyph = HanziGlyph(
            char = "你",
            strokes = listOf(
                com.lvyoubao.app.data.HanziStroke("M 0 0", floatArrayOf(0f, 0f, 1f, 1f), "撇"),
                com.lvyoubao.app.data.HanziStroke("M 0 0", floatArrayOf(0f, 0f, 1f, 1f), "竖"),
            ),
        )
        assertEquals(
            "先写“你”字，共二画：第一笔，撇；第二笔，竖。",
            HanziStrokes.narration(listOf(glyph)),
        )
    }
}
