package com.lvyoubao.app.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 跨通话、跨模式（普通 / 大字 / 灵动）的出题去重记忆。
 *
 * 之前每台 KidQuizEngine 都是新建的，lastPrompt 只记本次通话的上一题：
 * 于是「每次通话第一题」经常又是「1 加 1 等于几」，孩子连着听见同一道题就失去兴趣。
 * 这里把最近出过的题落在本机，出题时整段喂给大模型当 avoid 列表，
 * 本地题库兜底时也按同一份名单过滤。只存题目文本，不存答案、不上传。
 */
object KidQuizHistory {

    private const val PREFS_NAME = "kid_quiz_history"
    private const val KEY_PROMPTS = "prompts"
    private const val MAX_KEEP = 24

    @Volatile
    private var prefs: SharedPreferences? = null
    private val lock = Any()
    private val remembered = ArrayDeque<String>()

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = p
        synchronized(lock) {
            remembered.clear()
            val raw = runCatching { p.getString(KEY_PROMPTS, null) }.getOrNull().orEmpty()
            if (raw.isNotBlank()) {
                raw.split('\n').map { it.trim() }.filter { it.isNotBlank() }.takeLast(MAX_KEEP)
                    .forEach { remembered.addLast(it) }
            }
        }
    }

    /** 最近出过的题（越靠后越新）；AI 出题只认最后 6 条，本地兜底用全部 */
    fun recent(): List<String> = synchronized(lock) { remembered.toList() }

    fun remember(prompt: String) {
        val p = prompt.trim()
        if (p.isBlank()) return
        synchronized(lock) {
            remembered.removeAll { it == p }
            remembered.addLast(p)
            while (remembered.size > MAX_KEEP) rememberDropFirst()
            prefs?.edit()?.putString(KEY_PROMPTS, remembered.joinToString("\n"))?.apply()
        }
    }

    private fun rememberDropFirst() {
        if (remembered.isNotEmpty()) remembered.removeFirst()
    }

    /** 仅测试用：清掉进程内记忆，避免用例之间互相污染 */
    internal fun clearForTest() {
        synchronized(lock) { remembered.clear() }
    }
}
