package com.lvyoubao.app.data

/**
 * 语音识别 AI 纠错（与按住说话的草稿纠错同源）：本地热词纠错之后的第二段。
 * 输入识别稿 + 最近对话 + 用户常用词，输出纠正稿；拿不准/护栏不过一律返回 null（保持原稿）。
 * 提示词与机械护栏（长度/2-gram 保留率/声学拼音相似度）与 polishDraftWithAi 逐字一致，
 * 供按住说话草稿纠错与免按通话的直发链路共用——两处口径漂移就是两种手感。
 */
object VoicePolish {

    /**
     * 纠错返回 null = 不改（Key 缺失/太短/超时/护栏否决），调用方用原稿继续。
     * @param dialectOverride 显式覆盖当前通道方言模式（如通话选 TeleSpeech 时传 effectiveCallDialect()）
     * @param timeoutMs 超时毫秒数（通话同步路径建议 2200ms 快速兜底，按住草稿路径可 6000ms）
     */
    suspend fun correct(
        settings: AiSettings,
        draft: String,
        recent: String,
        facts: String,
        dialectOverride: Boolean? = null,
        timeoutMs: Long = 6_000L,
    ): String? {
        if (settings.apiKey.isBlank()) return null
        if (draft.length < 4) return null
        val isDialect = dialectOverride ?: settings.dialectMode
        val prompt = buildString {
            if (recent.isNotBlank()) {
                appendLine("【最近对话（供核对专有名词）】")
                appendLine(recent)
            }
            if (facts.isNotBlank()) appendLine("【用户常用词】$facts")
            val learned = HotwordCorrector.learnedFixBlock()
            if (learned.isNotBlank()) {
                append(learned)
                appendLine()
            }
            if (isDialect) {
                appendLine("【方言识别模式】说话含地方口音偏误，可修正同音/近音错别字，严禁篡改原意。")
            }
            appendLine("【语音原稿】$draft")
            append(
                "只修正明显同音/近音错字、数字混写（如90酸→酒石酸）和粘连错词；" +
                    "严禁回答、严禁顺着上下文脑补改变提问主题，拿不准一律原样输出。",
            )
        }
        val budgetTokens = (draft.length * 2 + 40).coerceIn(64, 220)
        val reply = try {
            kotlinx.coroutines.withTimeout(timeoutMs) {
                AiClient(settings).chatPlain(
                    listOf(
                        OutMessage(
                            "system",
                            "你是极速语音纠错过滤器。只输出修正后的语音原文，绝不解释、不问答、不加引号。",
                        ),
                        OutMessage("user", prompt),
                    ),
                    thinking = false,
                    maxTokens = budgetTokens,
                    allowWebTools = false,
                    requestTitle = false,
                ).getOrNull()
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            null   // 超时放行：保留本地热词结果，不拦着发送
        } ?: return null
        val polished = reply.trim().trimMatching('「', '」', '“', '”', '"')
        if (polished.isEmpty() || polished == draft) return null
        // 机械护栏 1：改动必须是"小修"——长度基本一致、原文的词基本都还在
        val lengthOk = polished.length >= draft.length * 0.6 && polished.length <= draft.length * 1.4
        val grams = draft.windowed(2).toSet()
        val keptRatio = if (grams.isEmpty()) 1f else grams.count { polished.contains(it) } * 1f / grams.size
        if (!lengthOk || keptRatio < 0.5) return null
        // 机械护栏 2（声学拼音护栏）：纠错前后的模糊拼音相似度必须达标；
        // 普通话模式下严格执行 ≥75%，坚决拦截「酸奶也有甜」篡改为「红的也有白的」这类发音完全无关的语义漂移；
        // 方言口音模式（TeleSpeech）下自适应调整至 ≥70%，既为方言特有音系保留容错空间，又守住语义不被颠覆的底线
        val phoneticThreshold = if (isDialect) 0.70f else 0.75f
        if (!PhoneticGuard.isPhoneticallyPlausible(draft, polished, threshold = phoneticThreshold)) {
            android.util.Log.w("lvyoubao.ai", "AI 智能纠错被拼音护栏否决：原稿「$draft」 vs 纠错稿「$polished」（方言模式=$isDialect, 阈值=$phoneticThreshold）")
            return null
        }
        return polished
    }

    private fun String.trimMatching(vararg quotes: Char): String {
        var s = this.trim()
        var changed = true
        while (changed && s.length >= 2) {
            changed = false
            for (q in quotes) {
                if (s.first() == q && s.last() == q) {
                    s = s.substring(1, s.length - 1).trim()
                    changed = true
                }
            }
        }
        return s
    }

    // ---------- 语义完整性裁决（免按通话的断句裁判） ----------

    /**
     * 这段语音稿能不能作为一句独立的请求/提问直接答复？
     * true=完整（直接发）/ false=不完整（继续听，后文会拼上来）/ null=判不了（Key 缺失、
     * 超时、回复不认识）——null 由调用方按「继续等静默预算」处理，绝不因判不了而发送半截话。
     */
    suspend fun judgeComplete(settings: AiSettings, text: String): Boolean? {
        if (settings.apiKey.isBlank()) return null
        val reply = try {
            kotlinx.coroutines.withTimeout(3_500) {
                AiClient(settings).chatPlain(
                    listOf(
                        OutMessage(
                            "system",
                            "你是断句裁判。唯一的职责是判断用户语音转写稿是否语义完整，只回答「完整」或「不完整」，绝不解释。",
                        ),
                        OutMessage(
                            "user",
                            "判断下面这段语音稿能否作为一句独立提问直接答复（非半截悬空）。" +
                                "\n【语音稿】$text\n只回答两个字：完整 或 不完整。",
                        ),
                    ),
                    thinking = false,
                    maxTokens = 12,
                    allowWebTools = false,
                    requestTitle = false,
                ).getOrNull()
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            null
        } ?: return null
        return parseCompleteness(reply)
    }

    /** 裁决回复解析：true=完整 false=不完整 null=回复不认识（纯函数，可单测） */
    internal fun parseCompleteness(reply: String?): Boolean? {
        val s = reply?.trim() ?: return null
        return when {
            s.contains("不完整") -> false
            s.contains("完整") -> true
            else -> null
        }
    }
}
