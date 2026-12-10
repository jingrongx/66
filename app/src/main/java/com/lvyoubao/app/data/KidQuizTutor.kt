package com.lvyoubao.app.data

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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

    /**
     * 组装一台「大模型当大脑」的闯关状态机：
     * AI 出题/判题优先，任何一环没成自动退回本地题库 + 规则判题。
     */
    fun engine(settings: AiSettings, every: Int): KidQuizEngine = KidQuizEngine(
        every = every,
        newQuestion = { avoid ->
            generateQuestion(settings, listOfNotNull(avoid)) ?: KidQuizBank.random(avoid)
        },
        judge = { q, spoken ->
            judgeAnswer(settings, q, spoken) ?: KidQuizJudge.isCorrect(q, spoken)
        },
    )

    /** 出题：返回 null 表示这条 AI 没成（调用方降级到本地题库） */
    suspend fun generateQuestion(settings: AiSettings, avoidPrompts: List<String>): KidQuestion? {
        if (settings.apiKey.isBlank()) return null
        val avoid = avoidPrompts.filter { it.isNotBlank() }.takeLast(6)
        val system = "你是给6岁小朋友出题的启蒙老师。只输出一个 JSON 对象，不要任何解释、不要代码块标记。"
        val user = buildString {
            appendLine("出一道适合6岁小朋友的超简单选择题，类别从【组词、语文、数学、英语】里选，尽量换着来。")
            appendLine("要求：题目不超过20个字；只要两个选项，每个不超过6个字；两个选项明显不同、正确答案唯一；")
            appendLine("hint 是一句给孩子的简单提示，不超过20个字。")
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
        return parseQuestion(reply)
    }

    /** 判题：返回 null 表示这条 AI 没成（调用方降级到本地规则） */
    suspend fun judgeAnswer(settings: AiSettings, question: KidQuestion, spoken: String): Boolean? {
        if (settings.apiKey.isBlank()) return null
        if (spoken.isBlank()) return false
        val system = "你是6岁小朋友答题的裁判。只输出一个 JSON 对象：{\"correct\":true} 或 {\"correct\":false}，不要解释、不要代码块。"
        val user = buildString {
            appendLine("题目：${question.prompt}")
            appendLine("选项1：${question.options[0]}；选项2：${question.options[1]}")
            appendLine("正确答案：${question.answer}（第 ${question.answerIndex + 1} 个选项）")
            appendLine("孩子的回答（语音识别稿，可能有错字或口语）：「$spoken」")
            appendLine("孩子可能直接说答案、说「第一个/第二个/第1个/第2个/选A/选B」、带语气词、说同义词、拼音或方言，" +
                "也可能有语音识别错字。只要意思对就算对；6岁孩子表达不标准也要宽容。只有答案确实错了才判错。")
        }
        val reply = withTimeoutOrNull(JUDGE_TIMEOUT_MS) {
            AiClient(settings).chatPlain(
                listOf(OutMessage("system", system), OutMessage("user", user)),
                thinking = false,
            ).getOrNull()
        } ?: return null
        return parseVerdict(reply)
    }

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

    private fun JsonObject.str(key: String): String =
        ((this[key] as? JsonPrimitive)?.content ?: "").trim()

    private fun stringList(el: JsonElement?): List<String> =
        (el as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.trim() } ?: emptyList()

    /** 解析出题结果；字段不全 / 答案对不上选项一律判失败，交给调用方降级 */
    internal fun parseQuestion(reply: String?): KidQuestion? {
        val raw = extractJsonObject(reply) ?: return null
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val category = obj.str("category").ifBlank { "语文" }.take(6)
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
