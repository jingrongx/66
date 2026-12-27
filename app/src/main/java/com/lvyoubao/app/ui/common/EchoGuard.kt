package com.lvyoubao.app.ui.common

/**
 * 免按通话的回声内容比对：喇叭刚念过的文本和麦克风转写出来的文本重合度太高，
 * 就是设备在听自己（单麦 AEC 压不干净的播报余音），宁可丢弃也不能当成新问题发出去——
 * 否则就是「自己问自己答」的自环，答题越答越多、费用跟着烧。
 *
 * 纯文本判断（无 Android 依赖），引擎层负责在播报期间不采段，这里兜住播报刚停的余音。
 */
object EchoGuard {

    /**
     * 归一化：只留字母，小写、去标点空白；**数字与数字汉字整类丢掉**——
     * LLM 写「12公里」、喇叭念「十二公里」、ASR 再转回来可能是「12公里」也可能
     * 是「十二公里」，读法没法定向对齐，干脆两边都不比数字，只比文字骨架。
     */
    fun normalize(s: String): String = buildString {
        for (c in s) {
            if (c.isDigit()) continue
            if (NUMERAL_CHARS.indexOf(c) >= 0) continue
            if (c.isLetter()) append(c.lowercaseChar())
        }
    }

    private const val NUMERAL_CHARS = "零〇一二两三四五六七八九十百千万亿"

    /**
     * 转写 [transcript] 是否像 [spokenRecent]（最近播出文本）的回声：
     * - 转写整段包含在播出文本里 → 回声（最常见的形态：设备念什么就「听到」什么）；
     * - 最长公共子串占转写的比例 ≥ [ratio]（ASR 对喇叭音常有错字，整段包含会失手）；
     * - 转写长度 ≥ 5 时，相邻双字（bigram）命中播出文本的比例 ≥ [bigramRatio]（兜住跳字/散落错字）。
     * 太短的转写不判（「嗯」「好的」这类碎片由碎片词过滤负责，误杀率要压低）。
     */
    fun looksLikeEcho(
        transcript: String,
        spokenRecent: String,
        minLen: Int = 4,
        ratio: Double = 0.55,
        bigramRatio: Double = 0.50,
    ): Boolean {
        val t = normalize(transcript)
        if (t.length < minLen) return false
        val s = normalize(spokenRecent)
        if (s.isEmpty()) return false
        if (s.contains(t)) return true
        if (longestCommonSubstring(t, s).toDouble() / t.length >= ratio) return true
        if (t.length >= 5) {
            val totalBigrams = t.length - 1
            var hit = 0
            for (i in 0 until totalBigrams) {
                val bg = t.substring(i, i + 2)
                if (s.contains(bg)) hit++
            }
            if (hit.toDouble() / totalBigrams >= bigramRatio) return true
        }
        return false
    }

    /** 最长公共子串长度（两串都很短，O(n·m) 滚动数组足够） */
    internal fun longestCommonSubstring(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var best = 0
        var prev = IntArray(b.length + 1)
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                if (cur[j] > best) best = cur[j]
            }
            prev = cur.also { cur = prev }
        }
        return best
    }
}
