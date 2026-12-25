package com.lvyoubao.app.data.speaker

import kotlinx.serialization.Serializable
import kotlin.math.sqrt

/**
 * 一个人与其他人的关系登记（可登记多人；没有登记的一律按陌生人对待）。
 * @property name 对方的称呼或姓名（可以是未录声纹的人）
 * @property relation 关系描述，如 爸爸/妈妈/儿子/女儿/妻子/丈夫/爷爷/奶奶/朋友/邻居
 * @property note 可选补充（如「在读三年级」「住隔壁」）
 */
@Serializable
data class PersonRelation(
    val name: String = "",
    val relation: String = "",
    val note: String = "",
)

/**
 * 家庭成员声纹档案（本地持久化，绝不上传云端）。
 * @property name 助手称呼（同时也是同名声样自动合并的键）
 * @property realName 真实姓名（可选）
 * @property birthDate 出生年月日（可选，YYYY-MM-DD 或任意可读文本）
 * @property gender 性别（可选：男/女/其他）
 * @property relations 与其他人的关系，可登记多人；未登记的按陌生人处理
 * @property embeddings L2 归一化后的历史声纹向量列表（同名声样自动合并，覆盖音量与音色波动）
 * @property isOwner 是否绑定为「机主（设备默认主用户）」，识别到此人时自动切回机主会话与记忆
 */
@Serializable
data class VoiceprintProfile(
    val id: String,
    val name: String,
    val personaNote: String = "",
    val embeddings: List<List<Float>> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val realName: String = "",
    val birthDate: String = "",
    val gender: String = "",
    val relations: List<PersonRelation> = emptyList(),
    val isOwner: Boolean = false,
) {
    /** 档案身份摘要：真实姓名与称呼不同时才并列展示 */
    fun identityLabel(): String =
        if (realName.isNotBlank() && realName != name) "$name（$realName）" else name
}

/**
 * 端侧声纹识别匹配器（纯 Kotlin 线性代数运算，支持 100% JVM 单元测试验证）。
 */
object VoiceprintMatcher {

    /** 单成员有效识别最低余弦相似度（兼顾手机麦克风 AAC 压缩与远近场波动的中文经验安全线） */
    const val DEFAULT_MIN_SCORE = 0.48f

    /** 多成员竞争时的最低优势分差，防止双成员分数接近时胡乱切人 */
    const val DEFAULT_MIN_MARGIN = 0.05f

    /** 超高置信直接放行的阈值：分数够高即使略低于常规间隔也足以确认 */
    const val HIGH_CONFIDENCE_SCORE = 0.72f

    sealed class MatchOutcome {
        data class Identified(
            val profile: VoiceprintProfile,
            val score: Float,
            val secondScore: Float,
            val margin: Float,
        ) : MatchOutcome()

        data class Ambiguous(
            val topName: String,
            val topScore: Float,
            val secondName: String,
            val secondScore: Float,
        ) : MatchOutcome()

        data class Unknown(
            val bestScore: Float,
            val bestCandidateName: String?,
        ) : MatchOutcome()
    }

    /** L2 归一化；零向量返回 null */
    fun l2Normalize(raw: FloatArray): FloatArray? {
        if (raw.isEmpty()) return null
        var normSq = 0.0
        for (v in raw) {
            if (!v.isFinite()) return null
            normSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(normSq)
        if (norm < 1e-8) return null
        val inv = (1.0 / norm).toFloat()
        return FloatArray(raw.size) { raw[it] * inv }
    }

    /** 计算两个同维向量的余弦相似度（范围为 -1f..1f） */
    fun cosineSimilarity(a: FloatArray, b: List<Float>): Float {
        if (a.size != b.size || a.isEmpty()) return -1f
        var dot = 0.0
        var normASq = 0.0
        var normBSq = 0.0
        for (i in a.indices) {
            val av = a[i].toDouble()
            val bv = b[i].toDouble()
            dot += av * bv
            normASq += av * av
            normBSq += bv * bv
        }
        val denom = sqrt(normASq) * sqrt(normBSq)
        if (denom < 1e-8) return -1f
        return (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    /**
     * 对某个成员的多条注册声纹求融合分。
     *
     * 同一个人允许多条声样（音量/情绪/设备差异），录取越多越稳。这里按 Top1/Top2/Top3
     * 加权（0.5/0.3/0.2，缺省样本时权重归一化），既保留最贴近的一次，又让多条样本共同
     * 抬升稳定性——解决「同名多声样却只按单条比、匹配度总是偏低」的问题。纯 JVM 可测。
     */
    fun scoreProfile(query: FloatArray, profile: VoiceprintProfile): Float {
        if (profile.embeddings.isEmpty()) return -1f
        val sorted = profile.embeddings
            .map { cosineSimilarity(query, it) }
            .filter { it > -0.5f }
            .sortedDescending()
        if (sorted.isEmpty()) return -1f
        val weights = floatArrayOf(0.5f, 0.3f, 0.2f)
        val use = minOf(weights.size, sorted.size)
        var score = 0f
        var weightSum = 0f
        for (i in 0 until use) {
            score += sorted[i] * weights[i]
            weightSum += weights[i]
        }
        val fused = score / weightSum
        // 融合分绝不低于最贴近的那条单样本分：用户反馈「匹配度总是不高」时，
        // 多录几条应只增不减，而不是被波动样本平均下去。
        return maxOf(fused, sorted[0]).coerceIn(-1f, 1f)
    }

    /**
     * 在已注册成员库中检索说话人身份，严格防御误判与跨成员串号。
     */
    fun identify(
        rawQuery: FloatArray,
        profiles: List<VoiceprintProfile>,
        minScore: Float = DEFAULT_MIN_SCORE,
        minMargin: Float = DEFAULT_MIN_MARGIN,
    ): MatchOutcome {
        val validProfiles = profiles.filter { it.embeddings.isNotEmpty() }
        if (validProfiles.isEmpty()) return MatchOutcome.Unknown(0f, null)
        val query = l2Normalize(rawQuery) ?: return MatchOutcome.Unknown(0f, null)

        data class Scored(val profile: VoiceprintProfile, val score: Float)
        val ranked = validProfiles
            .map { p -> Scored(p, scoreProfile(query, p)) }
            .sortedByDescending { it.score }

        val top = ranked.first()
        val second = ranked.getOrNull(1)
        val secondScore = second?.score ?: 0f
        val margin = if (second != null) top.score - secondScore else 1f

        if (top.score < minScore) {
            return MatchOutcome.Unknown(top.score.coerceAtLeast(0f), top.profile.name)
        }
        if (second != null && margin < minMargin && top.score < HIGH_CONFIDENCE_SCORE) {
            return MatchOutcome.Ambiguous(top.profile.name, top.score, second.profile.name, secondScore)
        }
        return MatchOutcome.Identified(
            profile = top.profile,
            score = top.score,
            secondScore = secondScore,
            margin = margin,
        )
    }
}
