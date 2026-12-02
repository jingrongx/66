package com.lvyoubao.app.data

/**
 * 「X 字怎么写 / X 的笔顺」本地意图识别：把句子里的目标字抽出来，交给笔顺卡。
 *
 * 只认 1~6 个汉字，宁可漏判（退回大模型正常回答）也不误判：
 * 「作文/简历/代码怎么写」这类不是问笔顺的常见搭配直接排除。
 */
object HanziIntent {

    private const val CJK_FIRST = 0x4E00
    private const val CJK_LAST = 0x9FFF
    private const val MAX_CHARS = 6

    private val BLACKLIST = setOf(
        "作文", "作业", "文章", "代码", "程序", "邮件", "报告", "日记", "论文",
        "简历", "情书", "东西", "汉字", "数字", "名字", "字", "字帖", "这", "那",
    )

    /** 目标里带这些词说明问的是「哪些字/几个字」，不是具体字的笔顺 */
    private val QUANTIFIER_HINTS = listOf("几个", "多少", "什么", "哪个", "一共", "共有", "这两", "那两")

    private val POLITE_PREFIX = Regex("^(请问|请告诉我|告诉我|帮我|我想知道|想知道|麻烦|请问一下)+")

    private val WRITE_WORD = "(?:怎么写|如何写|怎样写|写一下|写写|写个|笔顺|笔画顺序|笔画)"

    fun match(raw: String): List<String>? {
        var t = raw.trim()
            .trimEnd('。', '！', '!', '？', '?', '，', ',', '~', '～')
            .replace(" ", "")
            .replace("\u3000", "")
        t = t.replace(POLITE_PREFIX, "")
        if (t.isEmpty() || t.length > 30) return null

        val candidates = listOf(
            // 「赢」这个字一笔一画怎么写 / 福字怎么写 / 名字有幾筆
            Regex("^(.+?)(?:这|那)?(?:两个|几个|个|两)?字(?:一笔一[画笔划]|一笔一笔)?(?:怎么写|如何写|怎样写|写一下|的笔顺|的笔画顺序|的笔画|有几笔|有几画|有多少笔|多少画)(?:啊|呢|呀|吗)?$"),
            // 「赢」这个字笔顺 / 福字笔顺
            Regex("^(.+?)(?:这|那)?(?:两个|几个|个|两)?字(?:的)?(?:笔顺|笔画顺序|笔画)(?:是什么|怎么写)?(?:啊|呢|呀|吗)?$"),
            // 怎么写「你好」/ 写一下福字 / 写个福
            Regex("^(?:怎么写|如何写|怎样写|写一下|写写|写个)(.+?)(?:字)?(?:啊|呢|呀|吗)?$"),
            // 你好怎么写（不带「字」）
            Regex("^(.+?)(?:怎么写|如何写|怎样写)(?:啊|呢|呀|吗)?$"),
            // 福的笔顺 / 福笔顺
            Regex("^(.+?)(?:的)?(?:笔顺|笔画顺序)(?:是什么)?(?:啊|呢|呀|吗)?$"),
            // 一笔一画写「福」
            Regex("^一笔一[画笔划]写(.+?)(?:字)?(?:啊|呢|呀|吗)?$"),
        )

        for (re in candidates) {
            val m = re.find(t) ?: continue
            val target = clean(m.groupValues.getOrNull(1).orEmpty())
            if (target != null) return target.map { it.toString() }
        }
        return null
    }

    private fun clean(raw: String): String? {
        var s = raw
        // 引号/括号/标点都剥掉：『福』、「你好」、‘你’…
        s = s.replace(Regex("[\\s“”\"'‘’「」『』《》<>（）()\\[\\]{}，。！？、,.!?;；:：·]"), "")
        s = s.removePrefix("这个").removePrefix("那个").removePrefix("的")
        s = s.removePrefix("写")
        if (s in BLACKLIST) return null
        // 先把「这两个字/这几个字/两个/几个」这类量词尾巴剥掉，再判断是不是在问「哪些字」
        s = s
            .removeSuffix("这两个字").removeSuffix("这几个字")
            .removeSuffix("两个字").removeSuffix("几个字")
            .removeSuffix("这两个").removeSuffix("这几个")
            .removeSuffix("两个").removeSuffix("几个")
        if (s in BLACKLIST) return null
        // 「一共有几个字怎么写」这类问法不是问具体某个字：目标里带数量/疑问词就放给大模型
        if (QUANTIFIER_HINTS.any { s.contains(it) }) return null
        s = s
            .removeSuffix("的字").removeSuffix("字")
            .trim('的')
        if (s.isEmpty() || s.length > MAX_CHARS) return null
        if (s in BLACKLIST) return null
        if (!s.all { it.code in CJK_FIRST..CJK_LAST }) return null
        return s
    }
}
