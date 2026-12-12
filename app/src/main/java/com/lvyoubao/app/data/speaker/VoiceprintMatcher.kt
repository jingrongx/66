package com.lvyoubao.app.data.speaker

import kotlinx.serialization.Serializable
import kotlin.math.sqrt

/**
 * 家庭成员声纹档案（本地持久化，绝不上传云端）。
 * @property embeddings L2 归一化后的历史声纹向量列表（最多保留 5 条，覆盖日常音量与音色波动）
 */
@Serializable
data class VoiceprintProfile(
    val id: String,
    val name: String,
    val personaNote: String = "",
    val embeddings: List<List<Float>> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * 端侧声纹识别匹配器（纯 Kotlin 线性代数运算，支持 100% JVM 单元测试验证）。
 */
object VoiceprintMatcher {

    /** 单成员有效识别最低余弦相似度（3D-Speaker CAM++ 中文场景经验安全线） */
    const val DEFAULT_MIN_SCORE = 0.56f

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
     * 对某个成员的多条注册声纹求融合分：
     * 取最高分 × 0.65 + Top2 均值 × 0.35（兼顾最贴近场景与日常稳定性）。
     */
    fun scoreProfile(query: FloatArray, profile: VoiceprintProfile): Float {
        if (profile.embeddings.isEmpty()) return -1f
        var top1 = -1f
        var top2 = -1f
        for (emb in profile.embeddings) {
            val s = cosineSimilarity(query, emb)
            if (s > top1) {
                top2 = top1
                top1 = s
            } else if (s > top2) {
                top2 = s
            }
        }
        if (top1 < -0.5f) return -1f
        return if (top2 > -0.5f) {
            val top2Mean = (top1 + top2) * 0.5f
            top1 * 0.65f + top2Mean * 0.35f
        } else {
            top1
        }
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
