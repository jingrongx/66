package com.lvyoubao.app.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/** 可选难度档与学科范围：出题提示词和设置界面共用同一份清单 */
object KidQuizCatalog {
    data class Stage(val id: String, val label: String, val desc: String, val prompt: String)

    val stages = listOf(
        Stage("preschool", "学龄前 4-6 岁", "认字、数数、常识，题目和选项都极短", "学龄前儿童（4-6岁），只考认字、组词、10以内数数和日常常识"),
        Stage("lower", "小学低年级", "一年级到三年级，课本里的基础题", "小学低年级（1-3年级），课本基础难度"),
        Stage("higher", "小学高年级", "四年级到六年级，开始有理解与推理", "小学高年级（4-6年级），需要有简单理解和推理"),
        Stage("middle", "初中", "数学、物理、语文等初中知识点", "初中生，初中课程标准难度"),
        Stage("high", "高中", "高考难度的知识题", "高中生，高考难度"),
        Stage("college", "大学", "大学通识与专业基础课", "大学生，大学通识或专业基础课难度"),
        Stage("pro", "专业 / 博士", "专业领域的深入问题，适合成人挑战", "研究生或专业从业者，博士级专业深度"),
    )

    fun stage(id: String): Stage = stages.find { it.id == id } ?: stages[0]

    val subjects = listOf(
        "语文", "数学", "英语", "科学常识", "历史", "地理", "艺术音乐", "生活常识",
        "易经", "道家国学", "中医", "航空航天", "经济外贸", "语言学", "编程与人工智能", "体育",
    )
}

/**
 * 边聊边学：本地题库 + 闯关状态机（难度与学科由调用方注入提示词控制）。
 *
 * 设计取舍：
 * - 题目固定 2 选 1，孩子说「第一个 / 第二个」或选项本身都算，识别错一两个字也能过；
 * - 出题、判题、鼓励全在本机完成，不额外烧模型 token，也不被大模型「忘掉规则」影响；
 * - 答错不解锁：继续问同一题给提示，连错 3 次公布答案并要求孩子复述一遍，才算过关。
 */
data class KidQuestion(
    val category: String,
    val prompt: String,
    val options: List<String>,
    val answerIndex: Int,
    val hint: String,
) {
    val answer: String get() = options[answerIndex]

    /** 语音播报全文：题目 + 两个选项 + 作答方式（孩子不用记规则） */
    val spoken: String
        get() = "小考考你。$prompt 第一个，${options[0]}；第二个，${options[1]}。说第一个或者第二个。"
}

/** 界面卡片快照 */
data class KidQuizUi(
    val category: String,
    val prompt: String,
    val options: List<String>,
    val stars: Int,
    val feedback: String? = null,
    val correct: Boolean = false,
    val tries: Int = 0,
    /** 答对后的完成态：UI 显示祝贺卡片，[KidAnswerResult.dismissAfterMs] 后自动消失 */
    val done: Boolean = false,
    /** 大模型判题中：UI 显示「老师想想…」，禁用按钮防重复提交 */
    val thinking: Boolean = false,
    /** 求助完成态：老师已讲解但本次不得分 */
    val helped: Boolean = false,
)

/** 一次作答的结果 */
data class KidAnswerResult(
    val ui: KidQuizUi,
    val correct: Boolean,
    /** 该说什么（播报给孩子的反馈） */
    val spoken: String,
    /** 播报完成后延迟多少毫秒清除卡片；0 表示保留（答错要继续答题） */
    val dismissAfterMs: Long = 0L,
)

/** 播报这句话大概要多久，用它圈出「自述回声窗口」，避免把自己的念题当成孩子的回答 */
fun kidSpeechDurationMs(text: String): Long = 400L + text.length * 260L

object KidQuizBank {

    private val questions = listOf(
        // ---------- 组词 ----------
        KidQuestion("组词", "「大」可以组成哪个词？", listOf("大象", "天空"), 0, "大加象，就是大象呀"),
        KidQuestion("组词", "「日」和「月」合起来是什么字？", listOf("明", "朋"), 0, "太阳加月亮，亮堂堂的明"),
        KidQuestion("组词", "两个「木」合起来是什么字？", listOf("林", "森"), 0, "两棵树是树林的林"),
        KidQuestion("组词", "「小」可以组成哪个词？", listOf("小草", "火车"), 0, "小小的草，就是小草"),
        KidQuestion("组词", "「水」可以组成哪个词？", listOf("水果", "书包"), 0, "水加果，就是水果"),
        KidQuestion("组词", "「花」可以组成哪个词？", listOf("花朵", "汽车"), 0, "花开出来的是花朵"),
        KidQuestion("组词", "「火」可以组成哪个词？", listOf("火车", "月亮"), 0, "火加车，就是火车"),
        KidQuestion("组词", "三个「木」合起来是什么字？", listOf("森", "林"), 0, "三棵树是森林的森"),

        // ---------- 语文 ----------
        KidQuestion("语文", "「大」的反义词是哪个？", listOf("小", "多"), 0, "大大的反义词是小小的"),
        KidQuestion("语文", "「上」的反义词是哪个？", listOf("下", "左"), 0, "上面对着下面"),
        KidQuestion("语文", "「白」的反义词是哪个？", listOf("黑", "红"), 0, "白天和黑夜的白对黑"),
        KidQuestion("语文", "「多」的反义词是哪个？", listOf("少", "高"), 0, "多对少，少的那个"),
        KidQuestion("语文", "「前」的反义词是哪个？", listOf("后", "右"), 0, "前面后面，一对反义词"),
        KidQuestion("语文", "一头什么？", listOf("牛", "鱼"), 0, "牛用「头」来数：一头牛"),
        KidQuestion("语文", "一只什么？", listOf("小鸟", "大树"), 0, "小鸟用「只」来数：一只小鸟"),
        KidQuestion("语文", "「人」字有几笔？", listOf("两笔", "三笔"), 0, "先撇后捺，一共两笔"),
        KidQuestion("语文", "「口」字有几笔？", listOf("三笔", "四笔"), 0, "左边一竖，上面一横折，下面一横，三笔"),

        // ---------- 数学（10 以内） ----------
        KidQuestion("数学", "1 加 1 等于几？", listOf("2", "3"), 0, "一个加一个，一共两个"),
        KidQuestion("数学", "2 加 3 等于几？", listOf("5", "4"), 0, "数一数：三、四、五"),
        KidQuestion("数学", "3 加 4 等于几？", listOf("7", "6"), 0, "三加四，数到七"),
        KidQuestion("数学", "5 加 2 等于几？", listOf("7", "8"), 0, "五个再加两个，是七个"),
        KidQuestion("数学", "6 加 2 等于几？", listOf("8", "7"), 0, "六后面数两个：七、八"),
        KidQuestion("数学", "4 加 4 等于几？", listOf("8", "9"), 0, "四个加四个，一共八个"),
        KidQuestion("数学", "5 减 2 等于几？", listOf("3", "4"), 0, "五个拿走两个，剩三个"),
        KidQuestion("数学", "7 减 3 等于几？", listOf("4", "5"), 0, "七减三，数回来是四"),
        KidQuestion("数学", "10 减 4 等于几？", listOf("6", "7"), 0, "十个分走四个，还剩六个"),
        KidQuestion("数学", "9 减 1 等于几？", listOf("8", "7"), 0, "九个拿走一个，剩八个"),
        KidQuestion("数学", "数一数：1、2、3、4，一共几个？", listOf("4", "5"), 0, "数到四是四个"),
        KidQuestion("数学", "一只手有几根手指？", listOf("5", "4"), 0, "一根大拇指加四根，一共五根"),

        // ---------- 英语 ----------
        KidQuestion("英语", "苹果的英语怎么说？", listOf("apple", "banana"), 0, "苹果是 apple，香蕉是 banana"),
        KidQuestion("英语", "猫的英语怎么说？", listOf("cat", "dog"), 0, "小猫是 cat，小狗是 dog"),
        KidQuestion("英语", "红色的英语怎么说？", listOf("red", "blue"), 0, "红色 red，蓝色 blue"),
        KidQuestion("英语", "汽车的英语怎么说？", listOf("car", "bus"), 0, "小汽车是 car，公交车是 bus"),
        KidQuestion("英语", "书的英语怎么说？", listOf("book", "bag"), 0, "书是 book，书包是 bag"),
        KidQuestion("英语", "你好用英语怎么说？", listOf("hello", "bye"), 0, "见面说 hello，再见说 bye"),
        KidQuestion("英语", "香蕉的英语怎么说？", listOf("banana", "apple"), 0, "香蕉是 banana"),
        KidQuestion("英语", "小狗的英语怎么说？", listOf("dog", "cat"), 0, "小狗是 dog"),
        KidQuestion("英语", "蓝色的英语怎么说？", listOf("blue", "red"), 0, "蓝色 blue，红色 red"),
        KidQuestion("英语", "牛奶的英语怎么说？", listOf("milk", "water"), 0, "牛奶是 milk，水是 water"),
    )

    fun random(avoidPrompt: String? = null): KidQuestion = random(listOfNotNull(avoidPrompt))

    /** 多个已出过的题一起排除；全被排除时退回全库（题库比去重记忆小，不能无题可出） */
    fun random(avoidPrompts: Collection<String?>): KidQuestion {
        val avoid = avoidPrompts.filterNotNull().filter { it.isNotBlank() }.toSet()
        val pool = questions.filterNot { it.prompt in avoid }.ifEmpty { questions }
        val q = pool.random()
        // 一半概率颠倒选项，避免孩子发现「永远选第一个」的捷径
        return if (Math.random() < 0.5) {
            q.copy(options = q.options.reversed(), answerIndex = 1 - q.answerIndex)
        } else q
    }
}

object KidQuizJudge {

    private val cnDigit = mapOf(
        '零' to '0', '〇' to '0', '一' to '1', '二' to '2', '两' to '2', '三' to '3',
        '四' to '4', '五' to '5', '六' to '6', '七' to '7', '八' to '8', '九' to '9',
    )

    /** 中文数字/大小写/口语标点都抹平；「十」按 10 处理 */
    private fun normalize(s: String): String = buildString {
        for (ch in s.lowercase()) {
            when {
                ch == '十' -> append("10")
                ch in cnDigit -> append(cnDigit[ch])
                ch.isLetterOrDigit() -> append(ch)
            }
        }
    }

    /**
     * 强序号：必须带明确的「第 / 个 / 选 / 前 / 后 / A / B」标志，
     * 单独的「一 / 二 / 1 / 2」不算（数学题里那是答案数字）。
     * 真机 ASR 常把「第一个」听成「第1个」「第l个」，所以数字和 l 都认。
     */
    private fun strongOptionIndex(text: String): Int? {
        val s = text.trim().lowercase().replace(Regex("\\s"), "")
        val first = listOf(
            "第一个", "第1个", "第l个", "第一选项", "第一个选项", "第1选项", "选第一个", "选第1个",
            "选一", "选1", "第一", "第1", "前那个", "前面那个", "前一个", "前面", "上那个", "上面那个",
        )
        val second = listOf(
            "第二个", "第2个", "第l二个", "第二项", "第二选项", "第二个选项", "第2选项", "选第二个", "选第2个",
            "选二", "选两", "选2", "第二", "第2", "后那个", "后面那个", "后一个", "后面", "下那个", "下面那个",
        )
        if (first.any { s.contains(it) }) return 0
        if (second.any { s.contains(it) }) return 1
        // A / B 只能在整句很短时认，避免把英文单词里的字母当成序号
        if (s.length <= 4 && (s == "a" || s == "选a" || s == "甲")) return 0
        if (s.length <= 4 && (s == "b" || s == "选b" || s == "乙")) return 1
        return null
    }

    /** 弱序号：「一 / 二 / 1 / 2 / A / B」单独说；数学题禁用，防止把答案数字当选项 */
    private fun weakOptionIndex(text: String): Int? = when (text.trim().lowercase()) {
        "一", "1", "a", "甲" -> 0
        "二", "两", "2", "b", "乙" -> 1
        else -> null
    }

    /** 英文题 ASR 常出中文名或音译，按语义放行，别因为听不准就卡住孩子 */
    private val englishAliases = mapOf(
        "apple" to listOf("苹果", "阿剖", "艾泡"),
        "banana" to listOf("香蕉"),
        "cat" to listOf("猫", "凯特"),
        "dog" to listOf("狗", "道格"),
        "red" to listOf("红色", "瑞德"),
        "blue" to listOf("蓝色", "布鲁"),
        "car" to listOf("汽车", "小车", "卡"),
        "bus" to listOf("公交", "巴士"),
        "book" to listOf("书", "布克"),
        "bag" to listOf("书包", "拜格"),
        "hello" to listOf("你好", "哈喽"),
        "bye" to listOf("再见", "拜拜"),
        "milk" to listOf("牛奶", "迈克"),
        "water" to listOf("水", "沃特"),
    )

    private fun aliasMatches(question: KidQuestion, raw: String): Boolean? {
        if (question.category != "英语") return null
        val answerHit = englishAliases[question.answer.lowercase()]?.any { raw.contains(it) } == true
        val wrong = question.options[1 - question.answerIndex]
        val wrongHit = englishAliases[wrong.lowercase()]?.any { raw.contains(it) } == true
        return when {
            answerHit && !wrongHit -> true
            wrongHit && !answerHit -> false
            else -> null
        }
    }

    fun isCorrect(question: KidQuestion, spoken: String): Boolean {
        val raw = spoken.trim()
        if (raw.isBlank()) return false

        // 1）显式序号最可靠：「第1个」「第二个」「A」「后面那个」——先判，避免数学题答案数字被当序号
        strongOptionIndex(raw)?.let { return it == question.answerIndex }

        val said = normalize(raw)
        val answer = normalize(question.answer)
        if (said.isBlank() || answer.isBlank()) return false
        // 2）直接说答案：中文数字/阿拉伯数字/英文大小写已抹平，允许「是五啊」「等于5」这类口语尾巴
        if (said == answer) return true
        if (said.length <= answer.length + 2 && said.contains(answer)) return true
        aliasMatches(question, raw)?.let { return it }

        // 3）数学题：从口语里抠出最后出现的数字，「等于五啊」也能对上
        if (question.category == "数学") {
            val numbers = Regex("\\d+").findAll(said).map { it.value }.toList()
            if (numbers.isNotEmpty() && numbers.last() == answer) return true
            // 纯数字回答不按弱序号判：「二」是数字 2，不是「第二个选项」
            if (raw.all { it.isDigit() || it in cnDigit || it == '十' || it.isWhitespace() }) return false
        }

        // 4）其余按「一 / 二 / A / B」兜底
        weakOptionIndex(raw)?.let { return it == question.answerIndex }
        return false
    }
}

/**
 * 闯关状态机。每 [every] 轮正常聊天插一题；答题期间 [awaiting]=true，调用方必须拦住聊天。
 *
 * 出题 / 判题是可注入的「大脑」：默认本地题库 + 规则判题；通话层注入大模型版本，
 * 状态机本身（轮次、星星、锁聊、连错公布答案）与大脑无关，换大脑不影响规则。
 */
class KidQuizEngine(
    private val every: Int = 3,
    private val newQuestion: suspend (avoidPrompt: String?) -> KidQuestion = { KidQuizBank.random(it) },
    private val judge: suspend (question: KidQuestion, spoken: String) -> Boolean =
        { q, s -> KidQuizJudge.isCorrect(q, s) },
    private val explain: suspend (question: KidQuestion) -> String = { q ->
        "正确答案是${q.answer}。${q.hint}"
    },
    /** 答错后的升级引导（第 2 次错起）：只引导思考，绝不许说出答案；返回 null 走本地提示 */
    private val guide: suspend (question: KidQuestion, tries: Int) -> String? = { _, _ -> null },
) {
    companion object {
        /** 说出这些是明确放弃、请老师解答（不得分，AI 会公布答案）；「答案是5」不算 */
        private val HELP_PHRASES = listOf(
            "我不知道", "不知道", "我不会", "不会做", "答不出来", "想不出来", "实在想不出",
            "告诉我答案", "你告诉我", "你说答案", "答案是什么", "求助", "帮帮我", "跳过",
            "没头绪", "想不起来", "老师你回答",
        )

        /** 「看不懂题目」不是放弃，是没听懂题：重念一遍并引导，不算答错、绝不公布答案 */
        private val QUESTION_HELP_PHRASES = listOf(
            "看不懂", "没看懂", "没听懂", "听不懂", "不明白", "什么意思", "题目是什么",
            "再念一遍", "再说一遍", "再说一次", "再读一遍", "没听清", "没看清",
        )
    }

    /** 求助意图本地识别（限短句）：长句里偶现「不知道」不判求助，口播和点按钮走同一条不得分的讲解通道 */
    fun isHelpRequest(text: String): Boolean {
        val s = text.trim()
        return s.isNotBlank() && s.length <= 10 && HELP_PHRASES.any { s.contains(it) }
    }

    /** 「看不懂题目 / 再念一遍」识别：走重念引导，不消耗答题机会 */
    fun isQuestionHelp(text: String): Boolean {
        val s = text.trim()
        return s.isNotBlank() && QUESTION_HELP_PHRASES.any { s.contains(it) }
    }

    private var rounds = 0
    private var question: KidQuestion? = null
    /** 刚答完的那道题：完成态卡片仍显示它，而不是随机抽一道新题 */
    private var lastQuestion: KidQuestion? = null
    private var lastPrompt: String? = null
    private var tries = 0
    private var starCount = 0

    /** 后台预热下一题的讲解：出题时就让 AI 写好「为什么」，答对瞬间直接念，不再等 8 秒 */
    private val explainScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val explanations = ConcurrentHashMap<String, String>()

    /** 预生成的下一题：AI 出题要 1~8 秒，提前备好才能在播报结束的瞬间出题 */
    private var pregen: KidQuestion? = null
    /** 出题生成中（1~8 秒窗口）：这期间孩子的语音先缓存，不许当聊天提问发出去 */
    @Volatile private var pendingQuiz = false
    /** 出题生成期间孩子抢说的话：题目就绪、念完题后自动当答案判 */
    private var stashedAnswer: String? = null

    val awaiting: Boolean get() = question != null
    /** 出题生成中：调用方必须拦截这段语音（既不当提问也不判题，先缓存） */
    val pending: Boolean get() = pendingQuiz
    val stars: Int get() = starCount
    /** 仅供本地测试断言用；界面只拿 [KidQuizUi]，看不到答案 */
    internal val currentQuestion: KidQuestion? get() = question

    /** 只读判断：下一轮普通聊天就该出题了吗？调用方据此提前预生成 */
    fun quizDue(): Boolean = !awaiting && !pendingQuiz && rounds + 1 >= every.coerceAtLeast(1)

    /** 通话空闲时预生成下一题（幂等，不到点不浪费）；触发点直接取用，零延迟 */
    suspend fun pregenerate() {
        if (pregen != null || awaiting || pendingQuiz || !quizDue()) return
        val avoid = (KidQuizHistory.recent() + listOfNotNull(lastPrompt)).distinct()
        pregen = runCatching { newQuestion(avoid.joinToString("\n")) }.getOrNull() ?: return
        LogStore.log("kid-quiz", "预生成下一题就绪：${pregen?.category} · ${pregen?.prompt}")
        pregen?.let { warmExplanation(it) }
    }

    /** 出题时就异步备好讲解，不占用出题/念题这条关键路径（AI 讲解失败也无妨，本地提示兜底） */
    private fun warmExplanation(q: KidQuestion) {
        if (q.prompt.isBlank() || explanations.containsKey(q.prompt)) return
        explainScope.launch {
            runCatching { explain(q) }.getOrNull()
                ?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", true) }
                ?.let { explanations.putIfAbsent(q.prompt, shortenExplanation(it)) }
        }
    }

    /** 出题生成期间孩子抢说的话：缓存起来，题目念完后自动判 */
    fun stashAnswer(text: String) {
        stashedAnswer = text.trim().takeIf { it.isNotBlank() } ?: return
    }

    /** 取走抢答缓存（取出即清空）；null 表示没有 */
    fun takeStashedAnswer(): String? = stashedAnswer.also { stashedAnswer = null }

    /** 一轮正常聊天结束后调用：到点出题并返回卡片，否则 null */
    suspend fun onChatTurn(): KidQuizUi? {
        if (awaiting || pendingQuiz) return null
        rounds++
        if (rounds < every.coerceAtLeast(1)) return null
        rounds = 0
        tries = 0
        // 从这一刻起锁住：生成期间（AI 出题 1~8 秒）孩子的语音不许漏给聊天链路
        pendingQuiz = true
        val avoid = (KidQuizHistory.recent() + listOfNotNull(lastPrompt)).distinct()
        val q = try {
            pregen ?: newQuestion(avoid.joinToString("\n")) ?: KidQuizBank.random(avoid)
        } catch (_: Exception) {
            KidQuizBank.random(avoid)
        } finally {
            pendingQuiz = false
        }
        pregen = null
        lastPrompt = q.prompt
        // 落盘：下次通话、另一个模式都不再抽到这道题
        KidQuizHistory.remember(q.prompt)
        warmExplanation(q)
        question = q
        lastQuestion = q
        return snapshot()
    }

    fun current(): KidQuizUi? = question?.let { snapshot() }

    /**
     * 孩子作答。答错保持锁聊并给引导提示（不说答案）；
     * 说「看不懂题目」则重念一遍题并引导；只有明确求助才由老师公布答案（不得分）。
     *
     * 「第一个 / 第二个」这类强序号本地秒判，不等大模型（1~6 秒的等待就是「说第一个半天没反应」）。
     */
    suspend fun submit(text: String): KidAnswerResult {
        val q = question ?: return KidAnswerResult(snapshotSafe(), false, "现在没有题目，我们继续聊天吧。")
        // 「看不懂 / 没听懂 / 再念一遍」：重念题目并给引导，不算答错、不公布答案、不加 tries
        if (isQuestionHelp(text)) {
            val spoken = "没关系，老师再说一遍。${q.spoken} ${hintForSpeech(q)}。"
            return KidAnswerResult(snapshot(feedback = hintForCard(q)), false, spoken)
        }
        // 本地规则先判（强序号/答案直说，毫秒级）；没判出来才问大模型（口语宽容）
        val correct = KidQuizJudge.isCorrect(q, text) ||
            runCatching { judge(q, text) }.getOrDefault(false)
        if (correct) {
            starCount++
            question = null
            // 答对要趁热讲一遍为什么，才叫「边聊边学」。讲解在出题时就预热好了，
            // 零等待；AI 那条没回来就用本地提示，绝不让孩子对着空卡片干等。
            val why = explanationFor(q)
            val praise = "答对啦！真棒，得到一颗星。$why 我们接着聊。"
            // 完成态卡片沿用刚答对的题，卡片上也把讲解写出来，耳朵+眼睛双通道加深印象
            return KidAnswerResult(
                snapshot(feedback = "答对啦，得到一颗星！$why", correct = true, done = true),
                true,
                praise,
                dismissAfterMs = kidSpeechDurationMs(praise) + 600L,
            )
        }

        // 答错：永远只引导、不公布答案。第 2 次错起交给 AI 升级引导（更具体但仍不漏答案）
        tries++
        val guided = if (tries >= 2) runCatching { guide(q, tries) }.getOrNull() else null
        val spoken = if (guided != null) {
            " $guided 说第一个或者第二个。"
        } else {
            "${hintForSpeech(q)}。再想想，${q.spoken}"
        }
        return KidAnswerResult(
            snapshot(feedback = guided ?: hintForCard(q)),
            false,
            spoken,
        )
    }

    /** 答对后的讲解：AI 预热的版本优先，否则用题目自带的理由，最后才用通用句式兜底 */
    private fun explanationFor(q: KidQuestion): String {
        explanations[q.prompt]?.let { if (it.isNotBlank()) return shortenExplanation(it) }
        val hint = q.hint.trim()
        if (hint.isNotBlank() &&
            hint != "听老师把题目再念一遍，慢慢想" &&
            hint != "再想想哦，你一定可以的"
        ) return shortenExplanation(hint)
        return "这道题问${q.prompt.trimEnd('？', '?', '。')}，答案就是${q.answer}"
    }

    /** 「简单解释」就别念成长篇：最多 50 字，尽量断在完整句子上 */
    private fun shortenExplanation(text: String): String {
        val t = text.trim().replace(Regex("\\s+"), "")
        if (t.length <= 50) return t
        val cut = t.take(50)
        val end = maxOf(cut.lastIndexOf('。'), cut.lastIndexOf('！'), cut.lastIndexOf('？'))
        return if (end >= 20) cut.substring(0, end + 1) else cut
    }

    /** 语音用的提示：hint 本身含答案（本地题库一半如此）时换成不含答案的引导 */
    private fun hintForSpeech(q: KidQuestion): String =
        if (KidQuizTutor.guideHintLeaked(q.hint, q)) "听老师把题目再念一遍，慢慢想" else q.hint

    /** 卡片上显示的提示同理：绝不把答案文字印在屏幕上 */
    private fun hintForCard(q: KidQuestion): String = hintForSpeech(q)

    /** 求助：老师讲解答案，本次不得星、直接解锁继续聊 */
    suspend fun askHelp(): KidAnswerResult {
        val q = question ?: return KidAnswerResult(snapshotSafe(), false, "现在没有题目，我们继续聊天吧。")
        question = null
        val explanation = runCatching { explain(q) }.getOrDefault("正确答案是${q.answer}。${q.hint}")
        val spoken = "$explanation 这次由老师解答，不算分，我们接着聊。"
        return KidAnswerResult(
            snapshot(feedback = "老师已讲解 · 本次不得分", correct = false, done = true, helped = true),
            false,
            spoken,
            dismissAfterMs = kidSpeechDurationMs(spoken) + 600L,
        )
    }

    fun reset() {
        rounds = 0
        question = null
        lastQuestion = null
        lastPrompt = null
        tries = 0
        starCount = 0
    }

    private fun snapshot(
        feedback: String? = null,
        correct: Boolean = false,
        done: Boolean = false,
        thinking: Boolean = false,
        helped: Boolean = false,
    ): KidQuizUi {
        val q = question ?: lastQuestion ?: KidQuizBank.random()
        return KidQuizUi(
            category = q.category,
            prompt = q.prompt,
            options = q.options,
            stars = starCount,
            feedback = feedback,
            correct = correct,
            tries = tries,
            done = done,
            thinking = thinking,
            helped = helped,
        )
    }

    private fun snapshotSafe(): KidQuizUi = KidQuizUi("学习", "继续聊天吧", listOf(), starCount)
}
