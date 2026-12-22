package com.lvyoubao.app.data

/**
 * 群体情境层 + 推荐多样性（探索意愿状态变量）。
 *
 * 按用户的同行结构、体力档位与当前真实疲劳状态对旅行/生活建议进行加权，
 * 并通过探索意愿控制推荐结果在「稳妥经典 ↔ 小众探新」之间的偏向。
 * 纯函数设计，便于单元测试复用与多模式共享。
 */
object TravelContextProfile {

    data class Option(val id: String, val label: String, val desc: String)

    val companionOptions = listOf(
        Option("solo", "独自出行", "节奏自由，可安排灵活穿插与独行友好去处"),
        Option("couple", "两人伴侣", "兼顾氛围感、出片度与双人舒适节奏"),
        Option("family_kids", "亲子带娃", "优先平坦安全、有趣互动、有休息与卫生间配套"),
        Option("family_elder", "陪长辈", "严控步行与台阶爬升，优先无障碍、就近歇脚与清淡饮食"),
        Option("friends", "朋友结伴", "适合多人同玩、社交分享与特色体验"),
    )

    val fitnessOptions = listOf(
        Option("relaxed", "轻松慢逛", "单段步行建议 ≤15 分钟，少爬升、多歇脚"),
        Option("normal", "常规步行", "单段步行可接受 20~35 分钟，动静结合"),
        Option("active", "暴走拉练", "可接受高强度徒步与长距离探索，追求高信息密度"),
    )

    val explorationOptions = listOf(
        Option("classic", "稳妥经典", "优先口碑稳定、交通便利、不易踩雷的必去点"),
        Option("balanced", "均衡搭配", "经典地标为主，穿插 1~2 处顺路特色小店/冷门好去处"),
        Option("discover", "小众探新", "优先本地人常去、避开人流、有惊喜感的非热门去处"),
    )

    fun companionLabel(id: String): String =
        companionOptions.firstOrNull { it.id == id }?.label ?: "独自出行"

    fun fitnessLabel(id: String): String =
        fitnessOptions.firstOrNull { it.id == id }?.label ?: "常规步行"

    fun explorationLabel(id: String): String =
        explorationOptions.firstOrNull { it.id == id }?.label ?: "均衡搭配"

    /**
     * 生成注入大模型的【群体情境与推荐偏好】系统提示词。
     * 仅在存在真实疲劳分数（fatigueScore >= 0）时才提及疲劳值，绝不编造。
     */
    fun buildContextPrompt(
        settings: AiSettings,
        fatigueScore: Int = -1,
        fatigueBandLabel: String? = null,
    ): String {
        val comp = companionOptions.firstOrNull { it.id == settings.companionMode } ?: companionOptions.first()
        val fit = fitnessOptions.firstOrNull { it.id == settings.fitnessLevel } ?: fitnessOptions[1]
        val exp = explorationOptions.firstOrNull { it.id == settings.explorationLevel } ?: explorationOptions[1]

        val sb = StringBuilder()
        sb.append("【群体情境与推荐偏好 · 用户设置】")
        sb.append("同行结构：${comp.label}（${comp.desc}）；")
        sb.append("体力档位：${fit.label}（${fit.desc}）；")
        sb.append("探索意愿：${exp.label}（${exp.desc}）。")
        if (fatigueScore >= 0) {
            val band = fatigueBandLabel?.takeIf { it.isNotBlank() } ?: "未知"
            sb.append("当前实时疲劳积分：$fatigueScore/100（$band）。")
            if (fatigueScore >= 60) {
                sb.append("当前体力偏低，务必优先缩减步行距离并给出就近可歇脚的方案。")
            }
        }
        sb.append("在涉及路线、景点、餐饮或活动推荐时，请按上述情境与探索意愿主动加权筛选，给出更贴合且直接可执行的建议（不必复述本段设置）。")
        return sb.toString()
    }

    /**
     * 候选地点/方案的群体情境加权评分（0..100+）。
     * 用于排序或回测评估，不改动真实基础分。
     */
    fun weightCandidateScore(
        baseScore: Double,
        walkingMinutes: Int,
        isClassic: Boolean,
        isFamilyFriendly: Boolean,
        isAccessible: Boolean,
        settings: AiSettings,
        fatigueScore: Int = -1,
    ): Double {
        var score = baseScore

        // 同行结构权重
        when (settings.companionMode) {
            "family_elder" -> {
                score += if (isAccessible) 14.0 else -8.0
                if (walkingMinutes > 15) score -= (walkingMinutes - 15) * 0.8
            }
            "family_kids" -> {
                score += if (isFamilyFriendly) 12.0 else -4.0
                if (walkingMinutes > 20) score -= (walkingMinutes - 20) * 0.6
            }
            "couple" -> {
                if (walkingMinutes in 5..25) score += 4.0
            }
            "friends" -> {
                if (!isClassic) score += 3.0
            }
        }

        // 体力档位 + 真实疲劳积分权重
        val maxComfortMin = when (settings.fitnessLevel) {
            "relaxed" -> 15
            "active" -> 45
            else -> 25
        }
        val fatiguePenaltyFactor = if (fatigueScore >= 60) 1.6 else if (fatigueScore >= 40) 1.1 else 0.7
        if (walkingMinutes > maxComfortMin) {
            score -= (walkingMinutes - maxComfortMin) * 0.6 * fatiguePenaltyFactor
        }

        // 探索意愿（推荐多样性）权重
        when (settings.explorationLevel) {
            "classic" -> score += if (isClassic) 10.0 else -5.0
            "discover" -> score += if (isClassic) -4.0 else 12.0
            else -> Unit // balanced 不做强烈偏向
        }

        return score
    }
}
