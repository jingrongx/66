package com.lvyoubao.app.data

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * 儿童边聊边学的「大脑」：出题、判题都交给大模型，走用户已配置的 OpenAI 兼容 Key。
 * 这样题目取之不尽、孩子用任何口语说法（「第1个」「等于五啊」「苹果」）都能被灵活理解。
 *
 * 本地题库 / 规则判题只作兜底：没配 Key、超时、模型返回格式不认识时自动降级，
 * 保证功能在离线或模型抽风时依然可用。解析逻辑是纯函数，单独可测。
 */
object KidQuizTutor {

    private val json = Json { ignoreUnknownKeys = true }

    private const val GENERATE_TIMEOUT_MS = 8_000L
    private const val JUDGE_TIMEOUT_MS = 6_000L
    private const val EXPLAIN_TIMEOUT_MS = 8_000L

    /**
     * 组装一台「大模型当大脑」的闯关状态机：
     * AI 出题/判题优先，任何一环没成自动退回本地题库 + 规则判题。
     */
    fun engine(settings: AiSettings, every: Int): KidQuizEngine = KidQuizEngine(
        every = every,
        newQuestion = { avoid ->
            // avoid 是调用方拼好的「本次上一题 + 跨通话历史」；AI 与本地兜底都按同一份名单排重
            val avoidList = (avoid.orEmpty().split('\n').map { it.trim() } + KidQuizHistory.recent())
                .filter { it.isNotBlank() }.distinct()
            generateQuestion(settings, avoidList) ?: KidQuizBank.random(avoidList)
        },
        judge = { q, spoken ->
            judgeAnswer(settings, q, spoken) ?: KidQuizJudge.isCorrect(q, spoken)
        },
        explain = { q ->
            explainAnswer(settings, q) ?: "正确答案是${q.answer}。${q.hint}"
        },
        guide = { q, tries ->
            guideHint(settings, q, tries)
        },
    )

    /** 出题：返回 null 表示这条 AI 没成（调用方降级到本地题库） */
    suspend fun generateQuestion(settings: AiSettings, avoidPrompts: List<String>): KidQuestion? {
        if (settings.apiKey.isBlank()) return null
        val avoid = avoidPrompts.filter { it.isNotBlank() }.takeLast(6)
        val stage = KidQuizCatalog.stage(settings.kidAgeStage)
        val subjects = settings.kidSubjects.ifEmpty { setOf("语文") }.joinToString("、")
        val young = settings.kidAgeStage in setOf("preschool", "lower")
        val maxPrompt = if (young) 20 else 60
        val maxOption = if (young) 6 else 20
        val system = "你是${stage.label}阶段的出题老师。只输出一个 JSON 对象，不要任何解释、不要代码块标记。"
        val user = buildString {
            appendLine("出一道适合${stage.label}的选择题，学科从【$subjects】里选一个，尽量换着来。")
            if (settings.kidCustomTopic.isNotBlank()) {
                appendLine("这一题尽量围绕这个主题：${settings.kidCustomTopic.take(40)}")
            }
            appendLine("难度要求：${stage.prompt}。")
            appendLine("要求：题目不超过${maxPrompt}个字；只要两个选项，每个不超过${maxOption}个字；两个选项明显不同、正确答案唯一；")
            appendLine("category 字段必须填上面学科列表里的一个；hint 是一句不超过30字的思考方向，讲清怎么想到答案，但不要直接写出正确选项的文字（答错时要拿它做提示）。")
            if (avoid.isNotEmpty()) appendLine("不要重复这些题目：${avoid.joinToString("；")}")
            appendLine("严格按这个格式只输出一行 JSON：")
            appendLine("{\"category\":\"数学\",\"prompt\":\"2加3等于几？\",\"options\":[\"5\",\"4\"],\"answer\":\"5\",\"hint\":\"数一数三四五\"}")
            appendLine("answer 填正确选项的文字，或者填 1 / 2 表示第几个选项。")
        }
        val reply = withTimeoutOrNull(GENERATE_TIMEOUT_MS) {
            AiClient(settings).chatPlain(
                listOf(OutMessage("system", system), OutMessage("user", user)),
                thinking = false,
            ).getOrNull()
        } ?: return null
        return parseQuestion(reply)?.let { q ->
            // 模型给的 hint 若直接含答案文字，等于把答案印在卡片上——整条换掉
            if (guideHintLeaked(q.hint, q)) q.copy(hint = "听老师把题目再念一遍，慢慢想") else q
        }
    }

    /** 判题：返回 null 表示这条 AI 没成（调用方降级到本地规则） */
    suspend fun judgeAnswer(settings: AiSettings, question: KidQuestion, spoken: String): Boolean? {
        if (settings.apiKey.isBlank()) return null
        if (spoken.isBlank()) return false
        val stage = KidQuizCatalog.stage(settings.kidAgeStage)
        val system = "你是${stage.label}阶段答题的裁判。只输出一个 JSON 对象：{\"correct\":true} 或 {\"correct\":false}，不要解释、不要代码块。"
        val user = buildString {
            appendLine("题目：${question.prompt}")
            appendLine("选项1：${question.options[0]}；选项2：${question.options[1]}")
            appendLine("正确答案：${question.answer}（第 ${question.answerIndex + 1} 个选项）")
            appendLine("孩子的回答（语音识别稿，可能有错字或口语）：「$spoken」")
            appendLine("孩子可能直接说答案、说「第一个/第二个/第1个/第2个/选A/选B」、带语气词、说同义词、拼音或方言，" +
                "也可能有语音识别错字。只要意思对就算对；低龄孩子表达不标准要宽容，高龄专业题则按学术准确性判断。只有答案确实错了才判错。")
        }
        val reply = withTimeoutOrNull(JUDGE_TIMEOUT_MS) {
            AiClient(settings).chatPlain(
                listOf(OutMessage("system", system), OutMessage("user", user)),
                thinking = false,
            ).getOrNull()
        } ?: return null
        return parseVerdict(reply)
    }

    /** 求助讲解：AI 解释这道题为什么选这个答案；返回 null 表示降级到本地提示 */
    suspend fun explainAnswer(settings: AiSettings, question: KidQuestion): String? {
        if (settings.apiKey.isBlank()) return null
        val stage = KidQuizCatalog.stage(settings.kidAgeStage)
        val system = "你是${stage.label}的老师。只输出 1 句口语化讲解，总共不超过 50 个字，直接说答案和理由，不要 JSON、不要代码块、不要 markdown。"
        val user = buildString {
            appendLine("题目：${question.prompt}")
            appendLine("选项1：${question.options[0]}；选项2：${question.options[1]}")
            appendLine("正确答案：${question.answer}")
            appendLine("请用简短的话解释为什么选它，讲完就结束。")
        }
        val reply = withTimeoutOrNull(EXPLAIN_TIMEOUT_MS) {
            AiClient(settings).chatPlain(
                listOf(OutMessage("system", system), OutMessage("user", user)),
                thinking = false,
            ).getOrNull()
        } ?: return null
        val text = reply.trim().trim('`').takeIf { it.isNotBlank() && !it.equals("null", true) } ?: return null
        return text.take(160)
    }

    /**
     * 答错后的升级引导：AI 只给思考方向的提示，绝对不许说出答案。
     * 返回 null 表示这条没成（模型不可用 / 泄漏了答案），调用方退回本地提示。
     */
    suspend fun guideHint(settings: AiSettings, question: KidQuestion, tries: Int): String? {
        if (settings.apiKey.isBlank()) return null
        val stage = KidQuizCatalog.stage(settings.kidAgeStage)
        val system = "你是${stage.label}的老师。孩子答错了题，你给一句引导提示帮他自己想出来。只输出 1~2 句口语化提示，不要 JSON、不要代码块、不要 markdown。"
        val user = buildString {
            appendLine("题目：${question.prompt}")
            appendLine("选项1：${question.options[0]}；选项2：${question.options[1]}")
            appendLine("已有的提示方向：${question.hint}（可以在它基础上更具体一点）")
            appendLine("孩子已经答错 $tries 次，有点泄气，语气要鼓励。")
            appendLine("硬性要求：绝对不能说出正确答案是哪个选项，不能把答案文字复述出来，也不能说「答案是XX」；只能引导他自己想。")
        }
        val reply = withTimeoutOrNull(EXPLAIN_TIMEOUT_MS) {
            AiClient(settings).chatPlain(
                listOf(OutMessage("system", system), OutMessage("user", user)),
                thinking = false,
            ).getOrNull()
        } ?: return null
        val text = reply.trim().trim('`').takeIf { it.isNotBlank() } ?: return null
        // 兜底：模型不听话把答案说漏了，就整条丢弃退回本地提示
        return if (guideHintLeaked(text, question)) null else text.take(120)
    }

    /** 引导提示是否泄漏了答案（说了答案文字或「答案是XX」句式）；纯函数，单独可测 */
    internal fun guideHintLeaked(hint: String, question: KidQuestion): Boolean =
        hint.contains(question.answer) || hint.contains(Regex("答案是|答案就是|选第[一二12]个"))

    /** 把模型回复里第一段 {...} 抠出来；容忍 ```json 代码块和前后废话 */
    internal fun extractJsonObject(reply: String?): String? {
        if (reply.isNullOrBlank()) return null
        val s = reply.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```").trim()
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return s.substring(start, end + 1)
    }

    private fun JsonObject.str(key: String): String {
        val el = this[key]
        // JsonNull 也是 JsonPrimitive，content 是字面量 "null"——必须显式排除，否则会出「null」题
        if (el is JsonNull) return ""
        val v = (el as? JsonPrimitive)?.content?.trim().orEmpty()
        return if (v.equals("null", true)) "" else v
    }

    private fun stringList(el: JsonElement?): List<String> =
        (el as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.trim() } ?: emptyList()

    /** 解析出题结果；字段不全 / 答案对不上选项一律判失败，交给调用方降级 */
    internal fun parseQuestion(reply: String?): KidQuestion? {
        val raw = extractJsonObject(reply) ?: return null
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val category = obj.str("category").ifBlank { "语文" }.take(12)
        val prompt = obj.str("prompt")
        val opts = stringList(obj["options"])
        val option1 = obj.str("option1").ifBlank { opts.getOrNull(0).orEmpty() }
        val option2 = obj.str("option2").ifBlank { opts.getOrNull(1).orEmpty() }
        if (prompt.isBlank() || option1.isBlank() || option2.isBlank() || option1 == option2) return null

        val answerRaw = obj.str("answer")
        val indexFromField = (obj["answerIndex"] as? JsonPrimitive)?.content?.toIntOrNull()
        val answerIndex = when {
            indexFromField in 0..1 -> indexFromField!!
            answerRaw.equals("1", true) || answerRaw.equals("a", true) ||
                answerRaw.contains("第一个") -> 0
            answerRaw.equals("2", true) || answerRaw.equals("b", true) ||
                answerRaw.contains("第二个") -> 1
            answerRaw.equals(option1, true) -> 0
            answerRaw.equals(option2, true) -> 1
            else -> -1
        }
        if (answerIndex !in 0..1) return null

        val hint = obj.str("hint").ifBlank { "再想想哦，你一定可以的" }
        return KidQuestion(category, prompt, listOf(option1, option2), answerIndex, hint)
    }

    /** 解析判题结果；支持 JSON 布尔 / 中英字符串 / 纯文本「对」「错」 */
    internal fun parseVerdict(reply: String?): Boolean? {
        val raw = extractJsonObject(reply)
        if (raw != null) {
            val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            val primitive = obj?.get("correct") as? JsonPrimitive
            primitive?.booleanOrNull?.let { return it }
            when (primitive?.content?.trim()?.lowercase()) {
                "true", "1", "对", "正确", "yes", "是" -> return true
                "false", "0", "错", "错误", "no", "否" -> return false
            }
        }
        // 没按 JSON 来，但直白说了「对/错」也认
        return when (reply?.trim()?.trim('`', '"', '。', '！', '!')?.lowercase()) {
            "对", "对的", "正确", "true", "yes" -> true
            "错", "错的", "错误", "false", "no" -> false
            else -> null
        }
    }
}
