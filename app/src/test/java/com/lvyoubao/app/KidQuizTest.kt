package com.lvyoubao.app

import com.lvyoubao.app.data.KidQuizBank
import com.lvyoubao.app.data.KidQuizEngine
import com.lvyoubao.app.data.KidQuizJudge
import org.junit.Assert.assertFalse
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
    fun engine_triggersAfterN_turnsAndLocksUntilCorrect() {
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

        val stillWrong = engine.submit("不知道")
        assertFalse(stillWrong.correct)
        assertTrue(engine.awaiting)

        val revealed = engine.submit("不会")
        assertFalse(revealed.correct)
        assertTrue(revealed.spoken.contains("正确答案是"))
        assertTrue(engine.awaiting)

        val right = engine.submit(correctOption(question))
        assertTrue(right.correct)
        assertFalse(engine.awaiting)
        assertTrue(engine.stars == 1)
    }

    @Test
    fun engine_doesNotRetriggerWhileLocked() {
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
}
