package com.lvyoubao.app.data

import android.content.Context
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.zip.GZIPInputStream

/**
 * 「这个字怎么写」笔顺卡：只持久化要展示的字，矢量/笔画名在渲染时按需从 assets 读取。
 *
 * 数据由 tools/gen_hanzi_stroke_data.js 生成（Make Me a Hanzi 轮廓 + cnchar 笔画名），
 * 按字形码点低 8 位分 256 个 gz 分片，每次只解压/扫描一个字所在分片，内存里 LRU 缓存最近用过的字。
 */
@kotlinx.serialization.Serializable
data class HanziCardData(
    val chars: List<String>,
    val unsupported: List<String> = emptyList(),
)

/** 单笔：svg 轮廓（1024 坐标系、y 向上）、中线折线（x0,y0,x1,y1...）、笔画名（横/竖撇/横折钩…） */
data class HanziStroke(
    val path: String,
    val median: FloatArray,
    val name: String,
)

data class HanziGlyph(
    val char: String,
    val strokes: List<HanziStroke>,
)

object HanziStrokes {

    private val cache = object : LruCache<String, HanziGlyph>(32) {}

    /** 并发去重：同一字同时被卡片和播报请求时只读一次资源 */
    private val lock = Mutex()

    suspend fun load(context: Context, char: String): HanziGlyph? = withContext(Dispatchers.IO) {
        cache.get(char)?.let { return@withContext it }
        lock.withLock {
            cache.get(char)?.let { return@withLock it }
            val glyph = runCatching { readFromAssets(context, char) }.getOrNull()
            glyph?.let { cache.put(char, it) }
            glyph
        }
    }

    suspend fun loadMany(context: Context, chars: List<String>): List<HanziGlyph> =
        chars.mapNotNull { load(context, it) }

    private fun readFromAssets(context: Context, char: String): HanziGlyph? {
        val cp = char.codePointAt(0)
        val shard = (cp and 0xFF).toString(16).padStart(2, '0') + ".hz.gz"
        val text = context.assets.open("hanzi/$shard").use { raw ->
            GZIPInputStream(raw).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        return findGlyph(text, char)
    }

    /** 在一个分片文本里定位并解析指定字（单测可直接喂 assets 里的分片） */
    internal fun findGlyph(shardText: String, char: String): HanziGlyph? {
        for (line in shardText.lineSequence()) {
            if (line.length > char.length &&
                line.startsWith(char) &&
                line[char.length] == '\t'
            ) {
                return parseLine(char, line)
            }
        }
        return null
    }

    private fun parseLine(char: String, line: String): HanziGlyph? {
        val parts = line.split('\t')
        val n = parts.getOrNull(1)?.toIntOrNull() ?: return null
        if (n <= 0 || parts.size < 2 + n * 2 + 1) return null
        val names = parts[2 + n * 2].split(',')
        if (names.size != n) return null
        val strokes = ArrayList<HanziStroke>(n)
        for (i in 0 until n) {
            val path = parts[2 + i]
            val median = parts[2 + n + i]
                .trim()
                .split(' ')
                .flatMap { it.split(',') }
                .mapNotNull { it.toFloatOrNull() }
                .toFloatArray()
            if (path.isBlank() || median.size < 2 || median.size % 2 != 0) return null
            strokes.add(HanziStroke(path = path, median = median, name = names[i]))
        }
        return HanziGlyph(char = char, strokes = strokes)
    }

    /** 一二三…二十（笔画序号播报用，超过 99 直接阿拉伯数字） */
    fun chineseNumber(n: Int): String {
        if (n <= 0) return "零"
        if (n >= 100) return n.toString()
        val digits = "零一二三四五六七八九"
        return when {
            n < 10 -> digits[n].toString()
            n == 10 -> "十"
            n < 20 -> "十" + digits[n % 10]
            n % 10 == 0 -> digits[n / 10] + "十"
            else -> digits[n / 10] + "十" + digits[n % 10]
        }
    }

    /**
     * 语音播报稿：逐字、逐笔念出来，例如：
     * 「"你"字共七画：第一笔，撇；第二笔，竖；……。再看"好"字，共六画：……。」
     */
    fun narration(glyphs: List<HanziGlyph>): String = buildString {
        glyphs.forEachIndexed { idx, glyph ->
            if (idx > 0) append("。")
            append(if (idx == 0) "先写" else "再看")
            append("“${glyph.char}”字，共${chineseNumber(glyph.strokes.size)}画：")
            glyph.strokes.forEachIndexed { i, stroke ->
                if (i > 0) append("；")
                append("第${chineseNumber(i + 1)}笔，${stroke.name}")
            }
        }
        append("。")
    }
}
