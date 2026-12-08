package com.lvyoubao.app.ui.common

import android.content.Context
import android.os.SystemClock
import com.lvyoubao.app.data.LogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * 经典串行通话的「免按模式」：复用连续对话引擎（VAD 自动断句 + 播报中真·语音打断），
 * 把 ASR→LLM→TTS 串行三段转出豆包全双工的手感——全程不按任何键：说完自动问，
 * 回答播到一半开口就能打断，打完接着听，直到挂断。
 *
 * 与豆包全双工的差别只在管道：豆包是云端一条 S2S 流（按时长计费）；这里是本地三段
 * 各自计费，费用与按住说话完全一样，省掉的是「每句都要按住」这个动作。
 *
 * 回声防线（喇叭在念回答时不能把自己的声音当成新的一句，也不能掐掉自己的回答）：
 * - 引擎播报期间攒「打断候选段」但**不因电平停播**——无 AEC 设备自己的声音
 *   轻松越过打断阈值，瞬时打断 = 回答只出两三个字就被掐；
 * - 候选段转写后由 [EchoGuard] 裁决：与最近播出文本重合 → 回声丢弃、播报继续；
 *   是真人话 → 先停播报/取消在途回答再发问（打断因此晚 1~2 秒，值得）；
 * - 转写成品再过碎片词过滤（「嗯」「啊」不上对话）；
 * - 设备回声实在压不住时，设置里的「语音打断灵敏度」调到 0——还是免按（自动断句照常），
 *   只是播报期间不监听，等它念完再说话。
 *
 * 转写要一两秒，这期间用户接着说是允许的：新一到的段立刻取消在途转写（最新的一句话赢），
 * 与全双工「打断即改口」同一语义。
 */
class HandsFreeCallSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val asrKey: String,
    private val dialect: Boolean,
    private val listener: Listener,
) {

    interface Listener {
        /** 一句话转写完成（已过碎片词过滤），调用方负责发送 */
        fun onTranscript(text: String)

        /** 播报中被真人开口打断：调用方立刻停 TTS 并取消在途回答 */
        fun onInterrupt()

        /** 麦克风打不开等硬故障：调用方提示（通话还能挂断重进） */
        fun onBroken(message: String)
    }

    private var engine: ContinuousConversation? = null
    private var ttsJob: Job? = null

    /** 在途转写任务：新一来的段会取消它（最新一句话赢） */
    private var asrJob: Job? = null

    fun start() {
        if (engine != null) return
        val session = ContinuousConversation(
            context,
            config = ContinuousConversation.Config(
                silenceEndMs = 800L,        // 说完 0.8 秒收段（adaptiveSilence 会跟语速自动放宽）
                adaptiveSilence = true,     // 老人语速慢：本句停过 1 秒就等 1.6 秒再收，不切半句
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
                    // 轻量即时反馈；打断决策在候选段转写裁决之后
                }

                override fun onUtterance(wav: File, snrDb: Float) {
                    // 引擎不会停（下一句接着听），这里只管把这段送转写
                    asrJob?.cancel()
                    asrJob = scope.launch {
                        val text = transcribe(wav, snrDb) ?: return@launch
                        // 播报还在放 = 这句是播报中插进来的真人话（回声已被 transcribe 丢弃）：
                        // 先停播报、取消在途回答，再把这句发出去；播报自己放完了就不用打断
                        val st = TtsPlayer.state.value
                        if (st is TtsPlayer.State.Speaking || st is TtsPlayer.State.Loading) {
                            listener.onInterrupt()
                        }
                        listener.onTranscript(text)
                    }
                }

                override fun onBargeIn() {
                    // 引擎 v0.9.102 起不再在播报期触发（瞬时电平分不开自己和真人），
                    // 打断改在 onUtterance 转写裁决后派发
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
        // TTS 播报状态喂给引擎：播报中帧不进段 + 抬打断阈值/起振静默窗，半双工档(0)纯丢弃。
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
        ttsJob?.cancel()
        ttsJob = null
        engine?.stop()
        engine = null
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
        val t0 = SystemClock.elapsedRealtime()
        val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SpeechInput.transcribeFile(wav, asrKey, dialect)
        }
        val recMs = ((wav.length() - 44).coerceAtLeast(0)) / 32
        wav.delete()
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
        // 丢弃，绝不自己问自己答（引擎层播报期不采段，这里兜住播报刚停的余音）
        val spokenRecent = TtsPlayer.recentSpokenForEcho()
        if (EchoGuard.looksLikeEcho(text, spokenRecent)) {
            LogStore.log("call", "免按：转写与播报内容重合，判回声丢弃「$text」")
            return null
        }
        return text
    }
}
