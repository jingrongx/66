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
 * **先判完整性再决定发不发**：
 * - 先走 [looksIncomplete] 本地先验（0ms）——句尾明显悬空（虚词/助动词/量词/连词收尾）
 *   才值得等后文；其余一律当说完**立刻派发**，一次网络往返都不加；
 * - 只有本地判悬空时，才并行起两件事：[judgeCompleteness] 语义裁决（此刻用户本来就在
 *   停顿思考，裁决的 1~6 秒往返不可感知）+ 静默预算兜底；
 * - 裁决说完整 → 立即派发；说悬空/判不了 → 继续听，后文拼到同一条 pending 上重新判。
 *
 * 之所以不无脑等裁决：裁决是纯加价，串在「用户说完 → AI 开口」的必经路上就是 1~6 秒。
 * 本地先验把绝大多数完整问句直接放行，裁决只在用户确实没说完时出场——那段时间他本来
 * 就在停顿，延迟不落到首字上。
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

    /** 语义裁决任务：本地判悬空才起，结果回来时若 pending 已变就作废 */
    private var judgeJob: Job? = null

    /** 本轮已拼接但还没派发的转写文本（null=没有待发的话） */
    private var pendingText: String? = null

    /** 「等他说完」的等待任务：静默预算到了就强制派发 pendingText */
    private var turnWaitJob: Job? = null

    fun start() {
        if (engine != null) return
        // 通话期间用不上唤醒词（半双工，bargeInSensitivity=0，播报中根本不收听），
        // 但引擎每帧照样往 KWS 喂——真机实测白烧 67% 实时 CPU，把采集/转写/TTS 全挤在剩下的 33% 里。
        LocalKws.pause()
        val session = ContinuousConversation(
            context,
            config = ContinuousConversation.Config(
                silenceEndMs = 1_000L,      // 说完 1 秒才收段：真机上 800ms 会把慢速说话的后半句切出去
                adaptiveSilence = true,     // 收段门槛跟语速自动放宽；更长的思考停顿交给完整性裁决
                minSpeechMs = 300L,
                peakDropDb = 20f,           // 16dB 太敏：轻声的字一掉就收段，用户听到的是「没说完就被截断」
                // 半双工铁律：播报期间不收听、播完静默期后才收——回答绝不可能变成问题。
                // 打断只认「插话打断」按钮；灵敏度设置只管待机唤醒，与通话无关
                bargeInSensitivity = 0,
                // 播后静默期回到 1 秒。v0.9.105 试过压到 450ms 想省 0.55 秒，
                // 真机日志实证会漏尾音：11:33:28.189 播报结束 → 11:33:29.017 识别出「能说通。」，
                // 而用户根本没说过这句话。这台设备系统 AEC 不可用，450ms 收不住 Edge 语音的衰减尾音。
                postTtsBlackoutMs = 1_000L,
                // 通话里没有「待机」概念，退出只认挂断，空闲不收麦
                idleTimeoutMs = 0L,
                denoise = true,
            ),
            listener = object : ContinuousConversation.Listener {
                override fun onSpeechStart() {
                    // 轻量即时反馈；发送决策在候选段转写与完整性裁决之后
                }

                override fun onUtterance(wav: File, snrDb: Float) {
                    // 引擎不会停（下一句接着听）。先停掉「等他说完」的等待，这段送转写后
                    // 与 pending 拼接、重新裁决。
                    // **不取消**上一段转写：transcribeFile 是阻塞的 OkHttp 调用，协程取消拦不住它，
                    // 但结果会在 withContext 边界被丢弃——用户那句话就凭空消失了。改成串行排队。
                    turnWaitJob?.cancel()
                    val prev = asrJob
                    asrJob = scope.launch {
                        prev?.join()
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
        judgeJob?.cancel()
        judgeJob = null
        turnWaitJob?.cancel()
        turnWaitJob = null
        pendingText = null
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
        // 兜底：静默预算（从最后一次人声算）到了强制发，绝不卡死
        turnWaitJob = scope.launch {
            while ((engine?.currentSilenceMs() ?: Long.MAX_VALUE) < TURN_SILENCE_BUDGET_MS) {
                delay(250)
            }
            pendingText?.let {
                LogStore.log("call", "免按：静默预算到，按现状发「$it」")
                dispatchTurn(it)
            }
        }
    }

    /** 派发一轮：播报还在放（按钮打断外的安全网）先停，再交给调用方纠错+发送 */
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

    /** 转写一段：太弱/太碎/失败都丢弃（用户话没进对话的两种要给提示），成功返回干净文本 */
    private suspend fun transcribe(wav: File, snrDb: Float): String? {
        // 近讲 25~40dB，隔房间/电视串音 <12dB（引擎注释里的实测口径）：
        // 免按通话允许稍微远一点喊，但隔屋人声坚决不进对话
        if (snrDb < 12f) {
            LogStore.log("call", "免按：本段太弱（${"%.0f".format(snrDb)}dB），丢弃")
            wav.delete()
            listener.onNotice("声音有点小，没听清，再说一遍")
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
        // 转写失败：整句没了却什么都不说，用户只会觉得「它不响应」。给个提示让他重说
        if (res.isFailure) {
            LogStore.log("call", "免按：转写失败 ${res.exceptionOrNull()?.message}")
            listener.onNotice("没听清，再说一遍")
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
        /**
         * 「等他说完」的静默预算：距最后一次人声这么多毫秒还没下文，就把已拼到的内容强制派发。
         * 8 秒是按「裁决超时 6s + 兜底」叠出来的；现在裁决只在句尾悬空分支里跑、且不阻塞派发，
         * 兜底就不该再等那么久——2.5 秒足够用户把后半句接上。
         */
        const val TURN_SILENCE_BUDGET_MS = 2_500L

        /** 句尾出现这些字符 = 话被停顿截断（顿号/逗号/冒号/分号收尾，后面必然还有） */
        private val DANGLING_PUNCT = setOf('，', '、', '：', '；', ',', ';', ':')

        /**
         * 句尾悬空标志词（本地先验，0ms）：
         * - 单字：介词/连词/助动词/系动词/及物动词收尾——「我想订一张」的「张」之前那类悬空点；
         * - 多字：量词短语、连词、副词、疑问词收尾。
         *
         * 判定原则是**宁可多等不可腰斩**：误判悬空只多等裁决 1~2 秒（用户本来在停顿，无感），
         * 误判完整则半句话直接发给模型，AI 答非所问。所以只收高置信的悬空点，
         * 普通名词/形容词收尾一律当完整。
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
            // 多字：连词 / 副词 / 疑问词
            "我想", "我要", "帮我", "麻烦", "请你", "我们", "你们", "他们", "然后", "还有", "另外",
            "因为", "所以", "但是", "如果", "虽然", "就是", "这个", "那个", "什么", "怎么", "多少",
            "不太", "非常", "特别", "真的", "其实", "而且", "或者", "以及", "关于", "对于", "按照",
            "根据", "还是",
        )

        /**
         * 本地先验：这句话是不是被停顿截断的半句？
         * 只看句尾标志，纯 CPU、零延迟——它决定要不要为这句话付一次裁决往返。
         */
        internal fun looksIncomplete(text: String): Boolean {
            val s = text.trim()
            if (s.isEmpty()) return false
            if (s.last() in DANGLING_PUNCT) return true
            if (s.length == 1) return false
            return DANGLING_SUFFIXES.any { s.endsWith(it) }
        }
    }
}
