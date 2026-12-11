package com.lvyoubao.app

import com.lvyoubao.app.data.KidQuestion
import com.lvyoubao.app.data.KidQuizBank
import com.lvyoubao.app.data.KidQuizCatalog
import com.lvyoubao.app.data.KidQuizEngine
import com.lvyoubao.app.data.KidQuizHistory
import com.lvyoubao.app.data.KidQuizJudge
import com.lvyoubao.app.data.KidQuizTutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KidQuizTest {

    private fun mathQuestion() = KidQuizBank.random().copy(
        category = "数学",
        prompt = "2 加 3 等于几？",
        options = listOf("5", "4"),
        answerIndex = 0,
    )

    private fun correctOption(question: com.lvyoubao.app.data.KidQuestion) =
        if (question.answerIndex == 0) "第一个" else "第二个"

    private fun wrongOption(question: com.lvyoubao.app.data.KidQuestion) =
        if (question.answerIndex == 0) "第二个" else "第一个"

    @Test
    fun judge_acceptsOptionIndexAndSpokenAnswer() {
        val q = mathQuestion()
        assertTrue(KidQuizJudge.isCorrect(q, "第一个"))
        // 数学题的「一」按数字 1 处理，不算选项；非数学题才把「一」当第一个
        val wordQ = KidQuizBank.random().copy(
            category = "组词",
            prompt = "「大」可以组成哪个词？",
            options = listOf("大象", "天空"),
            answerIndex = 0,
        )
        assertTrue(KidQuizJudge.isCorrect(wordQ, "一"))
        assertTrue(KidQuizJudge.isCorrect(q, "A"))
        assertTrue(KidQuizJudge.isCorrect(q, "五"))
        assertTrue(KidQuizJudge.isCorrect(q, "5"))
        assertTrue(KidQuizJudge.isCorrect(q, "是五啊"))
        assertFalse(KidQuizJudge.isCorrect(q, "第二个"))
        assertFalse(KidQuizJudge.isCorrect(q, "四"))
        assertFalse(KidQuizJudge.isCorrect(q, ""))
        // 数学题里说「二」是数字 2（本题答案 5），不能被当成「第二个选项」误判
        val answerAtSecond = q.copy(options = listOf("4", "5"), answerIndex = 1)
        assertFalse(KidQuizJudge.isCorrect(answerAtSecond, "二"))
        assertTrue(KidQuizJudge.isCorrect(answerAtSecond, "第二个"))
    }

    @Test
    fun judge_asrVariants_recognized() {
        val q = mathQuestion() // 答案 5，在第一个
        // ASR 常把「第一个」识别成「第1个」「选第一个」「前一个」
        assertTrue(KidQuizJudge.isCorrect(q, "第1个"))
        assertTrue(KidQuizJudge.isCorrect(q, "选第一个"))
        assertTrue(KidQuizJudge.isCorrect(q, "前面那个"))
        assertTrue(KidQuizJudge.isCorrect(q, "a"))
        // 直接说答案的口语尾巴
        assertTrue(KidQuizJudge.isCorrect(q, "等于五"))
        assertTrue(KidQuizJudge.isCorrect(q, "等于5啊"))
        assertTrue(KidQuizJudge.isCorrect(q, "五个"))
        assertTrue(KidQuizJudge.isCorrect(q, "是五呀"))
        // 答案在第二个时同理
        val atSecond = q.copy(options = listOf("4", "5"), answerIndex = 1)
        assertTrue(KidQuizJudge.isCorrect(atSecond, "第2个"))
        assertTrue(KidQuizJudge.isCorrect(atSecond, "选第二个"))
        assertTrue(KidQuizJudge.isCorrect(atSecond, "后面那个"))
        assertFalse(KidQuizJudge.isCorrect(atSecond, "第1个"))
        // 英文说中文名也算对
        val en = KidQuizBank.random().copy(
            category = "英语", prompt = "苹果的英语怎么说？",
            options = listOf("apple", "banana"), answerIndex = 0,
        )
        assertTrue(KidQuizJudge.isCorrect(en, "苹果"))
        assertFalse(KidQuizJudge.isCorrect(en, "香蕉"))
    }

    @Test
    fun engine_correctCard_isDoneAndDismissible() = runBlocking {
        val engine = KidQuizEngine(every = 1)
        val card = engine.onChatTurn()!!
        assertTrue(card.category.isNotBlank())
        val result = engine.submit(correctOption(engine.currentQuestion!!))
        assertTrue(result.correct)
        assertTrue(result.ui.done)
        // 完成态仍显示刚答过的那道题，不能再随机抽新题
        assertTrue(result.ui.prompt == card.prompt)
        assertTrue(result.ui.options == card.options)
        assertTrue(result.dismissAfterMs > 0)
        assertFalse(engine.awaiting)
    }

    @Test
    fun judge_englishCaseInsensitive() {
        val q = KidQuizBank.random().copy(
            category = "英语",
            prompt = "苹果的英语怎么说？",
            options = listOf("apple", "banana"),
            answerIndex = 0,
        )
        assertTrue(KidQuizJudge.isCorrect(q, "apple"))
        assertTrue(KidQuizJudge.isCorrect(q, "APPLE"))
        assertTrue(KidQuizJudge.isCorrect(q, "第一个"))
        assertFalse(KidQuizJudge.isCorrect(q, "banana"))
        assertFalse(KidQuizJudge.isCorrect(q, "第二个"))
    }

    @Test
    fun engine_triggersAfterN_turnsAndLocksUntilCorrect() = runBlocking {
        val engine = KidQuizEngine(every = 2)
        assertFalse(engine.awaiting)
        assertTrue(engine.onChatTurn() == null)
        val card = engine.onChatTurn()
        assertTrue(card != null)
        assertTrue(engine.awaiting)

        val question = engine.currentQuestion!!
        val wrong = engine.submit(wrongOption(question))
        assertFalse(wrong.correct)
        assertTrue(engine.awaiting)
        assertTrue(wrong.ui.tries == 1)

        // 连错也只引导、不公布答案（答案只有明确求助才给，且不得分）
        val stillWrong = engine.submit(wrongOption(question))
        assertFalse(stillWrong.correct)
        assertTrue(engine.awaiting)
        assertFalse(stillWrong.spoken.contains("正确答案是"))

        val thirdWrong = engine.submit(wrongOption(question))
        assertFalse(thirdWrong.correct)
        assertTrue(engine.awaiting)
        assertFalse(thirdWrong.spoken.contains("正确答案是"))

        // 「看不懂题目」= 重念引导：不算答错（tries 不变）、不公布答案、题目继续
        val confused = engine.submit("我看不懂题目")
        assertFalse(confused.correct)
        assertTrue(engine.awaiting)
        assertFalse(confused.spoken.contains("正确答案是"))
        assertTrue(confused.spoken.contains(question.prompt))
        assertTrue(confused.ui.tries == thirdWrong.ui.tries)

        val right = engine.submit(correctOption(question))
        assertTrue(right.correct)
        assertFalse(engine.awaiting)
        assertTrue(engine.stars == 1)
    }

    @Test
    fun engine_doesNotRetriggerWhileLocked() = runBlocking {
        val engine = KidQuizEngine(every = 1)
        engine.onChatTurn()
        assertTrue(engine.awaiting)
        assertTrue(engine.onChatTurn() == null)
    }

    @Test
    fun bank_randomizesOptionOrder() {
        val seen = (0 until 20).map { KidQuizBank.random().answerIndex }.toSet()
        assertTrue("选项顺序应随机，避免总选第一个", seen.size == 2)
    }

    // ---------- 大模型大脑：解析纯函数 + 注入状态机 ----------

    @Test
    fun tutor_parsesQuestionJson_andFallsBackOnGarbage() {
        val q = KidQuizTutor.parseQuestion(
            "好的：{\"category\":\"数学\",\"prompt\":\"3加4等于几？\",\"options\":[\"7\",\"6\"],\"answer\":\"7\",\"hint\":\"数一数\"}"
        )
        assertNotNull(q)
        assertEquals("3加4等于几？", q!!.prompt)
        assertEquals(0, q.answerIndex)

        // answer 填序号也认
        val byIndex = KidQuizTutor.parseQuestion(
            "{\"category\":\"语文\",\"prompt\":\"选择\",\"option1\":\"小\",\"option2\":\"大\",\"answer\":\"2\"}"
        )
        assertEquals(1, byIndex!!.answerIndex)
        assertEquals("大", byIndex.answer)

        // ```json 代码块 + 答案不在选项里 → 判失败交给降级
        assertNull(KidQuizTutor.parseQuestion("```json\n{\"prompt\":\"x\",\"options\":[\"a\",\"b\"],\"answer\":\"c\"}\n```"))
        assertNull(KidQuizTutor.parseQuestion("模型抽风了，没输出 JSON"))
    }

    @Test
    fun tutor_parsesVerdictVariants() {
        assertTrue(KidQuizTutor.parseVerdict("{\"correct\": true}")!!)
        assertFalse(KidQuizTutor.parseVerdict("```json{\"correct\":false}```")!!)
        assertTrue(KidQuizTutor.parseVerdict("对")!!)
        assertFalse(KidQuizTutor.parseVerdict("错误。")!!)
        assertNull(KidQuizTutor.parseVerdict("我不确定"))
    }

    @Test
    fun engine_usesInjectedBrain_forQuestionAndJudge() = runBlocking {
        val custom = KidQuestion("数学", "1+1=?", listOf("二", "三"), 0, "数一数")
        var generated = 0
        var judged = 0
        val engine = KidQuizEngine(
            every = 1,
            newQuestion = { generated++; custom },
            judge = { _, spoken -> judged++; spoken.contains("对") },
        )
        val card = engine.onChatTurn()!!
        assertEquals("1+1=?", card.prompt)
        assertEquals(1, generated)

        val fail = engine.submit("错")
        assertFalse(fail.correct)
        assertEquals(1, judged)
        // 大模型判错时保持锁聊并给提示
        assertTrue(engine.awaiting)
        assertTrue(fail.spoken.contains("数一数"))

        // 「对，是二」本地规则秒判（不等大模型）；只有本地判不出才问 AI
        val instant = engine.submit("对，是二")
        assertTrue(instant.correct)
        assertEquals(1, judged)
        assertFalse(engine.awaiting)
    }

    @Test
    fun engine_usesAiJudge_onlyWhenLocalUnclear() = runBlocking {
        val custom = KidQuestion("数学", "1+1=?", listOf("二", "三"), 0, "数一数")
        var judged = 0
        val engine = KidQuizEngine(
            every = 1,
            newQuestion = { custom },
            judge = { _, spoken -> judged++; spoken.contains("好的") },
        )
        engine.onChatTurn()
        // 口语变体本地判不出 → 交给 AI 裁决
        val pass = engine.submit("嗯，好的")
        assertTrue(pass.correct)
        assertEquals(1, judged)
    }

    @Test
    fun engine_pregenerates_andStashesEarlyAnswer() = runBlocking {
        var generated = 0
        val q1 = KidQuestion("语文", "第一题", listOf("甲", "乙"), 0, "提示一")
        val q2 = KidQuestion("语文", "第二题", listOf("丙", "丁"), 0, "提示二")
        val engine = KidQuizEngine(
            every = 2,
            newQuestion = { generated++; if (generated == 1) q1 else q2 },
        )
        // 每聊 2 轮出题：rounds=0 时还不到点，不该烧 AI
        engine.pregenerate()
        assertEquals(0, generated)
        assertTrue(engine.onChatTurn() == null)
        // 第 1 轮聊完到点了：预生成 q1；触发时直接用缓存，不再调 AI
        engine.pregenerate()
        assertEquals(1, generated)
        val card = engine.onChatTurn()
        assertEquals("第一题", card?.prompt)
        assertEquals(1, generated)
        // 抢答缓存：存取后清空
        engine.stashAnswer("第一个")
        assertEquals("第一个", engine.takeStashedAnswer())
        assertNull(engine.takeStashedAnswer())
    }

    @Test
    fun engine_hintLeakNeverShownOnCard() = runBlocking {
        // 本地题库一半的 hint 直接含答案文字；卡片上绝不能把答案印出来
        val q = KidQuestion("组词", "「小」可以组成哪个词？", listOf("小草", "火车"), 0, "小小的草，就是小草")
        val engine = KidQuizEngine(every = 1, newQuestion = { q })
        engine.onChatTurn()
        val wrong = engine.submit(wrongOption(q))
        // 重念题会把两个选项念出来（答案必然在其中一项，这是必须的），
        // 但提示句和卡片反馈都不许再出现答案文字
        assertFalse(wrong.ui.feedback.orEmpty().contains("小草"))
        assertTrue(wrong.spoken.startsWith("听老师把题目再念一遍") || wrong.spoken.contains("再想想"))
        assertTrue(engine.awaiting)
    }

    @Test
    fun helpRequest_detectedWithoutTreatingAnswerAsHelp() {
        val engine = KidQuizEngine()
        assertTrue(engine.isHelpRequest("我不知道"))
        assertTrue(engine.isHelpRequest("老师你告诉我答案吧"))
        assertTrue(engine.isHelpRequest("求助"))
        assertTrue(engine.isHelpRequest("跳过这题"))
        assertFalse(engine.isHelpRequest("答案是5"))
        assertFalse(engine.isHelpRequest("第一个"))
        // 「看不懂题目」是没听懂题，不是放弃求助
        assertFalse(engine.isHelpRequest("我看不懂题目"))
        assertTrue(engine.isQuestionHelp("我看不懂题目"))
        assertTrue(engine.isQuestionHelp("什么意思呀"))
        assertTrue(engine.isQuestionHelp("再说一遍"))
        assertFalse(engine.isQuestionHelp("第一个"))
    }

    @Test
    fun wrongAnswer_escalatesToGuideBrain_neverRevealsAnswer() = runBlocking {
        val guided = mutableListOf<String>()
        val engine = KidQuizEngine(
            every = 1,
            guide = { q, tries ->
                guided.add("第${tries}次引导：${q.hint}")
                "彩虹糖引导：${q.hint}"
            },
        )
        engine.onChatTurn()
        val question = engine.currentQuestion!!
        val first = engine.submit(wrongOption(question))
        // 第 1 次答错用本地提示，第 2 次起走引导大脑
        assertFalse(first.spoken.contains("彩虹糖"))
        val second = engine.submit(wrongOption(question))
        assertTrue(second.spoken.contains("彩虹糖"))
        assertTrue(guided.size == 1)
        // 引导里不许出现答案文字
        val leaked = KidQuizTutor.guideHintLeaked("答案是${question.answer}哦", question)
        assertTrue(leaked)
        assertFalse(KidQuizTutor.guideHintLeaked("回忆一下课堂上学过的内容", question))
    }

    @Test
    fun askHelp_unlocksWithoutStar_andUsesAiExplanation() = runBlocking {
        val engine = KidQuizEngine(every = 1, explain = { "因为二加三等于五" })
        engine.onChatTurn()
        val before = engine.stars
        val result = engine.askHelp()
        assertFalse(result.correct)
        assertTrue(result.ui.done)
        assertTrue(result.ui.helped)
        assertEquals(before, engine.stars)
        assertFalse(engine.awaiting)
        assertTrue(result.spoken.contains("因为二加三等于五"))
        assertTrue(result.spoken.contains("不算分"))
        assertTrue(result.dismissAfterMs > 0)
    }

    @Test
    fun catalog_coversFullAgeRangeAndSubjects() {
        assertEquals(7, KidQuizCatalog.stages.size)
        assertEquals("preschool", KidQuizCatalog.stages.first().id)
        assertEquals("pro", KidQuizCatalog.stages.last().id)
        assertTrue(KidQuizCatalog.subjects.containsAll(
            listOf("易经", "道家国学", "中医", "航空航天", "经济外贸", "语言学"),
        ))
    }

    @Test
    fun correctAnswer_speaksAndShowsShortExplanation() = runBlocking {
        val q = KidQuestion("数学", "2加3等于几？", listOf("5", "4"), 0, "先数两个，再往后数三个")
        val engine = KidQuizEngine(every = 1, newQuestion = { q })
        engine.onChatTurn()
        val result = engine.submit("第一个")
        assertTrue(result.correct)
        // 播报和卡片都要带上「为什么」，而不只是一句「答对啦」
        assertTrue(result.spoken.contains("先数两个，再往后数三个"))
        assertTrue(result.ui.feedback.orEmpty().contains("先数两个"))
        assertTrue(result.dismissAfterMs > 0)
    }

    @Test
    fun recentQuestions_areAvoidedAcrossCalls() = runBlocking {
        KidQuizHistory.clearForTest()
        KidQuizHistory.remember("第一题")
        KidQuizHistory.remember("第二题")
        assertEquals(listOf("第一题", "第二题"), KidQuizHistory.recent())
        KidQuizHistory.remember("第一题")
        assertEquals(listOf("第二题", "第一题"), KidQuizHistory.recent())

        // 换一台引擎（=下一次通话/另一个模式）时，历史仍然作为 avoid 传给出题大脑
        var seenAvoid = ""
        val q = KidQuestion("语文", "第三题", listOf("甲", "乙"), 0, "提示")
        val engine = KidQuizEngine(every = 1, newQuestion = { avoid ->
            seenAvoid = avoid.orEmpty()
            q
        })
        engine.onChatTurn()
        assertTrue(seenAvoid.contains("第一题"))
        assertTrue(seenAvoid.contains("第二题"))
        assertTrue(KidQuizHistory.recent().contains("第三题"))
        KidQuizHistory.clearForTest()
    }

    @Test
    fun bank_random_avoidsEveryRecentPrompt() {
        val all = KidQuizBank.random(avoidPrompts = emptyList())
        val many = (0 until 12).map { KidQuizBank.random(listOf(all.prompt)) }.map { it.prompt }.toSet()
        assertFalse("排重名单生效时不该再抽到同一题", many.contains(all.prompt))
    }

    @Test
    fun engine_fallsBackToLocal_whenBrainThrows() = runBlocking {
        val engine = KidQuizEngine(
            every = 1,
            newQuestion = { throw IllegalStateException("AI 挂了") },
            judge = { _, _ -> throw IllegalStateException("AI 挂了") },
        )
        val card = engine.onChatTurn()
        assertNotNull(card)
        val question = engine.currentQuestion!!
        // 判题器抛异常时退回本地规则，仍可用「第一个/第二个」作答
        assertTrue(engine.submit(correctOption(question)).correct)
    }
}
