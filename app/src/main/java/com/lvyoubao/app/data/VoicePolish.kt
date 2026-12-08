package com.lvyoubao.app.data

/**
 * 语音识别 AI 纠错（与按住说话的草稿纠错同源）：本地热词纠错之后的第二段。
 * 输入识别稿 + 最近对话 + 用户常用词，输出纠正稿；拿不准/护栏不过一律返回 null（保持原稿）。
 * 提示词与机械护栏（长度/2-gram 保留率/声学拼音相似度）与 polishDraftWithAi 逐字一致，
 * 供按住说话草稿纠错与免按通话的直发链路共用——两处口径漂移就是两种手感。
 */
object VoicePolish {

    /** 纠错返回 null = 不改（Key 缺失/太短/超时/护栏否决），调用方用原稿继续 */
    suspend fun correct(
        settings: AiSettings,
        draft: String,
        recent: String,
        facts: String,
    ): String? {
        if (settings.apiKey.isBlank()) return null
        if (draft.length < 4) return null
        val isDialect = settings.dialectMode
        val prompt = buildString {
            appendLine("【最近对话】（专有名词写法的参考来源）")
            appendLine(recent.ifBlank { "（无）" })
            if (facts.isNotBlank()) appendLine("【用户常用词】$facts")
            val learned = HotwordCorrector.learnedFixBlock()
            if (learned.isNotBlank()) {
                appendLine()
                append(learned)
            }
            if (isDialect) {
                appendLine()
                appendLine("【特别说明】用户开启了方言口音识别（TeleSpeech-ASR），语音稿可能包含方言口音发音偏差或方言通假字；允许修正明显的发音错别字，但严禁根据上下文无端篡改提问主题！")
            }
            appendLine()
            appendLine("【刚识别出的语音稿】$draft")
            append(
                "任务：语音识别纠错。只把语音稿里明显的识别错误改掉：同音错字、近音错字、数字混写" +
                    "（如「90酸」改「酒石酸」）、粘连断句、多余标点；专有名词（地名/药名/人名/景点）" +
                    "优先参考最近对话里出现的正确字形写法。\n" +
                    "【铁律原则】\n" +
                    "1.严禁语义篡改：你只是听觉纠错器，绝对不能顺着上下文话题脑补或改变用户的提问主旨！" +
                    "严禁把原句里的词汇替换为上一轮对话中讨论的词汇（例如上一轮在讨论颜色，绝不能把本句涉及味道、酸甜的词改成颜色）；\n" +
                    "2.只输出纠正后的语音稿原文，一个字都不能多、一个字都不能少；\n" +
                    "3.绝不回答问题、绝不补充任何内容、绝不解释；\n" +
                    "4.拿不准的一律保持原样（宁可不改，不可改错）；\n" +
                    "5.改动幅度必须很小，且改动后的词在发音上必须与原稿高度相近（同音或近音）。",
            )
        }
        val reply = try {
            kotlinx.coroutines.withTimeout(8_000) {
                AiClient(settings).chatPlain(
                    listOf(
                        OutMessage(
                            "system",
                            "你是语音识别纠错器，唯一的职责是把语音稿里的识别错字改对。" +
                                "只输出纠正后的语音稿原文本身；绝不回答问题、绝不解释、绝不加引号或任何多余文字。" +
                                "你不是助手，是纠错过滤器。",
                        ),
                        OutMessage("user", prompt),
                    ),
                    thinking = false,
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
            kotlinx.coroutines.withTimeout(6_000) {
                AiClient(settings).chatPlain(
                    listOf(
                        OutMessage(
                            "system",
                            "你是断句裁判。唯一的职责是判断用户语音转写稿是否语义完整，只回答「完整」或「不完整」，绝不解释。",
                        ),
                        OutMessage(
                            "user",
                            "判断下面这段用户语音转写稿是否语义完整——即它能否作为一句独立的指令或提问直接答复，" +
                                "而不像话说到一半被停顿截断。\n" +
                                "【语音稿】$text\n" +
                                "判断要点：句尾是否悬空（如「我想」「然后」「帮我查一下」后面没有了）、宾语或关键信息是否缺失、" +
                                "是否明显未说完。不要因为「话说得简短」就判不完整——简短但独立成立就是完整。\n" +
                                "只回答两个字：完整 或 不完整。",
                        ),
                    ),
                    thinking = false,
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
