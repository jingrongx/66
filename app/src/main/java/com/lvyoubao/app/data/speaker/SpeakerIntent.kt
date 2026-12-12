package com.lvyoubao.app.data.speaker

/**
 * 语音口头管理与查询「说话人身份」的自然语言指令解析（纯 Kotlin，可 100% JVM 单测）：
 * 1. 口头注册：「记住我的声音，我是爸爸」「我是小明，记住我声音」「录入声纹，叫我妈妈」
 * 2. 口头查身份：「我是谁」「你听出我是谁了吗」「认出我的声音了吗」
 */
object SpeakerIntent {

    sealed class Action {
        data class Enroll(val name: String) : Action()
        data object WhoAmI : Action()
    }

    private val TAIL_PUNCT = charArrayOf('。', '！', '!', '？', '?', '，', ',', '、', ' ', '.', '～', '~')

    private val WHO_AM_I_PATTERNS = listOf(
        Regex("^(?:你?(?:知道|听出|认出)|猜猜)?我(?:现?在)?是谁(?:了吗|了没|吗|呀|啊|呢|了)?$"),
        Regex("^你(?:认出|听出|知道)(?:我的|这)?声音(?:了吗|了没|是谁吗|是谁了|是谁)?$"),
        Regex("^(?:现在|刚才)是谁在说话$"),
    )

    private val ENROLL_PATTERNS = listOf(
        // 「记住我的声音，我是爸爸」「帮我记住声音，叫我张叔」
        Regex("(?:记住|记下|保存|录入|登记|识别)(?:一下)?(?:我|当前|这个)?的?(?:声音|声纹).*?(?:我是|叫我|记成|设为|名字叫|名字是)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})$"),
        // 「我是爸爸，记住我的声音」「我叫小明，请记一下我的声纹」
        Regex("^(?:以后叫我|我是|我叫)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})[,，、\\s]*(?:请|帮我)?(?:记住|记下|保存|录入|登记)(?:一下)?(?:我|我现?在)?的?(?:声音|声纹)$"),
        // 「把我的声音记成妈妈」「把当前声纹存为小明」
        Regex("^(?:请|帮我)?把(?:我|刚才|当前)?的?(?:声音|声纹)(?:记成|存成|存为|设为|保存为|命名为)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})$"),
    )

    private val INVALID_NAMES = setOf(
        "声音", "声纹", "谁", "什么", "我", "你", "他", "她", "我的", "这个", "那个", "一下", "用户",
    )

    fun parse(rawText: String): Action? {
        val t = rawText.trim().trim(*TAIL_PUNCT)
        if (t.isBlank() || t.length > 40) return null

        for (p in WHO_AM_I_PATTERNS) {
            if (p.matches(t)) return Action.WhoAmI
        }

        for (p in ENROLL_PATTERNS) {
            val m = p.find(t) ?: continue
            val candidate = m.groupValues[1].trim(*TAIL_PUNCT)
            if (candidate.isNotEmpty() && candidate !in INVALID_NAMES) {
                return Action.Enroll(candidate)
            }
        }
        return null
    }
}
