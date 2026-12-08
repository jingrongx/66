package com.lvyoubao.app.ui.common

import android.content.Context
import android.os.SystemClock
import com.lvyoubao.app.data.LogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * 经典串行通话的「免按模式」：复用连续对话引擎（VAD 自动断句 + 半双工收放），
 * 把 ASR→LLM→TTS 串行三段转出豆包全双工的手感——全程不按任何键：说完自动问，
 * 回答完整播完，直到挂断。
 *
 * 回声防线（回答绝不可能变成问题）：
 * - 引擎播报期间不收听（灵敏度 0）+ 播后 [ContinuousConversation.Config.postTtsBlackoutMs]
 *   静默期丢混响尾音——无 AEC 设备（机器人 BSP 两项系统音效都不可用）的物理保证；
 * - [EchoGuard] 内容比对兜底：转写与最近播出文本重合即丢弃；
 * - 极短碎片词（嗯/啊）过滤。
 *
 * 断句（边说边想的人）：引擎的静音收段上限管不了 2~6 秒的思考停顿，所以候选段收上来
 * **先不发送**——先由 [judgeCompleteness] 做语义完整性裁决：
 * - 完整 → 立刻派发（纠错后发送）；
 * - 不完整/判不了 → 继续听，后续段转写文本拼接到同一条 pending 上再裁决；
 *   静默超过 [TURN_SILENCE_BUDGET_MS]（从最后一次人声算）就强制派发，绝不卡死。
 * 代价是完整问句多一次小裁决调用（约 1 秒），换来思考停顿不再被腰斩。
 */
class HandsFreeCallSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val asrKey: String,
    private val dialect: Boolean,
    /** 语义完整性裁决：true=完整 false=不完整 null=判不了（继续等静默预算） */
    private val judgeCompleteness: suspend (String) -> Boolean?,
    private val listener: Listener,
) {

    interface Listener {
        /** 一轮话说完（可能由多段拼接；已过碎片词过滤与回声比对），调用方负责发送 */
        fun onTranscript(text: String)

        /** 「插话打断」按钮路径：调用方停 TTS 并取消在途回答 */
        fun onInterrupt()

        /** 麦克风打不开等硬故障：调用方提示（通话还能挂断重进） */
        fun onBroken(message: String)
    }

    private var engine: ContinuousConversation? = null
    private var ttsJob: Job? = null

    /** 在途转写任务：新一来的段会取消它（最新一句话赢） */
    private var asrJob: Job? = null

    /** 本轮已拼接但还没派发的转写文本（null=没有待发的话） */
    private var pendingText: String? = null

    /** 「等他说完」的等待任务：静默预算到了就强制派发 pendingText */
    private var turnWaitJob: Job? = null

    fun start() {
        if (engine != null) return
        val session = ContinuousConversation(
            context,
            config = ContinuousConversation.Config(
                silenceEndMs = 800L,        // 说完 0.8 秒收段（adaptiveSilence 会跟语速自动放宽）
                adaptiveSilence = true,     // 收段门槛跟语速自动放宽；更长的思考停顿交给语义裁决
                minSpeechMs = 300L,
                peakDropDb = 16f,           // 电平掉到峰值以下 16dB 即收，嘈杂屋子不拖长句
                // 半双工铁律：播报期间不收听、播完 1 秒静默期后才收——回答绝不可能变成问题。
                // 打断只认「插话打断」按钮；灵敏度设置只管待机唤醒，与通话无关
                bargeInSensitivity = 0,
                postTtsBlackoutMs = 1_000L,
                // 通话里没有「待机」概念，退出只认挂断，空闲不收麦
                idleTimeoutMs = 0L,
                denoise = true,
            ),
            listener = object : ContinuousConversation.Listener {
                override fun onSpeechStart() {
                    // 轻量即时反馈；发送决策在候选段转写与语义裁决之后
                }

                override fun onUtterance(wav: File, snrDb: Float) {
                    // 引擎不会停（下一句接着听）。先停掉「等他说完」的等待，这段送转写后
                    // 与 pending 拼接、重新裁决
                    turnWaitJob?.cancel()
                    asrJob?.cancel()
                    asrJob = scope.launch {
                        val text = transcribe(wav, snrDb) ?: return@launch
                        onCandidate(text)
                    }
                }

                override fun onBargeIn() {
                    // 半双工模式下引擎不会触发（播报期纯丢弃）
                }

                override fun onAutoTimeout() {
                    // idleTimeoutMs=0 不会走到这里
                }

                override fun onError(message: String) {
                    listener.onBroken(message)
                }
            },
        )
        engine = session
        // TTS 播报状态喂给引擎：播报中帧不收 + 播后静默期。
        // LiveTtsSession（边生成边播）与整段朗读都走 TtsPlayer 的音轨，看这一个状态就够。
        ttsJob = scope.launch {
            TtsPlayer.state.collect { st ->
                session.setTtsActive(st is TtsPlayer.State.Speaking || st is TtsPlayer.State.Loading)
            }
        }
        session.start()
    }

    fun stop() {
        asrJob?.cancel()
        asrJob = null
        turnWaitJob?.cancel()
        turnWaitJob = null
        pendingText = null
        ttsJob?.cancel()
        ttsJob = null
        engine?.stop()
        engine = null
    }

    /** 一段转写落地：拼进本轮 → 语义裁决 → 完整就派发，不完整就继续等后文 */
    private suspend fun onCandidate(text: String) {
        val prev = pendingText
        pendingText = if (prev.isNullOrBlank()) text else joinTurn(prev, text)
        val merged = pendingText ?: return
        LogStore.log("call", "免按：待裁决「$merged」")
        val complete = judgeCompleteness(merged)
        if (complete == true) {
            LogStore.log("call", "免按：语义完整，直接发")
            dispatchTurn(merged)
            return
        }
        // 不完整（或判不了）：继续听后文；静默预算（从最后一次人声算）到了强制发，防卡死
        LogStore.log("call", "免按：语义不完整/判不了，继续听（静默预算 ${TURN_SILENCE_BUDGET_MS / 1000}s）")
        turnWaitJob?.cancel()
        turnWaitJob = scope.launch {
            while ((engine?.currentSilenceMs() ?: Long.MAX_VALUE) < TURN_SILENCE_BUDGET_MS) {
                delay(300)
            }
            pendingText?.let {
                LogStore.log("call", "免按：静默预算到，按现状发「$it」")
                dispatchTurn(it)
            }
        }
    }

    /** 派发一轮：播报还在放（按钮打断外的安全网）先停，再交给调用方纠错+发送 */
    private fun dispatchTurn(text: String) {
        turnWaitJob?.cancel()
        turnWaitJob = null
        pendingText = null
        val st = TtsPlayer.state.value
        if (st is TtsPlayer.State.Speaking || st is TtsPlayer.State.Loading) {
            listener.onInterrupt()
        }
        listener.onTranscript(text)
    }

    /** 拼接两段：前段句尾有标点直接接，否则补逗号；后段去掉开头的标点 */
    private fun joinTurn(a: String, b: String): String {
        val tail = a.trimEnd()
        val head = b.trimStart().trimStart('，', ',', '。', '！', '？', '；', ';')
        if (head.isEmpty()) return tail
        val needPunct = tail.isNotEmpty() && tail.last().isLetterOrDigit()
        return tail + (if (needPunct) "，" else "") + head
    }

    /** 转写一段：太弱/太碎/失败都静默丢弃（通话里不打扰），成功返回干净文本 */
    private suspend fun transcribe(wav: File, snrDb: Float): String? {
        // 近讲 25~40dB，隔房间/电视串音 <12dB（引擎注释里的实测口径）：
        // 免按通话允许稍微远一点喊，但隔屋人声坚决不进对话
        if (snrDb < 12f) {
            LogStore.log("call", "免按：本段太弱（${"%.0f".format(snrDb)}dB），丢弃")
            wav.delete()
            return null
        }
        val recMs = ((wav.length() - 44).coerceAtLeast(0)) / 32
        val t0 = SystemClock.elapsedRealtime()
        val res = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                SpeechInput.transcribeFile(wav, asrKey, dialect)
            }
        } finally {
            // 转写被新来的段取消时也要删临时文件，别在 cacheDir 攒垃圾
            wav.delete()
        }
        val text = res.getOrNull()?.trim().orEmpty()
        LogStore.log(
            "call",
            "免按：录音 ${recMs}ms 转写 ${SystemClock.elapsedRealtime() - t0}ms「$text」",
        )
        // 转写失败静默：网络抖一下就整句丢给用户重说，比弹错误更顺
        if (res.isFailure) {
            LogStore.log("call", "免按：转写失败 ${res.exceptionOrNull()?.message}")
            return null
        }
        // 极短碎片词（嗯/啊/单字）当没说，继续听下一句
        if (WakeHub.isFragmentUtterance(text)) return null
        // 回声内容比对：转写和最近 15 秒播出过的文本重合，就是喇叭余音被听成了话——
        // 丢弃，绝不自己问自己答（引擎层播报期不采段+播后静默期，这里兜更长的尾巴）
        val spokenRecent = TtsPlayer.recentSpokenForEcho()
        if (EchoGuard.looksLikeEcho(text, spokenRecent)) {
            LogStore.log("call", "免按：转写与播报内容重合，判回声丢弃「$text」")
            return null
        }
        return text
    }

    companion object {
        /** 「等他说完」的静默预算：距最后一次人声这么多毫秒还没下文，就把已拼到的内容强制派发 */
        const val TURN_SILENCE_BUDGET_MS = 8_000L
    }
}
