package com.lvyoubao.app

import com.lvyoubao.app.data.speaker.PersonGraph
import com.lvyoubao.app.data.speaker.PersonRelation
import com.lvyoubao.app.data.speaker.VoiceprintMatcher
import com.lvyoubao.app.data.speaker.VoiceprintProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 人物关系图与同名多声样融合的纯 JVM 单测 */
class PersonGraphTest {

    @Test
    fun `关系登记支持一对多并生成反向关系`() {
        val profiles = listOf(
            VoiceprintProfile(
                id = "1", name = "爸爸", realName = "张三", birthDate = "1980-05-01", gender = "男",
                relations = listOf(
                    PersonRelation("妈妈", "妻子"),
                    PersonRelation("小明", "儿子"),
                    PersonRelation("隔壁老王", "朋友"),
                ),
            ),
            VoiceprintProfile(id = "2", name = "妈妈", relations = listOf(PersonRelation("爸爸", "丈夫"))),
            VoiceprintProfile(id = "3", name = "小明", birthDate = "2018-09-10"),
        )
        val dadRels = PersonGraph.relationsFor("爸爸", profiles)
        assertTrue(dadRels.any { it.target == "妈妈" && it.relation == "妻子" && !it.derived })
        assertTrue(dadRels.any { it.target == "小明" && it.relation == "儿子" })
        assertTrue(dadRels.any { it.target == "隔壁老王" && it.relation == "朋友" })

        // 小明档案没填关系，但爸爸登记了「儿子=小明」，反向推断「爸爸」关系
        val kidRels = PersonGraph.relationsFor("小明", profiles)
        assertTrue(kidRels.any { it.target == "爸爸" && it.derived })

        val block = PersonGraph.buildBlock(profiles)
        assertTrue(block.contains("姓名 张三"))
        assertTrue(block.contains("出生 1980-05-01"))
        assertTrue(block.contains("性别 男"))
        assertTrue("实际 block：\n$block", block.contains("爸爸（张三） 的妻子是 妈妈"))
        assertTrue(block.contains("陌生人"))
    }

    @Test
    fun `未登记任何人时明确按陌生人处理`() {
        val block = PersonGraph.buildBlock(
            listOf(VoiceprintProfile(id = "1", name = "小明", relations = emptyList())),
        )
        assertTrue(block.contains("未登记任何关系"))
        assertTrue(block.contains("陌生人"))
        assertTrue(block.contains("目前只登记了一位成员"))
        assertEquals("", PersonGraph.buildBlock(emptyList()))
    }

    @Test
    fun `同名多声样融合分高于单条且不受无关低分样本影响`() {
        val base = VoiceprintMatcher.l2Normalize(floatArrayOf(1f, 0.1f, 0f, 0f))!!.toList()
        val noisy = VoiceprintMatcher.l2Normalize(floatArrayOf(0.95f, 0.15f, 0.05f, 0f))!!.toList()
        val query = VoiceprintMatcher.l2Normalize(floatArrayOf(0.98f, 0.12f, 0.02f, 0f))!!
        val single = VoiceprintProfile(id = "1", name = "爸爸", embeddings = listOf(base))
        val multi = VoiceprintProfile(id = "1", name = "爸爸", embeddings = listOf(base, noisy))
        val scoreSingle = VoiceprintMatcher.scoreProfile(query, single)
        val scoreMulti = VoiceprintMatcher.scoreProfile(query, multi)
        assertTrue("多声样融合分 $scoreMulti 不应低于最贴近的单条 $scoreSingle", scoreMulti >= scoreSingle - 1e-5f)

        val other = VoiceprintMatcher.l2Normalize(floatArrayOf(0f, 0f, 1f, 0f))!!.toList()
        val withNoiseSample = VoiceprintProfile(id = "1", name = "爸爸", embeddings = listOf(base, other))
        val scoreWithNoise = VoiceprintMatcher.scoreProfile(query, withNoiseSample)
        assertTrue("无关样本不应把分数拉到比单条还低太多", scoreWithNoise > 0.6f)
        assertFalse(scoreWithNoise.isNaN())
    }

    @Test
    fun `档案身份摘要在姓名与称呼不同时并列展示`() {
        val p = VoiceprintProfile(id = "1", name = "爸爸", realName = "张三")
        assertEquals("爸爸（张三）", p.identityLabel())
        assertEquals("小明", VoiceprintProfile(id = "2", name = "小明").identityLabel())
    }
}
