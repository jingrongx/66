package com.lvyoubao.app.ui.common

import android.content.Context
import android.os.SystemClock
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.data.duplex.AecManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** 经典串行免按通话的感知阶段，供界面及时反馈（消除用户说完干等怀疑漏听） */
enum class CallSpeechPhase {
    LISTENING,
    HEARING,
    RECOGNIZING,
}

class HandsFreeCallSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val asrKey: String,
    private val dialect: Boolean,
    /** 允许播报期间采集打断候选段：0=纯半双工，>0=硬件AEC/软件AEC/耳机/听筒下支持开口打断+EchoGuard裁决 */
    private val bargeInSensitivity: Int = 0,
    /** 是否启用端侧 SpeexDSP 软件 AEC（当硬件 AEC 不可用/失效或走媒体绕过通道时为 true） */
    private val enableSoftwareAec: Boolean = false,
    /** 语义完整性裁决：true=完整 false=不完整 null=判不了（继续等静默预算） */
    private val judgeCompleteness: suspend (String) -> Boolean?,
    private val listener: Listener,
    /** 可选：与云端转写并发运行的端侧声纹识别钩子（文件删除前完成） */
    private val onIdentifyAudio: (suspend (File) -> Unit)? = null,
    /** 出题卡等答案窗口：序号答题（「第一个」/单字答案）立即派发，不等语义裁决、不被碎片词过滤 */
    private val isQuizAnswerWindow: () -> Boolean = { false },
    /** 语音识别模型：deepseek_asr 走官方 /v1/tools/asr（用 deepSeekKey）；其余走硅基流动 asrKey */
    private val asrModel: String = "",
    private val deepSeekKey: String = "",
) {

    interface Listener {
        /** 一轮话说完（可能由多段拼接；已过碎片词过滤与回声比对），调用方负责发送 */
        fun onTranscript(text: String)

        /** 「插话打断」按钮路径或播报期确认真人打断：调用方停 TTS 并取消在途回答 */
        fun onInterrupt()

        /** 麦克风打不开等硬故障：调用方提示（通话还能挂断重进） */
        fun onBroken(message: String)

        /** 感知阶段变化（正在听 / 听到开口 / 正在识别） */
        fun onPhase(phase: CallSpeechPhase) {}

        /**
         * 这句话没能进对话（太弱 / 转写失败）：界面短时提示，别让用户干等。
         * 回声与碎片词丢弃**不走这里**——那不是用户说的话，提示了反而莫名其妙。
         */
        fun onNotice(message: String) {}
    }

    private var engine: ContinuousConversation? = null
    private var ttsJob: Job? = null

    /** 在途转写任务：串行排队，新段等旧段落地——绝不取消，否则那段话凭空消失 */
    private var asrJob: Job? = null
    private val inFlightAsr = AtomicInteger(0)

    /** 语义裁决任务：本地判悬空才起，结果回来时若 pending 已变就作废 */
    private var judgeJob: Job? = null

    /** 本轮已拼接但还没派发的转写文本（null=没有待发的话） */
    private var pendingText: String? = null

    /** 「等他说完」的等待任务：静默预算到了就强制派发 pendingText */
    private var turnWaitJob: Job? = null

    fun start() {
        if (engine != null) return
        // 通话期间用不上唤醒词，停喂省下端侧 KWS 67% 实时 CPU，把算力留给采集与流式播放
        LocalKws.pause()
        listener.onPhase(CallSpeechPhase.LISTENING)
        SpeechInput.warmUp()
        val session = ContinuousConversation(
            context,
            config = ContinuousConversation.Config(
                silenceEndMs = 1_350L,      // 说完约 1.35 秒收段（防止换气/思考停顿被抢先截断）
                adaptiveSilence = true,     // 收段门槛跟语速自动放宽（上限 2.2s）；悬空半句再交完整性裁决
                minSpeechMs = 240L,
                peakDropDb = 24f,           // 温和峰值回落兜底：防风扇拖死，不误杀句中轻重音起伏
                onsetMarginDb = 10f,        // 相对底噪抬升 10dB 起振
                minOnsetDb = -40f,          // 抬高绝对起振底线，压制远场电视呢喃与机器自噪误触发
                standbyVadMin = 0.25f,      // 过滤明显非人声脉冲
                onsetRunFrames = 2,         // 160ms 起振，兼顾首字与抗瞬态碰响
                sustainMarginDb = 6f,       // 维持说话门限比起振放宽 6dB，防止句中轻音节截断
                sustainVadMin = 0.35f,
                bargeInSensitivity = bargeInSensitivity,
                postTtsBlackoutMs = if (bargeInSensitivity > 0) 800L else 1_200L,
                // 半双工模式（含单麦机器人外放）彻底关闭软静默，杜绝播报尾音/混响被误收录
                postTtsSoftListen = bargeInSensitivity > 0,
                // 通话里没有「待机」概念，退出只认挂断，空闲不收麦
                idleTimeoutMs = 0L,
                denoise = true,
                segmentFilter = AudioSegmentFilter.Config(),
                enableSileroVadGate = true,
                enableSoftwareAec = enableSoftwareAec,
            ),
            listener = object : ContinuousConversation.Listener {
                override fun onSpeechStart() {
                    EdgeTts.warmUp()
                    listener.onPhase(CallSpeechPhase.HEARING)
                }

                override fun onSpeechEnd() {
                    listener.onPhase(CallSpeechPhase.RECOGNIZING)
                }

                override fun onUtterance(wav: File, snrDb: Float) {
                    onUtteranceWithMeta(wav, snrDb, duringTts = false)
                }

                override fun onUtteranceWithMeta(wav: File, snrDb: Float, duringTts: Boolean) {
                    turnWaitJob?.cancel()
                    inFlightAsr.incrementAndGet()
                    val prev = asrJob
                    asrJob = scope.launch {
                        try {
                            prev?.join()
                            val text = transcribe(wav, snrDb, duringTts)
                            if (text == STOP_ONLY_SENTINEL) {
                                listener.onInterrupt()
                            } else if (text != null) {
                                onCandidate(text)
                            }
                        } finally {
                            if (inFlightAsr.decrementAndGet() <= 0 &&
                                engine?.isSpeakingNow() != true
                            ) {
                                listener.onPhase(CallSpeechPhase.LISTENING)
                            }
                        }
                    }
                }

                override fun onBargeIn() {}

                override fun onAutoTimeout() {}

                override fun onError(message: String) {
                    listener.onBroken(message)
                }
            },
        )
        engine = session
        // TTS 播报状态喂给引擎：播报中停听或进候选打断 + 播后软静默期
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
        judgeJob?.cancel()
        judgeJob = null
        turnWaitJob?.cancel()
        turnWaitJob = null
        pendingText = null
        inFlightAsr.set(0)
        ttsJob?.cancel()
        ttsJob = null
        engine?.stop()
        engine = null
        // 挂断后把耳朵还给待机唤醒（模型不卸载，只是恢复喂帧）
        LocalKws.resume()
    }

    /** 一段转写落地：拼进本轮 → 判完整性 → 完整就派发，悬空就等后文 */
    private suspend fun onCandidate(text: String) {
        val prev = pendingText
        pendingText = if (prev.isNullOrBlank()) text else joinTurn(prev, text)
        val merged = pendingText ?: return
        if (isQuizAnswerWindow()) {
            // 「第一个」以「一个」结尾会被判成悬空半句，等 1~2 秒大模型裁决、再等 2.5 秒静默预算，
            // 孩子听到的就是「说第一个没反应」。答题窗口内直接派发，交给本地秒判。
            LogStore.log("call", "免按：答题窗口，不等裁决直接派发「$merged」")
            dispatchTurn(merged)
            return
        }

        judgeJob?.cancel()
        judgeJob = null
        turnWaitJob?.cancel()
        turnWaitJob = null

        // 本地先验：完整问句立刻走，一次网络往返都不加
        if (!looksIncomplete(merged)) {
            LogStore.log("call", "免按：本地判完整，直接发「$merged」")
            dispatchTurn(merged)
            return
        }

        // 句尾悬空：此刻用户本来就在停顿思考，裁决的往返时间不落到首字延迟上
        LogStore.log("call", "免按：句尾悬空，等裁决/后文「$merged」")
        val target = merged
        judgeJob = scope.launch {
            val complete = judgeCompleteness(target)
            // 裁决回来时 pending 若已被新段改写，这条结果作废（新段会重新起裁决）
            if (pendingText != target) return@launch
            if (complete == true) {
                LogStore.log("call", "免按：裁决完整，直接发")
                dispatchTurn(target)
            } else {
                LogStore.log("call", "免按：裁决${if (complete == null) "判不了" else "不完整"}，继续听")
            }
        }
        // 兜底：静默预算（从最后一次人声算）到了且当前没有正在说/正在转写的段，才强制派发
        turnWaitJob = scope.launch {
            while (
                (engine?.currentSilenceMs() ?: Long.MAX_VALUE) < TURN_SILENCE_BUDGET_MS ||
                engine?.isSpeakingNow() == true ||
                inFlightAsr.get() > 0
            ) {
                delay(200)
            }
            pendingText?.let {
                LogStore.log("call", "免按：静默预算到，按现状发「$it」")
                dispatchTurn(it)
            }
        }
    }

    /** 派发一轮：播报还在放（或刚触发了播报期打断）先停，再交给调用方纠错+发送 */
    private fun dispatchTurn(text: String) {
        judgeJob?.cancel()
        judgeJob = null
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

    /** 转写一段：极弱/碎片/回声/失败处理，成功返回干净文本（播报期喊「停」返回打断哨兵） */
    private suspend fun transcribe(wav: File, snrDb: Float, duringTts: Boolean): String? {
        val recMs = ((wav.length() - 44).coerceAtLeast(0)) / 32
        // 仅极低信噪比且很短的纯底噪才本地直丢；正常轻声/桌边说话交给云端 ASR 决定，避免误漏听
        if (snrDb < 6f && recMs < 700L) {
            LogStore.log("call", "免按：本段太弱（${"%.0f".format(snrDb)}dB, ${recMs}ms），静默丢弃")
            wav.delete()
            return null
        }
        val t0 = SystemClock.elapsedRealtime()
        val res = try {
            coroutineScope {
                val idJob = onIdentifyAudio?.let { cb ->
                    async(kotlinx.coroutines.Dispatchers.Default) {
                        runCatching { cb(wav) }
                    }
                }
                val asrDeferred = async(kotlinx.coroutines.Dispatchers.IO) {
                    SpeechInput.transcribeFile(wav, asrKey, dialect, asrModel, deepSeekKey)
                }
                idJob?.await()
                asrDeferred.await()
            }
        } finally {
            wav.delete()
        }
        val text = res.getOrNull()?.trim().orEmpty()
        LogStore.log(
            "call",
            "免按：录音 ${recMs}ms SNR=${"%.0f".format(snrDb)}dB 转写 ${SystemClock.elapsedRealtime() - t0}ms" +
                (if (duringTts) "[播报窗]" else "") + "「$text」",
        )
        if (res.isFailure) {
            val err = res.exceptionOrNull()
            val failure = (err as? SpeechInput.SpeechException)?.failure
            LogStore.log("call", "免按：转写失败 ${err?.message}")
            // 纯噪导致没辨出文字（NOT_HEARD）时静默恢复聆听，不喧哗打扰；仅 Key 配置错误或网络断连才明示
            if (!duringTts && (failure == SpeechInput.SpeechFailure.CONFIG || failure == SpeechInput.SpeechFailure.NETWORK)) {
                listener.onNotice(SpeechInput.spokenHint(err!!))
            }
            return null
        }
        if (duringTts && isPureInterruptPhrase(text)) {
            LogStore.log("call", "免按：播报期纯打断口令「$text」，停播等待下句")
            return STOP_ONLY_SENTINEL
        }
        // 极短碎片词与多字语气幻觉（嗯/嗯嗯嗯/啊/呃呃/单字）静默过滤，绝不进大模型
        // 答题窗口里单字答案（如「明」「朋」）是合法回答，不能按无实义语气碎片过滤掉
        if (!isQuizAnswerWindow() && WakeHub.isFragmentUtterance(text)) {
            LogStore.log("call", "免按：过滤无实义语气碎片「$text」")
            return null
        }
        // 回声内容比对：转写和最近 45 秒播出过的文本重合，就是喇叭余音被听成了话
        val spokenRecent = TtsPlayer.recentSpokenForEcho()
        val echoHit = if (duringTts) {
            EchoGuard.looksLikeEcho(text, spokenRecent, minLen = 3, ratio = 0.45, bigramRatio = 0.42)
        } else {
            EchoGuard.looksLikeEcho(text, spokenRecent, minLen = 4, ratio = 0.55, bigramRatio = 0.50)
        }
        if (echoHit) {
            LogStore.log("call", "免按：转写与播报内容重合，判回声丢弃「$text」")
            if (duringTts) {
                AecManager.recordHardwareEchoLeak(engine?.isHardwareAecEnabled == true)
            }
            return null
        }
        AecManager.recordCleanHumanSpeech()
        return text
    }

    companion object {
        private const val STOP_ONLY_SENTINEL = "\u0000__CALL_STOP_ONLY__"

        /** 播报期用户喊出的纯打断口令：立刻停播，但不把「停」当新问题发给大模型 */
        private val PURE_STOP_WORDS = setOf(
            "停", "停下", "停一下", "别说了", "不要说了", "先别说", "等一下", "等下", "暂停", "闭嘴",
        )

        internal fun isPureInterruptPhrase(text: String): Boolean {
            val clean = text.trim().trimEnd('。', '！', '!', '，', ',', '？', '?')
            return clean in PURE_STOP_WORDS
        }

        /**
         * 「等他说完」的静默预算：距最后一次人声这么多毫秒还没下文，就把已拼到的内容强制派发。
         */
        const val TURN_SILENCE_BUDGET_MS = 3_000L

        /** 句尾出现这些字符 = 话被停顿截断（顿号/逗号/冒号/分号收尾，后面必然还有） */
        private val DANGLING_PUNCT = setOf('，', '、', '：', '；', ',', ';', ':')

        /** 单个字也代表话没说完的强引导词（如「第……一个」「选……第二个」） */
        private val DANGLING_SINGLE_CHARS = setOf("第", "选")

        /**
         * 句尾悬空标志词（本地先验，0ms）：
         * 判定原则是**宁可多等不可腰斩**：误判悬空只多等裁决 1~2 秒（用户本来在停顿，无感），
         * 误判完整则半句话直接发给模型，AI 答非所问。
         */
        private val DANGLING_SUFFIXES = setOf(
            // 单字：答题序号被 VAD 切断的半句（「第」「选」后面必然还有「一个/二个」）
            "第", "选",
            // 单字：介词 / 连词
            "的", "和", "跟", "与", "或", "及", "把", "被", "让", "给", "在", "从", "到", "对",
            "向", "往", "比", "像", "着",
            // 单字：系动词 / 助动词 / 副词
            "是", "有", "会", "能", "要", "想", "得", "去", "来", "很", "太", "更", "最", "真",
            "不", "没", "别", "再", "还", "就", "都", "也", "又", "才", "只", "共", "约",
            // 单字：及物动词（缺宾语）
            "说", "看", "听", "做", "用", "找", "买", "订", "查", "问", "帮", "请", "拿", "带",
            "换", "算", "记", "写", "读", "学", "吃", "喝", "玩", "开", "关", "走", "跑",
            // 多字：量词短语（宾语只给了一半）
            "一张", "一个", "一次", "一点", "一些", "一下", "一段", "一件", "一台", "一辆", "一套",
            "一支", "一条", "一场", "一顿", "一杯", "一位", "一名", "一句", "一首", "一部", "一本",
            "一页", "一项", "一种", "一共", "一起",
            // 多字：口语引导铺垫词（说完通常要停顿想后面的主问题）
            "我想问", "问一下", "查一下", "看一下", "帮我看", "帮我查", "请问一下", "我问你",
            "比如说", "也就是说", "那个就是", "怎么说呢",
            // 多字：连词 / 副词 / 疑问词
            "我想", "我要", "帮我", "麻烦", "请你", "我们", "你们", "他们", "然后", "还有", "另外",
            "因为", "所以", "但是", "如果", "虽然", "就是", "这个", "那个", "什么", "怎么", "多少",
            "不太", "非常", "特别", "真的", "其实", "而且", "或者", "以及", "关于", "对于", "按照",
            "根据", "还是",
        )

        /**
         * 本地先验：这句话是不是被停顿截断的半句？
         * 注意 ASR 常给停顿半句自动加句号/感叹号（如「我想问一下。」），先剥掉结尾闭合标点再判后缀！
         */
        internal fun looksIncomplete(text: String): Boolean {
            val s = text.trim()
            if (s.isEmpty()) return false
            if (s.last() in DANGLING_PUNCT) return true
            val core = s.trimEnd('。', '.', '！', '!', ' ')
            if (core.isEmpty()) return false
            if (core.last() in DANGLING_PUNCT) return true
            if (core.length == 1) return core in DANGLING_SINGLE_CHARS
            return DANGLING_SUFFIXES.any { core.endsWith(it) }
        }
    }
}
