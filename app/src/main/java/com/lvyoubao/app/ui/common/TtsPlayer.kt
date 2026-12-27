package com.lvyoubao.app.ui.common

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.lvyoubao.app.data.CallAudioRouter
import com.lvyoubao.app.data.duplex.AecManager
import com.lvyoubao.app.data.duplex.DuplexAudioEngine
import java.io.File
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 回答朗读（老人/骑行/走路场景解放双眼）。进程级单例。
 * 模型（v0.8.47 秒播流式）：Edge 流式合成——WSS 每到一帧 MP3 立即喂 MediaCodec 解码、
 * PCM 写 AudioTrack，攒够 ~150ms 就起播：首声 ≈ 微软返回首帧的耗时，与文本长度无关
 * （此前整段合成完才开播，长回答要先干等好几秒）。一段一条 WSS 会话，段间严格串行。
 * 流式一次都没出声（连不上/协议失败）才落回文件链：整段合成 → 播放 → 下一段，
 * 再往后 硅基流动 CosyVoice2（配 Key 才启用）→ 系统 TTS；全部失败才报"不可用"，落到 [state] 由界面明示。
 */
object TtsPlayer {

    sealed class State {
        data object Idle : State()
        data object Loading : State()
        data object Speaking : State()
        data class Unavailable(val reason: String) : State()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * 正在播的这句文本里含「小源」时为 true：喇叭念到唤醒词会把端侧 KWS 自己触发（回声）。
     * 采集侧据此决定播报期间还喂不喂 KWS——有风险的句子停喂，其余句子照喂，
     * 让用户在答非所问的回答播到一半时，喊「小源小源」就能打断重来。句级粒度：
     * 一句含唤醒词只关那一句的喂帧，不会把整轮回答的可打断性都关掉。
     */
    private val _echoRisk = MutableStateFlow(false)
    val echoRisk: StateFlow<Boolean> = _echoRisk.asStateFlow()

    /**
     * 轮内保守标志：本轮播报里**出现过**「小源」就保持风险到轮结束。流式链是
     * 「合成快、播放慢」，播放侧按句切换标记会超前播放头——上一句「我是小源」
     * 还在喇叭里响、标记已经切到下一句，KWS 就被自己的声音触发。宁可整轮不可打断，
     * 也不让回声把自己叫醒。新一轮（speak/startStreamSession 都先走 stop）自动复位。
     */
    @Volatile
    private var sessionEchoRisk = false

    private fun markEchoRisk(text: String?) {
        recordSpoken(text)
        if (text != null && text.contains("小源")) sessionEchoRisk = true
        _echoRisk.value = sessionEchoRisk || (text?.contains("小源") == true)
    }

    // ---------- 最近播出文本窗口（免按通话的回声内容比对基准） ----------
    // 单麦设备的系统 AEC 压不干净喇叭回声：播报刚停的几百毫秒里，麦克风拾到的余音
    // 转写出来和刚念过的内容几乎一致，不剔除就是「自己问自己答」。把每句播出的文本
    // 记下来，采集侧转写完成后比对，重合即判回声丢弃。

    private class SpokenPiece(val text: String, val at: Long)

    private val recentSpoken = ArrayDeque<SpokenPiece>()

    /** 播出一句记一句（markEchoRisk 是整段/流式/系统 TTS 三条链的共同入口） */
    private fun recordSpoken(text: String?) {
        val body = text?.let { spokenClean(it) }?.take(400) ?: return
        if (body.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        synchronized(recentSpoken) {
            recentSpoken.addLast(SpokenPiece(body, now))
            while (recentSpoken.size > 16) recentSpoken.removeFirst()
        }
    }

    /** 最近 [windowMs] 内播出过的文本（已清洗拼接）；回声比对用，与播报代次无关 */
    fun recentSpokenForEcho(windowMs: Long = 45_000L): String {
        val cutoff = SystemClock.elapsedRealtime() - windowMs
        val sb = StringBuilder()
        synchronized(recentSpoken) {
            for (p in recentSpoken) if (p.at >= cutoff) sb.append(p.text).append('，')
        }
        return sb.toString()
    }

    private fun clearEchoRisk() {
        sessionEchoRisk = false
        _echoRisk.value = false
    }

    private var job: Job? = null
    private var player: MediaPlayer? = null
    private var streamPlayer: Mp3StreamPlayer? = null

    /**
     * 整段回答共用的音轨（流水线播报专用）。句与句之间不再「销毁播放器 → 重建播放器」——
     * 旧链每句一个 MediaPlayer，setDataSource+prepare 在这台 MTK 上要 300~600ms，
     * 加上每段 Edge 音频首尾各带一截静音，短句连播时听感就被切成「这，是一个好，东西」。
     */
    private var sink: SpeechSink? = null
    private var systemTts: TextToSpeech? = null
    private var systemReady = false

    /**
     * 播报代次：每次 speak()/stop() 自增。流水线在出声前后都要核对自己的代次，
     * 对不上就立刻闭嘴——被新播报或手动停止接管的旧流水线（含取消信号被吞、
     * 延迟回调等“僵尸”情况）一律不得再启动任何音频。这是防重叠的硬保证。
     */
    private var generation = 0

    /** 当前正在播的文本：同一段文本重复触发时直接忽略，不再从头重读（防多触发源互相踩踏） */
    private var currentText: String? = null

    /** 硅基流动云端朗读兜底用的 Key（复用语音识别 Key）；由界面层按设置注入，空则跳过该级 */
    @Volatile
    private var cloudKey: String? = null

    /** 界面层在设置变化时注入；Key 只在本机，用于 Edge 失败时的云端合成兜底 */
    fun setCloudKey(key: String?) {
        cloudKey = key?.takeIf { it.isNotBlank() }
    }

    // ── 引擎选择（v0.9.66：设置页选的 TTS 模型真正生效） ─────────────────────────
    // 以前 voiceTtsModel/callTtsModel 只写进设置、播放链从不读，四个选项都是一个晓晓声。
    // 现在首选引擎排到链首；它失败时仍按原有顺序降级（Edge → CosyVoice → 系统），
    // 不会把"选了收费引擎但没 Key"变成彻底没声音。

    /** 普通播报首选引擎 id：edge / cosy / deepseek_tts / system_tts */
    @Volatile
    private var preferredEngine: String = "edge"

    /** 通话场景首选引擎（callTtsModel），空则用普通首选 */
    @Volatile
    private var callEngine: String = ""

    /** 当前是否处于通话播报场景（由通话 UI 切换） */
    @Volatile
    private var callMode = false

    /** 经典通话模式下的声道选择：true=免提外放（走 STREAM_MUSIC），false=听筒（走 STREAM_VOICE_CALL） */
    @Volatile
    private var callSpeakerphone = true

    private val _useVoiceCallStream = MutableStateFlow(false)
    /** 经典通话切到听筒时为 true，供主界面与语音调节同步切换至 STREAM_VOICE_CALL */
    val useVoiceCallStream: StateFlow<Boolean> = _useVoiceCallStream.asStateFlow()

    private var callContext: Context? = null
    private var callAudioManager: AudioManager? = null
    private var prevCallAudioMode: Int? = null
    private var prevCallSpeakerphone: Boolean? = null
    private val callFocusSession = CallAudioRouter.AudioFocusSession()
    @Volatile
    private var callUseVoiceCommStream = false
    @Volatile
    private var callSpeakerVolumeSynced = false

    /** DeepSeek TTS 用的主对话 Key（复用 apiKey；与硅基流动 cloudKey 分开存） */
    @Volatile
    private var deepSeekKey: String? = null

    /** 设置变化时由界面层注入，立即生效（无需重启） */
    fun setEngineConfig(voice: String?, call: String?, deepSeekApiKey: String?) {
        preferredEngine = voice?.takeIf { it.isNotBlank() } ?: "edge"
        callEngine = call?.takeIf { it.isNotBlank() } ?: ""
        deepSeekKey = deepSeekApiKey?.takeIf { it.isNotBlank() }
        ttsLog("引擎配置：普通=$preferredEngine 通话=${callEngine.ifBlank { "跟随普通" }} DeepSeekKey=${deepSeekKey != null}")
    }

    /** 通话场景切换：进入时优先用 callTtsModel，并按设置应用默认免提/听筒路由；退出时还原系统音频模式 */
    fun setCallMode(active: Boolean, context: Context? = null, defaultSpeakerphone: Boolean = true) {
        if (active) {
            callMode = true
            callSpeakerVolumeSynced = false
            if (context != null) {
                callContext = context.applicationContext
                setCallSpeakerphone(context, defaultSpeakerphone)
            } else {
                callSpeakerphone = defaultSpeakerphone
                callUseVoiceCommStream = !defaultSpeakerphone
                _useVoiceCallStream.value = callUseVoiceCommStream
            }
            ttsLog("通话播报模式：开（默认${if (callSpeakerphone) "免提外放" else "听筒"}）")
        } else {
            if (!callMode && prevCallAudioMode == null && prevCallSpeakerphone == null) return
            callMode = false
            callSpeakerphone = true
            callUseVoiceCommStream = false
            callSpeakerVolumeSynced = false
            _useVoiceCallStream.value = false
            restoreCallAudioRoute()
            callContext = null
            ttsLog("通话播报模式：关")
        }
    }

    /** 经典通话中切换免提外放 / 听筒，立即切换系统音频模式与当前/后续播报流 */
    fun setCallSpeakerphone(context: Context, speakerphone: Boolean) {
        callContext = context.applicationContext
        callSpeakerphone = speakerphone
        if (!callMode) {
            callUseVoiceCommStream = false
            _useVoiceCallStream.value = false
            return
        }
        applyCallSpeakerRouteInternal(context.applicationContext)
    }

    /** 当 AEC 策略发生变化（如检测到硬件 AEC 漏音自动切换软件 AEC）时刷新通话音频路由 */
    fun refreshCallAudioRoute() {
        if (!callMode) return
        val ctx = callContext ?: return
        applyCallSpeakerRouteInternal(ctx)
    }

    private fun ensureCallAudioRouteIfNeeded(context: Context? = null) {
        if (!callMode) return
        val ctx = context?.applicationContext ?: callContext ?: return
        applyCallSpeakerRouteInternal(ctx)
    }

    private fun applyCallSpeakerRouteInternal(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        callAudioManager = am
        val plan = AecManager.currentPlan(ctx, speakerphone = callSpeakerphone, isDuplex = false)
        val useVoiceComm = plan.useCommunicationRoute
        callUseVoiceCommStream = useVoiceComm
        _useVoiceCallStream.value = callMode && useVoiceComm
        if (useVoiceComm) {
            if (prevCallAudioMode == null) prevCallAudioMode = am.mode
            if (prevCallSpeakerphone == null) {
                prevCallSpeakerphone = CallAudioRouter.isSpeakerOutputActive(am)
            }
            callFocusSession.acquire(am, useVoiceCall = true)
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            }
            val hasExt = CallAudioRouter.hasExternalAudioOutput(am)
            val detail = CallAudioRouter.applyCommunicationRoute(
                am = am,
                enableSpeaker = callSpeakerphone,
                hasExternal = hasExt,
                userOverrode = true,
            )
            if (callSpeakerphone && !hasExt && !callSpeakerVolumeSynced) {
                callSpeakerVolumeSynced = true
                syncCallSpeakerVolumeIfNeeded(am)
            }
            ttsLog("经典通话声道：${if (callSpeakerphone) "免提外放(通信AEC)" else "听筒"}（mode=${am.mode}, $detail, 策略=${plan.reason}）")
        } else {
            restoreCallAudioRoute(keepManager = false)
            ttsLog("经典通话声道：媒体外放（mode=${am.mode}, 策略=${plan.reason}）")
        }
    }

    private fun syncCallSpeakerVolumeIfNeeded(am: AudioManager) {
        val minVoice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL) }.getOrDefault(1)
        } else 1
        val maxVoice = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL) }.getOrDefault(0)
        val curVoice = runCatching { am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) }.getOrDefault(0)
        val maxMusic = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val curMusic = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val target = DuplexAudioEngine.computeSyncedVoiceVolume(curVoice, minVoice, maxVoice, curMusic, maxMusic)
        if (target != null) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0) }
            ttsLog("经典通话外放音量同步：$curVoice → $target/$maxVoice")
        }
    }

    private fun restoreCallAudioRoute(keepManager: Boolean = false) {
        callFocusSession.abandon()
        val am = callAudioManager ?: return
        CallAudioRouter.clearCommunicationRoute(am, restoreSpeaker = prevCallSpeakerphone)
        prevCallSpeakerphone = null
        prevCallAudioMode?.let { mode ->
            runCatching { am.mode = mode }
            prevCallAudioMode = null
        }
        if (!keepManager) callAudioManager = null
    }

    private fun activeAudioStreamType(): Int =
        if (callMode && callUseVoiceCommStream) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC

    private fun buildConfiguredAudioTrack(
        useVoiceCall: Boolean,
        sampleRate: Int,
        channels: Int,
        bufSize: Int,
    ): AudioTrack {
        val chMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val track = CallAudioRouter.createStreamingAudioTrack(
            useVoiceCall = useVoiceCall,
            sampleRate = sampleRate,
            channelMask = chMask,
            bufferSizeInBytes = bufSize,
        )
        val am = callAudioManager ?: callContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (callMode && am != null) {
            val hasExt = CallAudioRouter.hasExternalAudioOutput(am)
            CallAudioRouter.applyPreferredDevice(
                track = track,
                am = am,
                targetSpeaker = callSpeakerphone,
                hasExternal = hasExt,
                userOverrode = true,
            )
        }
        return track
    }

    /** 当前实际生效的首选引擎 */
    private fun activeEngine(): String = if (callMode && callEngine.isNotBlank()) callEngine else preferredEngine

    /** 每段的目标长度（字）：常见回答 ≤800 字 = 整篇一段、一次合成一次播完；两家云端引擎单段上限都在此之内 */
    private const val SEGMENT_CHARS = 800
    /** 流式会话单段上限（字）：一段一条 WSS 连接，段越少边界间隙越少；2000 字稳在微软 SSML 8KB 限制内 */
    private const val STREAM_SEGMENT_CHARS = 2000
    /** 单段合成重试次数 */
    private const val SYNTH_ATTEMPTS = 3

    /** 判定"内容字符"时要排除的全角标点（它们码位都在 CJK 区间内） */
    private val FULLWIDTH_PUNCT = "。，、；：！？…—·～「」『』《》〈〉（）【】〔〕“”‘’"

    /** 等待播报彻底回到空闲（Idle/Unavailable）；返回 true=自然结束，false=超时 */
    suspend fun awaitIdle(timeoutMs: Long = 30_000L): Boolean {
        val cur = _state.value
        if (cur !is State.Speaking && cur !is State.Loading) return true
        val done = withTimeoutOrNull(timeoutMs) {
            _state.first { it is State.Idle || it is State.Unavailable }
        }
        return done != null
    }

    /** 播放/合成中 → 停止并返回 false；空闲 → 开始并返回 true */
    fun toggle(context: Context, text: String): Boolean {
        return if (_state.value is State.Speaking || _state.value is State.Loading) {
            stop()
            false
        } else {
            speak(context, text)
            true
        }
    }

    /**
     * 朗读链路诊断：逐级实测三级引擎并返回可读报告（设置页「朗读链路诊断」按钮用）。
     * 不依赖播报流程，点一下就知道哪一级通、哪一级挂、挂的原因——一张截图即可定位问题。
     */
    suspend fun diagnose(context: Context, cloudKey: String?): String = withContext(Dispatchers.IO) {
        val lines = mutableListOf<String>()
        val preferred = activeEngine()
        val testText = "你好，这是旅游宝朗读链路诊断测试。"
        val dir = File(context.cacheDir, "tts")

        // ① 微软流式（秒播主链路）
        val t0 = System.currentTimeMillis()
        var streamBytes = 0L
        val streamOk = runCatching {
            EdgeTts.streamSynthesize(testText) { streamBytes += it.size }
        }.getOrDefault(false)
        val prefNote = "［首选 $preferred］"
        lines += if (streamOk) {
            "$prefNote ① 微软流式（秒播）：✅ 正常（收 $streamBytes 字节，耗时 ${System.currentTimeMillis() - t0} 毫秒）"
        } else {
            "$prefNote ① 微软流式（秒播）：❌ ${EdgeTts.lastFailure ?: "失败"}"
        }

        // ② 微软整段文件（兜底第一级）
        val t1 = System.currentTimeMillis()
        val file = runCatching { EdgeTts.synthesize(testText, dir) }.getOrNull()
        lines += if (file != null && file.length() > 0) {
            runCatching { file.delete() }
            "② 微软整段（兜底）：✅ 正常（${file.length()} 字节，耗时 ${System.currentTimeMillis() - t1} 毫秒）"
        } else {
            "② 微软整段（兜底）：❌ ${EdgeTts.lastFailure ?: "失败"}"
        }

        // ③ CosyVoice2 云端兜底（配 Key 才测）
        if (cloudKey.isNullOrBlank()) {
            lines += "③ 云端兜底 CosyVoice：— 未配置语音识别 Key，已跳过（设置里填 Key 可启用）"
        } else {
            val t2 = System.currentTimeMillis()
            val cfile = runCatching { CloudTts.synthesize(testText, dir, cloudKey) }.getOrNull()
            lines += if (cfile != null && cfile.length() > 0) {
                runCatching { cfile.delete() }
                "③ 云端兜底 CosyVoice：✅ 正常（${cfile.length()} 字节，耗时 ${System.currentTimeMillis() - t2} 毫秒）"
            } else {
                "③ 云端兜底 CosyVoice：❌ ${CloudTts.lastFailure ?: "失败"}"
            }
        }

        // ④ 系统语音引擎
        val sysOk = runCatching { systemTtsAvailable(context) }.getOrDefault(false)
        lines += if (sysOk) "④ 系统语音引擎：✅ 可用" else "④ 系统语音引擎：❌ 不可用（这台手机没装语音引擎）"

        val report = lines.joinToString("\n")
        ttsLog("诊断报告 →\n$report")
        report
    }

    /** 系统 TTS 引擎是否可用（初始化一次并缓存） */
    suspend fun systemTtsAvailable(context: Context): Boolean = ensureSystemTts(context) != null

    fun speak(context: Context, text: String) {
        // 出声前清洗：emoji 手势和信封字段名不该念给用户听（显示层保留原样）
        val body = spokenClean(text)
        if (body.isEmpty()) return
        // 同一段文本正在播/正在合成时，重复触发直接忽略。
        // 两个页面（提问页/大字模式）同时挂着自动播报、或开关翻转导致重复触发时，
        // 若各自重启一遍，旧句被拦腰打断、新句从头读，听感就是“话赶话”。
        if ((_state.value is State.Loading || _state.value is State.Speaking) && body == currentText) return
        stop()
        ensureCallAudioRouteIfNeeded(context)
        val myGen = ++generation
        currentText = body
        markEchoRisk(body)
        _state.value = State.Loading
        job = scope.launch {
            ttsLog("speak 启动（${body.length} 字，流式段 ${STREAM_SEGMENT_CHARS}/文件段 ${SEGMENT_CHARS}）")
            // 流式链路一段上限 2000 字（一条 WSS 会话），比文件链的 800 字少一倍段边界；
            // 常见回答 ≤2000 字 = 一条连接、边收边播一次到底
            val parts = buildParts(body, STREAM_SEGMENT_CHARS)
            if (parts.isEmpty()) {
                if (myGen == generation) _state.value = State.Idle
                return@launch
            }
            val dir = File(context.cacheDir, "tts")
            // 只有选 Edge（默认）才走"边收边播"流式秒播；选了 CosyVoice/DeepSeek/系统 TTS
            // 时不能先试 Edge 流式——那样前面全部引擎都被 Edge 抢先，设置等于没生效。
            val engine = activeEngine()
            val useStreaming = engine == "edge"
            ttsLog("speak 首选引擎=$engine（${if (useStreaming) "流式" else "文件链"}）")
            for (i in parts.indices) {
                // 秒播主链路：流式合成 + 边收边播（首声 ≈ 微软首帧耗时）
                val played = if (useStreaming) playStreamed(parts[i], myGen) else false
                // 不能把"被停止的取消信号"当成合成失败吞掉，否则旧流水线会走系统 TTS 兜底叠音
                if (myGen != generation) return@launch
                if (played) continue
                // 流式一次声都没出（连不上/协议失败/收帧为空）：落回文件链，整段合成→播放。
                // 严格串行不交错，杜绝"有的句子先读、有的后读"和拼接处破音。
                val file = synthesizeWithRetry(parts[i], dir)
                if (myGen != generation) return@launch
                if (file == null || file.length() == 0L) {
                    // 云端合成链全失败（或首选就是系统 TTS）：剩余文本交给系统 TTS 兜底
                    val reason = if (engine == "system_tts") {
                        "已按设置直接使用系统离线语音"
                    } else {
                        buildString {
                            append(EdgeTts.lastFailure ?: "免费朗读未能连上微软服务")
                            append("；")
                            append(
                                CloudTts.lastFailure
                                    ?: if (cloudKey == null) "未配置云端兜底（设置里填「语音识别 Key」可启用）" else "云端兜底也失败",
                            )
                        }
                    }
                    ttsLog("全链失败原因：$reason")
                    speakWithSystem(context, parts.drop(i).joinToString(""), myGen, reason)
                    return@launch
                }
                val outcome = playSynthesizedFile(file, myGen)
                runCatching { file.delete() }
                if (myGen != generation) return@launch
                if (!outcome.complete) {
                    // 没出过声的当前段也要交给兜底：以前一律从下一段读起，整段合成成功却起播失败时
                    // 兜底文本是空的（v0.9.122 真机日志「落系统 TTS 兜底（0 字）」），一个字都没播
                    val rest = parts.drop(if (outcome.started) i + 1 else i).joinToString("")
                    speakWithSystem(context, rest, myGen)
                    return@launch
                }
            }
            if (myGen == generation &&
                (_state.value is State.Speaking || _state.value is State.Loading)
            ) {
                _state.value = State.Idle
                currentText = null
                clearEchoRisk()
            }
        }
    }

    // ───────────────────────── 流水线播报（合成与播放解耦） ─────────────────────────
    //
    // 逐句 speak() 的老链路，每句都要重新建立一次 EdgeTTS 的 WSS 连接（握手约 0.9 秒）
    // 再等首帧（约 0.5 秒），句与句之间就硬生生空出 2~3 秒。改成合成器一路往下把句子
    // 合成为文件、播放器严格按顺序播：合成（约 1.5 秒/句）远快于播放（4~6 秒/句），
    // 队列稳定领先。v0.9.31 起整段回答共用一条 AudioTrack（见 [SpeechSink]），
    // 句间不再重建播放器，段与段真正无缝。

    /** 开一轮流水线播报：打断上一轮并返回新的播放代次 */
    fun startStreamSession(): Int {
        stop()
        ensureCallAudioRouteIfNeeded()
        val gen = ++generation
        currentText = null
        _state.value = State.Loading
        sink = SpeechSink(
            isCurrent = { gen == generation },
            onStarted = {
                if (gen == generation && _state.value is State.Loading) _state.value = State.Speaking
            },
        )
        return gen
    }

    /** 合成一段文本到临时文件（不播放）。播报失败返回 null，由调用方决定跳过还是兜底 */
    suspend fun synthesizeOnly(text: String, dir: File): File? {
        val body = text.trim()
        if (body.isEmpty()) return null
        return synthesizeWithRetry(body, dir)
    }

    /**
     * 播一个已合成好的文件：解码成 PCM、掐掉首尾静音后**续写进同一个音轨**，
     * 与上一句无缝相接（旧实现每句新建 MediaPlayer，句间固定空出 0.5~1 秒）。
     * 没有流水线会话时（普通 speak() 链路）走 [playSynthesizedFile]。
     */
    suspend fun playPrepared(file: File, gen: Int, text: String? = null): Boolean {
        if (gen != generation) {
            ttsLog("预取文件播放：代次已失效（会话 $gen ≠ 当前 $generation），跳过")
            return false
        }
        markEchoRisk(text)
        val s = sink ?: return playSynthesizedFile(file, gen).complete
        // 解码和阻塞写入都不能占主线程（AudioTrack 缓冲满时 write 会等）
        return withContext(Dispatchers.IO) {
            val clip = decodeMp3File(file)
            if (clip == null) {
                // 解码失败（极少见）：先把共用音轨里排队的音频放完再回退单文件播放，
                // 否则两条音轨会同时出声、叠成一团
                s.awaitDrained()
                return@withContext playFileAwait(file, gen).complete
            }
            writeClip(clip, s, gen)
        }
    }

    /** 解码好的一段 PCM：掐首尾静音、淡入淡出，写进共用音轨直到整段写完（在 IO 线程调用） */
    private suspend fun writeClip(clip: PcmClip, s: SpeechSink, gen: Int): Boolean {
        val pcm = trimSilence(clip)
        if (pcm.isEmpty()) {
            ttsLog("整段音频全是静音，已丢弃")
            return true
        }
        // 段首段尾做几毫秒淡入淡出：句与句是两段独立合成的 PCM，直接首尾相接时波形在
        // 接缝处可能是个陡台阶，放大出来就是一声"啪"——听感上被当成某个字破了。
        applyEdgeFade(pcm, clip.channels, clip.sampleRate, fadeInMs = 4, fadeOutMs = 10)
        s.ensureTrack(clip.sampleRate, clip.channels)
        if (!s.formatMatches(clip.sampleRate, clip.channels)) {
            // 声道数变了：上采样只按声道交错排布，声道对不上会彻底错位（刺耳破音）。
            // 正常不会发生（Edge 固定单声道），真出现就先记清楚，便于定位。
            ttsLog("段声道数与音轨不一致：${clip.channels}ch（轨道 ${s.channelCount}ch），已按轨道格式写入")
        }
        var off = 0
        while (off < pcm.size) {
            if (gen != generation || !s.alive) return false
            val w = s.writePcm(pcm, off, pcm.size - off, clip.sampleRate)
            if (w <= 0) return false
            off += w
        }
        // 这一句写完：短句可能没攒到预滚量，兜底起播（否则要等下一句才出声）
        s.ensureStarted()
        s.reportSegment("句")
        return true
    }

    /**
     * 没有流水线会话时播一个合成好的文件（普通 speak() 链路、提示音、兜底朗读）。
     *
     * MP3 等压缩格式照旧交给 MediaPlayer（这条老链路在这台机器上一直是它）。PCM WAV 不需要解码器，
     * 直接走自家 [SpeechSink]：系统 MediaPlayer 对流式 WAV 头挑食——v0.9.122 真机上 DeepSeek TTS
     * 合成成功三次，MediaPlayer 五次全部 Prepare failed。共用音轨这条链是整天在跑的。
     * WAV 解码不了（非 16-bit）才退回 MediaPlayer。
     */
    private suspend fun playSynthesizedFile(file: File, gen: Int): PlayOutcome {
        val isWav = runCatching {
            file.inputStream().use { ins ->
                val head = ByteArray(12)
                ins.read(head) >= 12 && WavFile.isWav(head)
            }
        }.getOrDefault(false)
        val clip = if (isWav) withContext(Dispatchers.IO) { decodeMp3File(file) } else null
        return if (clip != null) playViaTrack(clip, gen) else playFileAwait(file, gen)
    }

    /** 单段 PCM 起一条一次性音轨播完（期间挂在 [sink] 上，stop() 照常能把它掐掉） */
    private suspend fun playViaTrack(clip: PcmClip, gen: Int): PlayOutcome {
        val s = SpeechSink(
            isCurrent = { gen == generation },
            onStarted = {
                if (gen == generation && _state.value is State.Loading) _state.value = State.Speaking
            },
        )
        sink = s
        try {
            // 解码和阻塞写入都不能占主线程（AudioTrack 缓冲满时 write 会等）
            val written = withContext(Dispatchers.IO) { writeClip(clip, s, gen) }
            if (!written) return PlayOutcome(complete = false, started = s.hasStarted)
            s.awaitDrained()
            return PlayOutcome(complete = gen == generation, started = s.hasStarted)
        } finally {
            s.abort()
            if (sink === s) sink = null
        }
    }

    /** 等整段回答真正播完（播放头追上写入量）。播放器流水线在收尾时调它 */
    suspend fun awaitPlaybackDone(gen: Int) {
        if (gen != generation) return
        sink?.awaitDrained()
    }

    /**
     * 首句秒播：边收 WSS 音频帧边解码播放，首声 ≈ 微软返回首帧的耗时（约 0.5 秒），
     * 不必等整句合成完（那是每句 1.5~3 秒的整段等待）。
     * 返回 false = 一帧都没解出来（连不上/协议失败），上层退回文件链补这一句。
     */
    suspend fun playStreamedPiece(text: String, gen: Int): Boolean {
        if (gen != generation) {
            // 代次对不上 = 这个会话已经被别的会话顶掉了。以前这里静默 return false，
            // 上层只会看到「合成好了却没播」，最后退化成整段朗读、白等 6 秒——留日志。
            ttsLog("首句流式：代次已失效（会话 $gen ≠ 当前 $generation），跳过")
            return false
        }
        // 流式秒播是 Edge 专属能力；选了其它引擎时直接让位，上层退回文件链
        // （synthesizeOnly 会按首选引擎合成），否则 Edge 会抢先把首句读掉。
        if (activeEngine() != "edge") {
            ttsLog("首选非 Edge，首句跳过流式直落文件链")
            return false
        }
        markEchoRisk(text)
        return playStreamed(text, gen)
    }

    /** 该代次是否仍是当前播报：被用户打断/新播报接管后变 false，流水线据此决定是否继续 */
    fun isActive(gen: Int): Boolean = gen == generation

    /** 流水线收尾：只有代次仍然是自己的时候才把状态置回空闲（自然播完保留短时 AEC 参考防尾音漏回声） */
    fun endStreamSession(gen: Int) {
        if (gen == generation) {
            sink?.abort(keepAecRef = true)
            sink = null
            if (_state.value is State.Speaking || _state.value is State.Loading) {
                _state.value = State.Idle
            }
            currentText = null
            clearEchoRisk()
        }
    }

    fun stop() {
        // 先升代次再停：任何在途流水线此后发现自己代次对不上，一律闭嘴
        generation++
        job?.cancel()
        job = null
        runCatching { sink?.abort() }
        sink = null
        runCatching { streamPlayer?.abort() }
        streamPlayer = null
        runCatching { player?.let { if (it.isPlaying) it.stop() } }
        runCatching { player?.release() }
        player = null
        runCatching { systemTts?.stop() }
        AecManager.resetTtsReference()
        currentText = null
        clearEchoRisk()
        if (_state.value !is State.Idle) _state.value = State.Idle
    }

    /**
     * 播报文本清洗（显示层保留原样，只在出声前剥）：
     * - emoji/符号手势（👉💡⭐⚠✅ 等）：TTS 引擎会把 👉 念成"向右手指"、把 ⚠ 念成"警告"——
     *   模型偶尔把 emoji 写进 answer 正文（v0.9.92 真机实拍），听感莫名其妙；
     * - JSON 信封字段头（"answer": / answer：/ "steps":[ 等）：信封泄漏变体漏到播报链时，
     *   字段名会被当英文单词念出来（用户实测念出 "answer"）。行首逐段剥。
     */
    internal fun spokenClean(text: String): String {
        var t = text.replace(Regex("(?im)^[ \\t]*\"?(answer|steps|action|map)\"?[ \\t]*[:：][ \\t]*(?:[\"\\[{][ \\t]*)*"), "")
        val sb = StringBuilder(t.length)
        // emoji 大多在 UTF-16 里是代理对（👉=U+1F449 两个 char），必须按码点过滤，逐 char 判 code 会漏
        var i = 0
        while (i < t.length) {
            val cp = t.codePointAt(i)
            val drop = cp in 0x1F000..0x1FAFF ||   // emoji 主区（👉、💡、😊 等）
                cp in 0x2600..0x27BF ||            // 杂锦符号/装饰符（★⚠✅❌✓☔✂ 等）
                cp in 0x2B00..0x2BFF ||            // 星号箭头（⭐⬆ 等）
                cp in 0x2190..0x21FF ||            // 箭头区（←→ 等）
                cp in 0xFE00..0xFE0F ||            // 变体选择符（emoji 收尾的 ️）
                cp == 0x200D || cp == 0x20E3       // ZWJ 拼接符 / 键帽符
            if (!drop) sb.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return sb.toString().replace(Regex("[ \\t]{2,}"), " ").trim()
    }

    /**
     * 全文分段：短文就是一整段、一次播完；超过上限的长文按句切大段，播完一段再下一段
     * （严格串行，不预取不并发）。maxChars 默认 800（文件链），流式链传 2000 少一倍段边界。
     * internal 是为了单元测试可直接调用。
     */
    internal fun buildParts(text: String, maxChars: Int = SEGMENT_CHARS): List<String> {
        val sentences = splitForSpeech(text)
        if (sentences.isEmpty()) return emptyList()
        if (sentences.joinToString("").length <= maxChars) return listOf(sentences.joinToString(""))
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (s in sentences) {
            if (sb.isNotEmpty() && sb.length + s.length > maxChars) {
                out.add(sb.toString())
                sb.clear()
            }
            sb.append(s)
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    /**
     * 流式播一段（秒播主链路）：EdgeTts 帧一到就喂 [Mp3StreamPlayer]，解码与 WSS 收帧并发跑。
     * 返回是否解码出过 PCM；false = 一次都没出声，上层落回文件链兜底。
     * 中途断流且已出过声：播到哪算哪，本段视为完成（不回文件链重读造成复读）。
     */
    private suspend fun playStreamed(text: String, gen: Int): Boolean = coroutineScope {
        val t0 = System.currentTimeMillis()
        val sessionSink = sink
        val player = Mp3StreamPlayer(
            onStarted = {
                if (gen == generation && _state.value is State.Loading) {
                    _state.value = State.Speaking
                    ttsLog("流式起播（距发起 ${System.currentTimeMillis() - t0}ms）")
                }
            },
            isCurrent = { gen == generation },
            sink = sessionSink,
        )
        streamPlayer = player
        // 解码 + 写音轨是阻塞的（缓冲区满时 write 会等），必须离开主线程
        val decoder = async(Dispatchers.IO) { player.run(gen) }
        val ok = EdgeTts.streamSynthesize(text) { bytes -> player.feed(bytes) }
        player.endInput()
        val sawPcm = decoder.await()
        streamPlayer = null
        ttsLog("流式播段结束：ok=$ok sawPcm=$sawPcm 收帧=${player.receivedBytes}B 用时=${System.currentTimeMillis() - t0}ms")
        sawPcm
    }

    /**
     * 单段合成引擎链：Edge（免费无 Key，主力）→ 硅基流动 CosyVoice2（配了语音识别 Key 才启用，
     * 普通 HTTP 比 WebSocket 抗抖动，Edge 协议再变动时也顶得住）→ 返回 null 交给系统 TTS。
     * 每级自带重试；"播几句就断"多因单引擎中途失败，两级接力后剩余段落不再陪葬。
     * 每次尝试都记日志；全挂时 [EdgeTts.lastFailure]/[CloudTts.lastFailure] 里有具体原因供界面明示。
     */
    private suspend fun synthesizeWithRetry(text: String, dir: File): File? {
        // 设置页选的引擎排到链首；它失败才按原顺序降级。这样"选了 CosyVoice"就真的
        // 先调 CosyVoice，"选了 DeepSeek"就真的先调 DeepSeek，不再是四个选项一个声。
        // system_tts 不走文件合成——直接返回 null 让上层 speakWithSystem 处理。
        val preferred = activeEngine()
        if (preferred == "system_tts") {
            ttsLog("首选系统离线 TTS，跳过云端合成")
            return null
        }

        // 首选是云端付费引擎时先试它，再落到免费的 Edge/Cosy
        if (preferred == "cosy" && cloudKey != null) {
            tryCloud("CosyVoice", 2) { CloudTts.synthesize(text, dir, cloudKey!!) }?.let { return it }
        } else if (preferred == "deepseek_tts") {
            val dsKey = deepSeekKey
            if (dsKey != null) {
                tryCloud("DeepSeek", 2) { DeepSeekTts.synthesize(text, dir, dsKey) }?.let { return it }
            } else {
                ttsLog("选了 DeepSeek TTS 但未配置主对话 API Key，落到下一级")
            }
        }

        // Edge 免费链（原来的主力，也是其它选择失败后的兜底）
        repeat(SYNTH_ATTEMPTS) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(500L * attempt)
            ttsLog("文件链 Edge 尝试 ${attempt + 1}/$SYNTH_ATTEMPTS（${text.length} 字）")
            val file = runCatching { EdgeTts.synthesize(text, dir) }.getOrNull()
            if (file != null && file.length() > 0) {
                ttsLog("文件链 Edge 成功 ${file.length()}B")
                return file
            }
            ttsLog("文件链 Edge 第${attempt + 1}次失败：${EdgeTts.lastFailure ?: "空产物"}")
        }

        // CosyVoice 兜底（首选不是 cosy 时才到这里，避免重复调两次）
        val key = cloudKey
        if (key != null && preferred != "cosy") {
            tryCloud("CosyVoice", 2) { CloudTts.synthesize(text, dir, key) }?.let { return it }
        }
        return null
    }

    /** 某个云端引擎试 n 次，成功返回文件；失败记日志后返回 null 让调用方降级 */
    private suspend fun tryCloud(
        label: String,
        attempts: Int,
        synthesize: suspend () -> File?,
    ): File? {
        repeat(attempts) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(400L)
            val file = runCatching { synthesize() }.getOrNull()
            if (file != null && file.length() > 0) {
                ttsLog("文件链 $label 成功 ${file.length()}B")
                return file
            }
            ttsLog("文件链 $label 第${attempt + 1}次失败")
        }
        return null
    }

    /** 按句切分：句末标点必断；逗号/顿号超 40 字也断；单段上限约 90 字 */
    private fun splitForSpeech(text: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        fun flush() {
            val s = sb.toString().trim()
            if (s.isNotEmpty()) out.add(s)
            sb.clear()
        }
        for (ch in text) {
            sb.append(ch)
            val len = sb.length
            val isEnd = ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == '；' || ch == ';'
            val isPause = (ch == '，' || ch == ',' || ch == '、' || ch == '：') && len >= 40
            if (isEnd || isPause || len >= 90) flush()
        }
        flush()
        // 过滤纯符号段：全角标点码位也在 0x2E80 以上，不算内容，别为"。，"白跑一次合成
        return out.filter { seg ->
            seg.any { c -> c.isLetterOrDigit() || (c.code > 0x2E80 && c !in FULLWIDTH_PUNCT) }
        }
    }

    /**
     * 播放一个音频文件并挂起直到播完/出错/被取消；返回是否完整播完。
     * 不再依赖 OnCompletionListener——部分 ROM 的播放完成回调不触发，
     * 流水线会永久挂死（"播几句就不播了"的根因之一）；改为轮询播放头，
     * 播完/出错/被新播报接管都能可靠退出，还顺带消掉了强杀播放器时的"破音"。
     *
     * 起播失败要重试：这台 MTK 设备上 AudioTrack 偶发被占用/焦点切换，第一次 start 抛异常
     * 是常见事；老的实现一次失败就返回 false，上层据此整条流水线 break——听感就是
     * "播完一句突然没声了，后面全哑"。
     * 结束判据也不能看 isPlaying：缓冲/焦点抖动时它会瞬时变 false，一句会被从中间掐断，
     * 同样表现为"播到一半没声音"。改看播放头是否走完，只有连续 1.5 秒不前进才算真卡死。
     */
    private fun createConfiguredMediaPlayer(file: File, useVoice: Boolean, seekToMs: Int = 0): MediaPlayer {
        val candidate = MediaPlayer()
        val am = callAudioManager ?: callContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        candidate.setAudioAttributes(CallAudioRouter.buildPlaybackAttributes(useVoiceCall = useVoice))
        if (callMode && am != null) {
            val hasExt = CallAudioRouter.hasExternalAudioOutput(am)
            CallAudioRouter.applyPreferredDevice(
                mp = candidate,
                am = am,
                targetSpeaker = !useVoice,
                hasExternal = hasExt,
                userOverrode = true,
            )
        }
        candidate.setDataSource(file.absolutePath)
        candidate.prepare()
        if (seekToMs > 0) runCatching { candidate.seekTo(seekToMs) }
        return candidate
    }

    /** 单段播放结果：complete=整段播完且没被新一轮接管；started=是否真的出过声（没出过声的段兜底时要重读） */
    private class PlayOutcome(val complete: Boolean, val started: Boolean)

    private suspend fun playFileAwait(file: File, gen: Int): PlayOutcome {
        return withContext(Dispatchers.Main) {
            // 开播前最后核对一次代次（和 stop()/speak() 同在主线程执行，此检查无竞态窗口）：
            // 已被接管的旧流水线到此为止，一个音都不许出
            if (gen != generation) return@withContext PlayOutcome(complete = false, started = false)

            var activeUseVoice = activeAudioStreamType() == AudioManager.STREAM_VOICE_CALL
            var mp: MediaPlayer? = null
            var started = false
            for (attempt in 0 until 2) {
                if (gen != generation) break
                if (attempt > 0) delay(120)
                activeUseVoice = activeAudioStreamType() == AudioManager.STREAM_VOICE_CALL
                val candidate = try {
                    createConfiguredMediaPlayer(file, activeUseVoice).also {
                        mp = it
                        player = it
                    }
                } catch (e: Exception) {
                    ttsLog("播放器起播失败（第 ${attempt + 1} 次）：${e.javaClass.simpleName} ${e.message ?: ""}")
                    null
                }
                started = if (candidate != null && gen == generation) {
                    runCatching {
                        _state.value = State.Speaking
                        candidate.start()
                        true
                    }.getOrElse { e ->
                        ttsLog("播放器 start 失败（第 ${attempt + 1} 次）：${e.javaClass.simpleName} ${e.message ?: ""}")
                        false
                    }
                } else {
                    false
                }
                if (!started) {
                    // 只释放自己这个播放器，不误伤后继流水线
                    runCatching { candidate?.release() }
                    if (player === candidate) player = null
                    mp = null
                } else {
                    break
                }
            }
            val notStarted = PlayOutcome(complete = false, started = false)
            var active = mp ?: return@withContext notStarted
            if (!started) return@withContext notStarted

            try {
                var lastPos = -1
                var stuckMs = 0L
                while (true) {
                    if (gen != generation) break
                    val wantVoice = activeAudioStreamType() == AudioManager.STREAM_VOICE_CALL
                    if (wantVoice != activeUseVoice) {
                        val resumePos = runCatching { active.currentPosition }.getOrDefault(0).coerceAtLeast(0)
                        runCatching { if (active.isPlaying) active.stop() }
                        runCatching { active.release() }
                        if (player === active) player = null
                        val switched = runCatching {
                            createConfiguredMediaPlayer(file, wantVoice, resumePos).also { nextMp ->
                                player = nextMp
                                nextMp.start()
                            }
                        }.getOrNull()
                        if (switched == null) break
                        active = switched
                        activeUseVoice = wantVoice
                        lastPos = resumePos
                        stuckMs = 0L
                        ttsLog("MediaPlayer 播报中热切声道：voice=$wantVoice pos=${resumePos}ms")
                    }
                    val pos = runCatching { active.currentPosition }.getOrDefault(-1)
                    val dur = runCatching { active.duration }.getOrDefault(-1)
                    if (pos < 0) break // 播放器已出错
                    if (dur > 0 && pos >= dur - 30) break // 播到头
                    if (pos == lastPos) {
                        stuckMs += 150
                        if (stuckMs >= 1_500) break // 播放头真的不动了才算卡死
                    } else {
                        lastPos = pos
                        stuckMs = 0
                    }
                    delay(150)
                }
            } finally {
                runCatching { if (active.isPlaying) active.stop() }
                runCatching { active.release() }
                if (player === active) player = null
            }
            PlayOutcome(complete = gen == generation, started = started)
        }
    }

    /** 系统 TTS 兜底：初始化（带超时）→ speak → 等待完成。cloudReason=前面两级云端的具体失败原因，随报错透出 */
    private suspend fun speakWithSystem(context: Context, text: String, gen: Int, cloudReason: String? = null) {
        if (gen != generation) return
        ttsLog("落系统 TTS 兜底（${text.length} 字）")
        val engine = ensureSystemTts(context)
        if (engine == null) {
            if (gen == generation) {
                _state.value = State.Unavailable(
                    "朗读不可用：${cloudReason ?: "免费朗读和云端兜底都失败了"}；这台手机也没有可用的语音引擎。请检查网络后重试；可在设置里填「语音识别 Key」启用云端兜底",
                )
            }
            return
        }
        if (gen != generation) {
            runCatching { engine.stop() }
            return
        }
        markEchoRisk(text)
        var speakFailed = false
        withContext(Dispatchers.Main) {
            try {
                suspendCancellableCoroutine { cont ->
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            if (gen == generation) _state.value = State.Speaking
                        }

                        override fun onDone(utteranceId: String?) {
                            if (gen == generation) {
                                if (_state.value is State.Speaking) _state.value = State.Idle
                                currentText = null
                                clearEchoRisk()
                            }
                            if (cont.isActive) cont.resume(Unit)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            if (gen == generation) {
                                if (_state.value is State.Speaking) _state.value = State.Idle
                                currentText = null
                                clearEchoRisk()
                            }
                            if (cont.isActive) cont.resume(Unit)
                        }
                    })
                    val streamType = activeAudioStreamType()
                    runCatching {
                        engine.setAudioAttributes(
                            CallAudioRouter.buildPlaybackAttributes(useVoiceCall = streamType == AudioManager.STREAM_VOICE_CALL),
                        )
                    }
                    val ttsParams = Bundle().apply {
                        putString(TextToSpeech.Engine.KEY_PARAM_STREAM, streamType.toString())
                    }
                    val result = engine.speak(
                        text,
                        TextToSpeech.QUEUE_FLUSH,
                        ttsParams,
                        "lvyoubao_${System.currentTimeMillis()}",
                    )
                    if (result != TextToSpeech.SUCCESS) {
                        speakFailed = true
                        if (cont.isActive) cont.resume(Unit)
                    }
                    cont.invokeOnCancellation { runCatching { engine.stop() } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        if (gen != generation) return
        if (speakFailed) {
            _state.value = State.Unavailable("这台手机的语音引擎没有响应")
        } else if (_state.value is State.Loading) {
            // 引擎没有回调 onStart（空文本等边界），归位
            _state.value = State.Idle
        }
    }

    private suspend fun ensureSystemTts(context: Context): TextToSpeech? {
        systemTts?.let { return if (systemReady) it else null }
        val engine = withTimeoutOrNull(8_000) {
            suspendCancellableCoroutine { cont ->
                var settled = false
                val created = runCatching {
                    TextToSpeech(context.applicationContext) { status ->
                        if (settled) return@TextToSpeech
                        settled = true
                        if (status == TextToSpeech.SUCCESS) {
                            systemReady = true
                            runCatching { systemTts?.setLanguage(Locale.SIMPLIFIED_CHINESE) }
                            if (cont.isActive) cont.resume(systemTts)
                        } else {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }.getOrNull()
                if (created == null && !settled) {
                    settled = true
                    if (cont.isActive) cont.resume(null)
                }
                systemTts = created
            }
        }
        ttsLog("系统 TTS 引擎：${if (engine != null) "可用" else "不可用（初始化失败或 8 秒超时）"}")
        return engine
    }

    // ───────────────────── 整段共用一个音轨：句间无缝 ─────────────────────
    //
    // 为什么必须共用：旧链每句话「合成到文件 → new MediaPlayer → setDataSource → prepare → start」，
    // 这台 MTK 上 prepare 就要 300~600ms；再加上 Edge 每段音频首尾自带的 0.2~0.8 秒静音，
    // 一句短话被切成两段播出来就是「这，是一个好，东西」。
    // 现在整段回答只在开头建一条 AudioTrack，后面每句解成 PCM 掐掉首尾静音直接续写，
    // 段与段之间只剩解码耗时（几十毫秒，且被 2 秒的缓冲区完全吃掉）。

    private class PcmClip(val data: ByteArray, val sampleRate: Int, val channels: Int)

    private class SpeechSink(
        private val isCurrent: () -> Boolean,
        private val onStarted: () -> Unit,
    ) {
        private val trackLock = Any()
        @Volatile private var track: AudioTrack? = null
        private var streamType = AudioManager.STREAM_MUSIC
        private var channels = 1
        private var writtenBytes = 0L
        private var started = false

        /** 轨道声道数（判断某一段能不能原样写进去） */
        val channelCount: Int get() = channels

        /** 这条音轨是否真的起播过（没起播过的段，兜底朗读要从它开始） */
        val hasStarted: Boolean get() = synchronized(trackLock) { started }

        @Volatile var alive = true
            private set

        private val writtenFrames: Long get() = writtenBytes / (2L * channels)

        /** 上采样跨 buffer 的接续样本（每声道一份）：不接着上一块算，块边界就会出现台阶 */
        private val lastSamples = IntArray(2)

        /** 本段诊断累计：削波 / 突变次数，用来判断破音是"数据本身坏了"还是"播放链路坏了" */
        private var segBytes = 0L
        private var segClip = 0
        private var segJump = 0
        private var segMaxJump = 0

        /**
         * 起播前要攒够的 PCM：300ms。
         * 老实现是「第一次写就 play」，而 MediaCodec 一次只吐 85ms 左右的 PCM——
         * 缓冲里只有几十毫秒就开始放，而 Edge 的 WSS 推流接近实时（实测 4 秒收 3 秒音频），
         * 网络稍抖立刻欠载，听感就是某个字突然「破」了（用户反馈的破音就是这么来的）。
         *
         * 0.9.38 取 450ms 是保守值；实测供给速度约 1.4 倍实时、音轨缓冲 4 秒，
         * 300ms 已能盖住常见抖动，同时把首句出声再往前挪 150ms。
         * 判断有没有退步就看日志这行：`共用音轨起播：预滚 Xms` 之后若出现
         * `流式段统计` 里削波/跳变明显变多，就把它调回 450。
         */
        private val prerollBytes: Long get() = OUT_RATE * 2L * channels * PREROLL_MS / 1000

        /**
         * 建轨：**固定用 48000Hz**（设备 native 输出率），源音频（Edge 固定 24kHz）在写入前
         * 自己线性上采样。
         *
         * 为什么不再直接把 24kHz 交给 AudioTrack：那是让 AudioFlinger 的混音线程替我们重采样，
         * 而这台 MTK 机（Android 8.1）的音频链路在「24kHz 播放 + 同时录音（唤醒词常驻）」
         * 并发时，重采样 + 厂商音效（BesLoudness）会偶发处理出错，听感就是某个字劈开。
         * 自己按整数倍（24k→48k 正好 2 倍）插值，交给系统的永远是它原生的 48kHz，
         * 这一层不确定性就没了。
         */
        fun ensureTrack(rate: Int, ch: Int) {
            if (!alive) return
            val wantStream = activeAudioStreamType()
            val prevTrack: AudioTrack?
            val wasStarted: Boolean
            val needCreate: Boolean
            synchronized(trackLock) {
                if (!alive) return
                if (track != null && streamType == wantStream) return
                prevTrack = track
                wasStarted = started
                track = null
                started = false
                writtenBytes = 0L
                streamType = wantStream
                channels = if (ch > 0) ch else 1
                needCreate = true
            }
            prevTrack?.let { old ->
                runCatching { if (old.playState == AudioTrack.PLAYSTATE_PLAYING) old.pause() }
                runCatching { old.flush() }
                runCatching { old.release() }
            }
            if (!needCreate || !alive) return
            val chMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(OUT_RATE, chMask, AudioFormat.ENCODING_PCM_16BIT)
            // 缓冲 ≈4 秒 @48kHz：解码耗时、合成空档、录音抢麦都靠它吸收
            val bufSize = maxOf(minBuf * 4, 384_000)
            val created = runCatching {
                buildConfiguredAudioTrack(
                    useVoiceCall = wantStream == AudioManager.STREAM_VOICE_CALL,
                    sampleRate = OUT_RATE,
                    channels = channels,
                    bufSize = bufSize,
                )
            }.getOrNull()
            synchronized(trackLock) {
                if (!alive) {
                    runCatching { created?.release() }
                    return
                }
                track = created
                if (prevTrack != null && wasStarted && created != null) {
                    // 播报中途切免提/听筒：立即起播新音轨，无缝续读
                    started = true
                    runCatching { created.play() }
                }
            }
            ttsLog("共用音轨就绪：${OUT_RATE}Hz ${channels}ch 缓冲 ${bufSize}B（源 ${rate}Hz → 线性上采样，流=$wantStream，热切换=${prevTrack != null}）")
        }

        /** 这一段能不能原样写进已建的轨道（声道数不一致会彻底错位，直接刺耳破音） */
        fun formatMatches(rate: Int, ch: Int): Boolean =
            track == null || ch == channels

        fun writePcm(buf: java.nio.ByteBuffer, size: Int, srcRate: Int): Int {
            if (!alive) return -1
            if (track == null || streamType != activeAudioStreamType()) ensureTrack(srcRate, channels)
            val t = synchronized(trackLock) { track } ?: return -1
            val frame = 2 * channels
            val n = (size / frame) * frame // 帧对齐：奇数字节会让后面所有样本高低字节错位
            if (n <= 0) return 0
            val raw = ByteArray(n)
            val pos = buf.position()
            val lim = buf.limit()
            runCatching {
                buf.limit(minOf(lim, pos + n))
                buf.get(raw, 0, n)
            }
            runCatching {
                buf.limit(lim)
                buf.position(pos)
            }
            return push(t, raw, 0, n, srcRate)
        }

        fun writePcm(pcm: ByteArray, offset: Int, len: Int, srcRate: Int): Int {
            if (!alive) return -1
            if (track == null || streamType != activeAudioStreamType()) ensureTrack(srcRate, channels)
            val t = synchronized(trackLock) { track } ?: return -1
            val frame = 2 * channels
            val n = (len / frame) * frame
            if (n <= 0) return 0
            return push(t, pcm, offset, n, srcRate)
        }

        /** 上采样后整块写进音轨；返回消费掉的**源**字节数（调用方按它推进 offset） */
        private fun push(initialTrack: AudioTrack, src: ByteArray, offset: Int, len: Int, srcRate: Int): Int {
            val up = resample(src, offset, len, srcRate)
            var activeTrack = initialTrack
            var off = 0
            while (off < up.size) {
                if (!alive) return -1
                if (streamType != activeAudioStreamType()) {
                    ensureTrack(srcRate, channels)
                    activeTrack = synchronized(trackLock) { track } ?: return -1
                }
                val w = runCatching {
                    activeTrack.write(up, off, up.size - off, AudioTrack.WRITE_BLOCKING)
                }.getOrDefault(-1)
                if (w <= 0) return -1
                val writtenChunkOffset = off
                off += w
                count(w)
                val head = runCatching {
                    activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                }.getOrDefault(writtenFrames)
                val queuedFrames = (writtenFrames - head).coerceIn(0L, OUT_RATE * 4L)
                AecManager.feedTtsAudioReference(
                    pcmBytes = up,
                    offset = writtenChunkOffset,
                    len = w,
                    sampleRate = OUT_RATE,
                    channels = channels,
                    queuedTrackFrames = queuedFrames,
                )
            }
            return len
        }

        /**
         * 线性上采样到 [OUT_RATE]。24k→48k 是 2 倍：在「上一个样本 → 当前样本」之间插
         * 1 个中点，等效延迟半个源样本（20µs，听不出来），换来的是波形连续、块边界无台阶。
         * 非整数倍（罕见）就原样放行，交给系统重采样——那种情况至少不会因为我们的插值出错。
         */
        private fun resample(src: ByteArray, offset: Int, len: Int, srcRate: Int): ByteArray {
            val frame = 2 * channels
            val ratio = if (srcRate > 0) OUT_RATE / srcRate else 1
            if (ratio <= 1 || ratio * srcRate != OUT_RATE) {
                return if (offset == 0 && len == src.size) src else src.copyOfRange(offset, offset + len)
            }
            val srcFrames = len / frame
            val dst = ByteArray(srcFrames * ratio * frame)
            var di = 0
            for (f in 0 until srcFrames) {
                val base = offset + f * frame
                var jump = 0
                for (k in 1..ratio) {
                    for (c in 0 until channels) {
                        val x = readS16(src, base + c * 2)
                        val p = lastSamples[c]
                        val v = p + ((x - p) * k) / ratio
                        writeS16(dst, di, v)
                        di += 2
                        if (c == 0) {
                            if (v >= CLIP_LEVEL || v <= -CLIP_LEVEL) segClip++
                            val d = if (v >= p) v - p else p - v
                            if (d > jump) jump = d
                        }
                    }
                }
                for (c in 0 until channels) lastSamples[c] = readS16(src, base + c * 2)
                if (jump > JUMP_LEVEL) {
                    segJump++
                    if (jump > segMaxJump) segMaxJump = jump
                }
            }
            segBytes += dst.size
            return dst
        }

        private fun readS16(a: ByteArray, i: Int): Int =
            ((a[i + 1].toInt() shl 8) or (a[i].toInt() and 0xFF)).toShort().toInt()

        private fun writeS16(a: ByteArray, i: Int, v: Int) {
            val s = if (v > 32767) 32767 else if (v < -32768) -32768 else v
            a[i] = (s and 0xFF).toByte()
            a[i + 1] = ((s shr 8) and 0xFF).toByte()
        }

        /**
         * 打一行本段统计再清零。
         * 削波（贴顶的样本）= 源音频本身爆了；跳变（相邻样本差 > 12000 ≈ 满量程 37%）
         * = 波形断裂。两项都接近 0 却仍听到破音，就说明问题不在数据，在播放链路/音量链。
         */
        fun reportSegment(tag: String) {
            if (segBytes <= 0) return
            val ms = segBytes * 1000 / (2L * channels * OUT_RATE)
            ttsLog("${tag}段统计：${ms}ms 削波=${segClip} 跳变=${segJump}(峰${segMaxJump})")
            segBytes = 0
            segClip = 0
            segJump = 0
            segMaxJump = 0
        }

        private fun count(bytes: Int) {
            val needStart = synchronized(trackLock) {
                writtenBytes += bytes
                !started && writtenBytes >= prerollBytes
            }
            if (needStart) startNow()
        }

        /** 兜底起播：短句可能永远攒不到预滚量，写完就必须放，否则一直不出声 */
        fun ensureStarted() {
            val needStart = synchronized(trackLock) { !started && writtenBytes > 0 }
            if (needStart) startNow()
        }

        private fun startNow() {
            val t: AudioTrack?
            val prerollMs: Int
            synchronized(trackLock) {
                if (started) return
                t = track
                if (t == null) return
                started = true
                prerollMs = (writtenBytes * 1000 / (2L * channels * OUT_RATE)).toInt()
            }
            // 记下起播时的预滚量：太小 = 后面容易欠载破音，太大 = 首句变慢，调参全靠这行
            ttsLog("共用音轨起播：预滚 ${prerollMs}ms")
            runCatching { t?.play() }
            onStarted()
        }

        /** 等播放头追上写入量（= 整段真的播完）；中断时立刻返回 */
        suspend fun awaitDrained() {
            if (synchronized(trackLock) { track } == null) return
            ensureStarted()
            if (!synchronized(trackLock) { started }) return
            var lastHead = -1L
            var lastTrack: AudioTrack? = null
            var sameMs = 0L
            while (alive && isCurrent()) {
                val (t, targetFrames) = synchronized(trackLock) { track to writtenFrames }
                if (t == null) break
                if (t !== lastTrack) {
                    lastTrack = t
                    lastHead = -1L
                    sameMs = 0L
                }
                val head = runCatching { t.playbackHeadPosition.toLong() }.getOrDefault(targetFrames)
                if (head >= targetFrames - 2) break
                if (head == lastHead) {
                    sameMs += 40
                    if (sameMs >= 3_000) break // 播放头 3 秒不动 = 真卡死，别把整轮对话挂住
                } else {
                    lastHead = head
                    sameMs = 0
                }
                delay(40)
            }
            // 留一小段硬件输出缓冲排空时间，确保最后一个音节完全播出喇叭
            if (alive && isCurrent()) delay(120)
        }

        fun abort(keepAecRef: Boolean = false) {
            val t: AudioTrack?
            synchronized(trackLock) {
                if (!alive) return
                alive = false
                t = track
                track = null
            }
            runCatching { t?.pause() }
            runCatching { t?.flush() }
            runCatching { t?.release() }
            if (!keepAecRef) AecManager.resetTtsReference()
        }

        companion object {
            /** 设备 native 输出采样率：AudioFlinger 混音线程固定 48kHz，喂它 48k 就不再重采样 */
            private const val OUT_RATE = 48_000
            private const val PREROLL_MS = 300L
            /** 贴顶（≈-0.3dBFS）算削波 */
            private const val CLIP_LEVEL = 32_000
            /** 相邻样本差超过满量程 37% 算一次波形断裂 */
            private const val JUMP_LEVEL = 12_000
        }
    }

    /** 把一个 MP3 文件整段解码成 PCM（几十毫秒，远快于播放；用于共用音轨链） */
    /**
     * 把一个 MP3 文件整段解码成 PCM（几十毫秒，远快于播放；用于共用音轨链）。
     *
     * v0.9.40 改了两处，都是"解码器吐噪"的直接成因：
     * ①**按 MP3 帧边界切片喂**。老实现用 16KB 任意切块，块边界经常落在帧中间；桌面 ffmpeg
     *   遇到半个帧会自己重新同步，但这台 MTK/Android 8.1 的 audio/mpeg 解码器会就此错位，
     *   后面整段都按错位的字节流乱解。实测同一段 MP3：ffmpeg 解出峰值 18316、零削波，
     *   而这里解出来有 2487 个贴顶样本、峰值 32767 —— 听感就是段中/段末突然"破"一下。
     * ②**`want` 的计算顺序**。老代码先读 `buf.remaining()` 再 `buf.clear()`，而
     *   `getInputBuffer` 返回的是复用对象、position 还停在上次的写入处，remaining 会越来越小，
     *   最后算出 0 → `read(.., 0)` 返回 0 → 被当成 EOF 提前发 EOS。现在先 clear 再算。
     */
    private fun decodeMp3File(file: File): PcmClip? {
        var codec: MediaCodec? = null
        return try {
            val data = file.readBytes()
            if (data.isEmpty()) return null
            // WAV 不是 mp3：直接读 PCM，不走下面的 mpeg 解码器（否则选 DeepSeek 后在流水线里会静音）
            if (WavFile.isWav(data)) return decodeWavPcm(data)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG)
            codec = c
            c.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_MPEG, 24_000, 1),
                null, null, 0,
            )
            c.start()
            val out = java.io.ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var rate = 24_000
            var ch = 1
            var pos = skipId3(data)
            var eosQueued = false
            var done = false
            var idleAfterEos = 0
            while (!done) {
                if (!eosQueued) {
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)
                        if (buf == null || pos >= data.size) {
                            c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        } else {
                            buf.clear()
                            val cap = buf.remaining()
                            val end = frameAlignedEnd(data, pos, cap)
                            val n = end - pos
                            if (n <= 0) {
                                // 尾部凑不出一个完整帧（填充字节）：直接收尾
                                c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eosQueued = true
                            } else {
                                buf.put(data, pos, n)
                                c.queueInputBuffer(inIdx, 0, n, 0, 0)
                                pos += n
                            }
                        }
                    }
                }
                val outIdx = c.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    idleAfterEos = 0
                    if (info.size > 0) {
                        runCatching {
                            val fmt = c.outputFormat
                            rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        val b = c.getOutputBuffer(outIdx)
                        if (b != null && info.offset >= 0 && info.offset + info.size <= b.capacity()) {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            val arr = ByteArray(info.size)
                            b.get(arr)
                            out.write(arr)
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
                } else if (eosQueued) {
                    idleAfterEos++
                    // ~3 秒仍无输出：解码器卡在坏数据上，别把 IO 线程挂住
                    if (idleAfterEos > 300) {
                        ttsLog("整段解码 EOS 后无输出，强制收尾（${data.size}B）")
                        break
                    }
                }
            }
            val pcm = out.toByteArray()
            if (pcm.isEmpty()) return null
            // 兜底：把解码器可能吐出来的短爆音段补掉（见 repairClipped）
            val fixed = repairClipped(pcm, ch)
            if (fixed > 0) ttsLog("整段解码修补爆音 ${fixed} 个样本（${file.length()}B）")
            PcmClip(pcm, rate, ch)
        } catch (e: Exception) {
            ttsLog("整段解码失败：${e.javaClass.simpleName} ${e.message ?: ""}")
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    /**
     * 解析 wav（DeepSeek TTS 产物）的 data chunk 为 PCM16。只支持 16-bit PCM，
     * 其它编码格式返回 null，上层会退回单文件 MediaPlayer 播放（它认识 wav）。
     * 头部的解析（含"长度未知"的流式 WAV）在 [WavFile] 里，和单测共用。
     */
    private fun decodeWavPcm(data: ByteArray): PcmClip? {
        val wav = WavFile.parsePcm16(data) ?: return null
        val pcm = data.copyOfRange(wav.dataOffset, wav.dataOffset + wav.dataSize)
        ttsLog("wav 解码成功（${wav.sampleRate}Hz/${wav.channels}ch，${pcm.size}B）")
        return PcmClip(pcm, wav.sampleRate, wav.channels)
    }

    /** 跳过 ID3v2 头（Edge 产物没有，别处来的 mp3 可能带） */
    private fun skipId3(d: ByteArray): Int {
        if (d.size < 10) return 0
        if (d[0] != 'I'.code.toByte() || d[1] != 'D'.code.toByte() || d[2] != '3'.code.toByte()) return 0
        val size = ((d[6].toInt() and 0x7F) shl 21) or ((d[7].toInt() and 0x7F) shl 14) or
            ((d[8].toInt() and 0x7F) shl 7) or (d[9].toInt() and 0x7F)
        return minOf(d.size, 10 + size)
    }

    /**
     * 从 [pos] 起、不超过 [pos]+[cap] 的最大帧边界。
     * 往回最多退 1600 字节（24kHz/48kbps 下每帧 144 字节，够退十来帧）找一个可信帧头；
     * 实在找不到就原样切（让解码器自己重新同步，总比卡死强）。
     */
    private fun frameAlignedEnd(d: ByteArray, pos: Int, cap: Int): Int {
        val limit = minOf(d.size, pos + cap)
        if (limit >= d.size) return d.size
        var p = limit
        val floor = maxOf(pos, limit - 1600)
        while (p > floor) {
            if (looksLikeFrameStart(d, p)) return p
            p--
        }
        return limit
    }

    private fun isMp3FrameHeader(d: ByteArray, i: Int): Boolean {
        if (i + 1 >= d.size) return false
        if ((d[i].toInt() and 0xFF) != 0xFF) return false
        return ((d[i + 1].toInt() and 0xFF) and 0xE0) == 0xE0
    }

    /**
     * 可信帧头：0xFFEx 之外，再往后 144 字节（24kHz/48kbps MPEG2-L3 的固定帧长）也必须是帧头。
     * 只看两字节的话，音频数据内部偶然出现的 0xFFE? 会被误判成帧头，切点反而落到帧中间。
     */
    private fun looksLikeFrameStart(d: ByteArray, i: Int): Boolean {
        if (!isMp3FrameHeader(d, i)) return false
        if (i + 288 >= d.size) return true // 临近文件尾，少一重校验
        return isMp3FrameHeader(d, i + 144) && isMp3FrameHeader(d, i + 288)
    }

    /**
     * 修补解码器吐出的爆音：连续 ≥4 个贴顶样本（|s| ≥ 32000）在正常语音里几乎不可能出现，
     * 是解码器在坏帧上填噪声的典型特征（单个样本偶尔贴顶是正常的强瞬态，不动它）。
     * 用爆音段前后的样本做线性插值填掉，听感从"啪"变得几乎察觉不到。
     * 返回修补的样本数（0 = 没发现问题）。
     */
    private fun repairClipped(pcm: ByteArray, channels: Int): Int {
        if (channels != 1) return 0 // 只处理 Edge 的单声道产物；多声道不该被这样填平
        val frame = 2 * channels
        val frames = pcm.size / frame
        if (frames < 16) return 0
        fun at(i: Int): Int = ((pcm[i * frame + 1].toInt() shl 8) or (pcm[i * frame].toInt() and 0xFF)).toShort().toInt()
        fun put(i: Int, v: Int) {
            val s = if (v > 32767) 32767 else if (v < -32768) -32768 else v
            val base = i * frame
            for (c in 0 until channels) {
                pcm[base + c * 2] = (s and 0xFF).toByte()
                pcm[base + c * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
        }
        var i = 0
        var fixed = 0
        while (i < frames) {
            val v = at(i)
            if (v >= 32000 || v <= -32000) {
                var j = i
                while (j < frames) {
                    val w = at(j)
                    if (w >= 32000 || w <= -32000) j++ else break
                }
                if (j - i >= 4) {
                    val before = if (i > 0) at(i - 1) else 0
                    val after = if (j < frames) at(j) else 0
                    val span = j - i + 1
                    for (k in i until j) {
                        val t = (k - i + 1).toLong() * 1000 / span
                        put(k, (before + ((after - before) * t / 1000)).toInt())
                    }
                    fixed += j - i
                }
                i = j
            } else {
                i++
            }
        }
        return fixed
    }

    /**
     * 掐掉一段音频首尾的静音。Edge 每段合成都带一截首尾静音，短句一句一段地拼起来时，
     * 这些静音就是听感里那些莫名其妙的停顿。首留 100ms（别削掉字头）、尾留 240ms（自然收尾）。
     *
     * 阈值从 500(-36dBFS) 降到 260(-42dBFS)：句首的 s/sh/x/zh 这类弱辅音经常就在 -38~-40dBFS，
     * 老阈值会把它们当底噪削掉，"这是一个好东西"的"这"就成了半个音——用户听成"破音"。
     */
    private fun trimSilence(clip: PcmClip): ByteArray {
        val pcm = clip.data
        val frameBytes = 2 * clip.channels
        val frames = pcm.size / frameBytes
        if (frames < 200) return pcm
        val threshold = 260 // ≈ -42dBFS：比这还轻的才是底噪
        fun ampAt(i: Int): Int {
            var m = 0
            val base = i * frameBytes
            for (c in 0 until clip.channels) {
                val lo = pcm[base + c * 2].toInt() and 0xFF
                val hi = pcm[base + c * 2 + 1].toInt()
                val v = ((hi shl 8) or lo).toShort().toInt()
                val a = if (v < 0) -v else v
                if (a > m) m = a
            }
            return m
        }
        var first = 0
        while (first < frames && ampAt(first) < threshold) first++
        if (first >= frames) return ByteArray(0) // 整段静音（合成出错），丢掉别占时间
        var last = frames - 1
        while (last > first && ampAt(last) < threshold) last--
        val lead = clip.sampleRate * 100 / 1000
        val tail = clip.sampleRate * 240 / 1000
        val start = maxOf(0, first - lead)
        val end = minOf(frames, last + tail)
        return pcm.copyOfRange(start * frameBytes, end * frameBytes)
    }

    /**
     * 段首段尾做几毫秒线性淡入淡出。句与句是两次独立合成的 PCM，直接首尾相接时，
     * 接缝两端的波形可能相差很大（一个高电平直接跳到另一个高电平），传进扬声器就是一声
     * "啪"，很容易被听成某个字破了。淡入 4ms / 淡出 10ms 在听感上完全无感，但接缝处
     * 一定从 0 起、到 0 落，波形不会再跳。原地改 [pcm]。
     */
    private fun applyEdgeFade(pcm: ByteArray, channels: Int, sampleRate: Int, fadeInMs: Int, fadeOutMs: Int) {
        val frame = 2 * channels
        val total = pcm.size / frame
        if (total < 16) return
        fun applyFade(from: Int, count: Int, gainAt: (Int) -> Int) {
            if (count <= 0) return
            for (k in 0 until count) {
                val base = (from + k) * frame
                val g = gainAt(k)
                for (c in 0 until channels) {
                    val i = base + c * 2
                    val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
                    val s = (v.toLong() * g / 1000).toInt()
                    pcm[i] = (s and 0xFF).toByte()
                    pcm[i + 1] = ((s shr 8) and 0xFF).toByte()
                }
            }
        }
        val inFrames = minOf(total, sampleRate * fadeInMs / 1000)
        applyFade(0, inFrames) { k -> ((k + 1).toLong() * 1000 / inFrames).toInt() }
        val outFrames = minOf(total, sampleRate * fadeOutMs / 1000)
        applyFade(total - outFrames, outFrames) { k -> ((outFrames - k).toLong() * 1000 / outFrames).toInt() }
    }

    /**
     * 流式播放器（秒播核心，参考实现 MSE 边收边播的原生等价物）：
     * WSS 到来的 MP3 帧经 [feed] 入队，解码循环喂 MediaCodec（audio/mpeg）解出 PCM 写 AudioTrack，
     * 攒够 ~150ms 预滚量就起播（防网络小抖动造成开头顿挫）；EOS 后排空解码器、
     * 等播放头追上写入量才算播完。MediaCodec/AudioTrack 旧构造都是 API 21 方案（minSdk=21 兼容车机）。
     */
    private class Mp3StreamPlayer(
        private val onStarted: () -> Unit,
        private val isCurrent: () -> Boolean, // 播报代次仍有效（未被停止/接管）
        /** 非空则写进整段共用的那条音轨（流水线播报），句间无缝；空则自己建轨（普通 speak 链路） */
        private val sink: SpeechSink? = null,
    ) {
        private val input = LinkedBlockingQueue<ByteArray>()
        private var codec: MediaCodec? = null
        private var track: AudioTrack? = null
        private var trackStreamType = AudioManager.STREAM_MUSIC
        private var sampleRate = 24_000
        private var channels = 1
        private var writtenFrames = 0L
        private var writtenBytes = 0L
        private var started = false

        /** 累计收到的 MP3 字节数（诊断日志用） */
        var receivedBytes = 0L
            private set

        @Volatile private var aborted = false

        /** OkHttp 回调线程调用：音频帧入队，立即返回 */
        fun feed(bytes: ByteArray) {
            if (!aborted && bytes.isNotEmpty()) {
                receivedBytes += bytes.size
                input.put(bytes)
            }
        }

        /** 输入结束：解码器排空后自然收尾 */
        fun endInput() {
            if (!aborted) input.put(EOS)
        }

        /** 用户停止/被接管：立即静音并解锁阻塞中的 write/dequeue */
        fun abort() {
            if (aborted) return
            aborted = true
            input.clear()
            input.put(EOS)
            runCatching { track?.pause() }
            runCatching { track?.release() }
            runCatching { codec?.stop() }
            AecManager.resetTtsReference()
        }

        /**
         * 解码+播放主循环（挂起直到播完/被接管/中止）。返回是否解码出过 PCM（出过声）。
         * 网络帧不与 MP3 帧对齐、且常大于解码器输入缓冲——放不下的部分记入 [leftover]，
         * 与下一帧拼着喂，绝不静默丢弃（丢了就是吞字/破音）。
         */
        suspend fun run(gen: Int): Boolean {
            var sawPcm = false
            var eosQueued = false
            var drained = false
            var idleAfterEos = 0 // EOS 后解码器一直无输出的空转计数（看门狗：解码器错误卡死时兜底退出）
            var leftover: ByteArray? = null
            var pendingEos = false // 收到 EOS 但 leftover 还没喂完：等喂完再发 EOS
            try {
                val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG)
                codec = c
                c.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_MPEG, 24_000, 1), null, null, 0)
                c.start()
                ttsLog("MediaCodec MP3 解码器就绪")
                val info = MediaCodec.BufferInfo()
                while (!aborted && isCurrent()) {
                    if (!eosQueued) {
                        val inIdx = c.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = c.getInputBuffer(inIdx)
                            // 老实现是 `val data = leftover ?: polled`——只要 leftover 非空，
                            // 刚从队列里 poll 出来的那一帧就再也没人用了，MP3 字节流中间被挖掉一块，
                            // 解码出来就是某个字突然「破」掉。这里改成「接到 leftover 后面」，
                            // 一个字节都不许丢；EOS 也先挂起，等 leftover 喂完再发。
                            val polled = input.poll()
                            var data = leftover
                            if (polled === EOS) {
                                pendingEos = true
                            } else if (polled != null) {
                                data = if (data == null) polled else data + polled
                                leftover = null
                            }
                            if (pendingEos && data == null) {
                                c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eosQueued = true
                            } else if (buf != null && data != null) {
                                val cap = buf.capacity()
                                if (data.size <= cap) {
                                    buf.put(data, 0, data.size)
                                    c.queueInputBuffer(inIdx, 0, data.size, 0, 0)
                                    leftover = null
                                } else {
                                    // 放不下：填满缓冲，剩下的与下一帧拼着继续喂
                                    buf.put(data, 0, cap)
                                    c.queueInputBuffer(inIdx, 0, cap, 0, 0)
                                    leftover = data.copyOfRange(cap, data.size)
                                }
                            } else {
                                // 暂无数据：还回空槽，10ms 后再来（leftover 保持待喂）
                                c.queueInputBuffer(inIdx, 0, 0, 0, 0)
                            }
                        }
                    }
                    val outIdx = c.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        idleAfterEos = 0
                        if (info.size > 0) {
                            ensureTrack(c.outputFormat)
                            if (sink == null && track == null) {
                                c.releaseOutputBuffer(outIdx, false)
                                break
                            }
                            val out = c.getOutputBuffer(outIdx)
                            if (out != null) {
                                out.position(info.offset)
                                out.limit(info.offset + info.size)
                                // 有流水线会话：PCM 续写进共用音轨，段间不留缝
                                val w = if (sink != null) {
                                    sink.writePcm(out, info.size, sampleRate)
                                } else {
                                    val t = track!!
                                    val pos = out.position()
                                    val lim = out.limit()
                                    val raw = ByteArray(info.size)
                                    runCatching {
                                        out.get(raw, 0, info.size)
                                        out.limit(lim)
                                        out.position(pos)
                                    }
                                    val written = t.write(out, info.size, AudioTrack.WRITE_BLOCKING)
                                    if (written > 0) {
                                        val head = runCatching {
                                            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                        }.getOrDefault(writtenFrames)
                                        val nextWrittenFrames = writtenFrames + written / (2L * channels)
                                        val queuedFrames = (nextWrittenFrames - head).coerceIn(0L, sampleRate * 4L)
                                        AecManager.feedTtsAudioReference(
                                            pcmBytes = raw,
                                            offset = 0,
                                            len = written,
                                            sampleRate = sampleRate,
                                            channels = channels,
                                            queuedTrackFrames = queuedFrames,
                                        )
                                    }
                                    written
                                }
                                if (w > 0) {
                                    sawPcm = true
                                    if (sink == null) {
                                        writtenFrames += w / (2L * channels)
                                        writtenBytes += w
                                        if (!started && (writtenBytes >= prerollBytes() || eosQueued)) {
                                            started = true
                                            track?.play()
                                            onStarted()
                                        }
                                    }
                                } else if (w < 0) {
                                    ttsLog("AudioTrack.write 错误码 $w，停止本段")
                                    break
                                }
                            }
                        }
                        c.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) drained = true
                    } else if (eosQueued) {
                        idleAfterEos++
                        // ~5 秒仍无输出：解码器多半已出错卡死（drained 永远等不到），兜底退出
                        if (idleAfterEos > 300) {
                            ttsLog("解码器 EOS 后持续无输出，看门狗强制收尾")
                            break
                        }
                    }
                    if (eosQueued && drained) break
                }
                // 流式段收尾：短句可能一直攒不到预滚量，强制起播，别让这一句憋着不出声
                if (sink != null) {
                    sink.ensureStarted()
                    sink.reportSegment("流式")
                }
                // 等播完：播放头追上写入量（部分 ROM 的回调不可靠，与 playFileAwait 同样用轮询）
                // 共用音轨时不在这里等——整段回答的收尾由 awaitPlaybackDone 统一等
                if (sink == null && track != null && started) {
                    while (!aborted && isCurrent()) {
                        val activeTrack = track ?: break
                        if (activeTrack.playbackHeadPosition >= writtenFrames) break
                        delay(80)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ttsLog("流式解码/播放异常：${e.javaClass.simpleName} ${e.message ?: ""}")
            } finally {
                releaseInternal()
            }
            return sawPcm
        }

        /** 预滚量（字节）：~150ms 的 PCM，起播前攒一点防开头顿挫 */
        private fun prerollBytes(): Long = sampleRate * 2L * channels * 150 / 1000

        private fun ensureTrack(fmt: MediaFormat) {
            runCatching {
                sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }
            // 流水线会话：整段回答共用一条音轨，这里只负责把它建起来（含声道热切换）
            if (sink != null) {
                sink.ensureTrack(sampleRate, channels)
                return
            }
            val wantStream = activeAudioStreamType()
            if (track != null && trackStreamType == wantStream) return
            val old = track
            val wasStarted = started
            track = null
            old?.let {
                runCatching { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause() }
                runCatching { it.flush() }
                runCatching { it.release() }
            }
            writtenFrames = 0L
            writtenBytes = 0L
            trackStreamType = wantStream
            val chMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
            // 缓冲给足：Edge 下发快于实时，写入端要能吸收突发（64KB ≈ 1.3 秒 @24kHz 单声道）
            val bufSize = maxOf(minBuf * 4, 64_000)
            val created = buildConfiguredAudioTrack(
                useVoiceCall = wantStream == AudioManager.STREAM_VOICE_CALL,
                sampleRate = sampleRate,
                channels = channels,
                bufSize = bufSize,
            )
            track = created
            if (old != null && wasStarted) {
                started = true
                runCatching { created.play() }
            }
        }

        private fun releaseInternal() {
            runCatching { track?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause() } }
            runCatching { track?.release() }
            track = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
        }

        companion object {
            /** 空数组哨兵 = 输入流结束（feed 保证不进空数组，不会与真实帧混淆） */
            private val EOS = ByteArray(0)
        }
    }
}

/**
 * 边生成边播的播报会话：普通模式（提问页）与大字模式共用。
 *
 * 为什么要有它：灵动模式一直是「AI 一吐字就按句切、首句走流式秒播」，
 * 而普通/大字模式是「等整段回答落地 → 再整段朗读」——同一台机器上两套体验，
 * 用户感受就是「灵动模式按住说完就出声，普通模式要干等好几秒」。
 * 这里把灵动模式那条流水线抽出来复用：
 *
 *   1. [feed] 增量喂 AI 吐出来的文本，遇到句末标点就切一段送合成；
 *   2. 首段走 `playStreamedPiece`（边收 WSS 音频帧边播，首声 ≈ 首帧耗时）；
 *   3. 其余段在后台预取成文件，按顺序续写进同一条 AudioTrack，句间无缝。
 *
 * 失败自愈：首段流式一帧没出来就退回文件链；整条链一声没出（[spoke] 仍为 false），
 * 调用方可以照旧走 [TtsPlayer.speak] 整段兜底。
 */
class LiveTtsSession(context: Context) {

    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main)
    private val gen: Int = TtsPlayer.startStreamSession()

    private val buffer = StringBuilder()
    private var spokenUpTo = 0
    private var finished = false

    private val firstPiece = CompletableDeferred<String?>()
    private val pieces = Channel<String>(Channel.UNLIMITED)
    private val audio = Channel<Pair<File, String>>(Channel.UNLIMITED)
    private val dir = File(context.applicationContext.cacheDir, "tts_live").apply {
        runCatching { mkdirs() }
        // 上一轮被打断时没播到的文件会留在这里，每轮开播前清一次
        runCatching { listFiles()?.forEach { it.delete() } }
    }

    /** 这一轮到底有没有真的出声（false = 调用方该走整段兜底） */
    @Volatile
    var spoke: Boolean = false
        private set

    /**
     * 「这轮播报到底谁来出声」的裁决，只在有答案时完成一次：
     * true = 流式播报已经接上；false = 首句彻底没出声（连不上/解码失败），调用方该整段兜底。
     *
     * 为什么不用固定计时器：实测 4 字首句从送出到出声要 1.7 秒（WSS 握手 0.9s + 首帧 + 预滚），
     * 用 1.2 秒判定就会把还没起播的流式播报掐死、再整段重读一遍——又慢又重复。
     */
    private val decision = CompletableDeferred<Boolean>()
    private val completed = CompletableDeferred<Boolean>()

    /** 等裁决（最多 [timeoutMs]）；超时按「没出声」处理 */
    suspend fun awaitSpoken(timeoutMs: Long = 4_000): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { decision.await() } ?: spoke

    /** 等整轮流水线播报（含所有预取片段与音轨排空）真正完全结束 */
    suspend fun awaitCompleted(timeoutMs: Long = 60_000): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { completed.await() } ?: spoke

    /**
     * 第一声真的出来时回调（主线程）。
     * 极短的回答可能在 AI 结束时还没起播，调用方靠它把「已接手」这个状态补上，
     * 否则会误判成没出声、再整段朗读一遍——同一段话放两遍。
     */
    @Volatile
    var onFirstSound: (() -> Unit)? = null

    /** 整轮播报结束回调（无论成功还是兜底退出）；主线程异步由调用方调度 */
    @Volatile
    var onFinished: ((spoke: Boolean) -> Unit)? = null

    init {
        // 音轨一开播就算「接上了」。不能等 playStreamedPiece 返回——它要等整段流式音频
        // 播完才返回（实测 4.3 秒），而兜底判定在 4 秒左右就问了，晚一步就等于每次都误判成没出声。
        scope.launch {
            TtsPlayer.state.collect { st ->
                if (st is TtsPlayer.State.Speaking && TtsPlayer.isActive(gen)) markSpoke()
            }
        }
        // 合成器：句子一到就合成，不等播放（合成约 1.5s/句，播放 4~6s/句，队列会稳定领先）。
        // 文件和句文本一起入队：播放侧要靠文本标记「这一句含不含唤醒词」（回声风险）。
        scope.launch(Dispatchers.IO) {
            try {
                for (piece in pieces) {
                    if (!TtsPlayer.isActive(gen)) break
                    val f = TtsPlayer.synthesizeOnly(piece, dir)
                    if (f != null) audio.send(f to piece)
                }
            } finally {
                audio.close()
            }
        }
        // 播放器：首句边收边播，之后严格按顺序播预取好的文件
        scope.launch {
            try {
                ttsLog("LiveTts 会话启动（代次 $gen）")
                val head = firstPiece.await()
                if (head.isNullOrBlank()) {
                    ttsLog("LiveTts 首句为空（全文没切出可播片段），直接放行裁决")
                } else {
                    ttsLog("LiveTts 首句到手（${head.length} 字），代次有效=${TtsPlayer.isActive(gen)}")
                }
                if (!head.isNullOrBlank() && TtsPlayer.isActive(gen)) {
                    val streamed = TtsPlayer.playStreamedPiece(head, gen)
                    ttsLog("LiveTts 首句流式结果=$streamed")
                    if (streamed) {
                        markSpoke()
                    } else if (TtsPlayer.isActive(gen)) {
                        // 流式一帧都没出（连不上/协议失败）：这一句退回文件链，别把首句丢了
                        val f = TtsPlayer.synthesizeOnly(head, dir)
                        if (f != null) {
                            val ok = TtsPlayer.playPrepared(f, gen, head)
                            ttsLog("LiveTts 首句退文件链播放结果=$ok")
                            if (ok) markSpoke()
                            runCatching { f.delete() }
                        } else {
                            ttsLog("LiveTts 首句文件链也合成失败")
                        }
                    }
                }
                // 首句这一轮已经定生死了：还没出声就赶紧告诉上层，让它整段兜底，
                // 别一直等着后面那些还没合成的句子
                if (!spoke) {
                    ttsLog("LiveTts 首句没出声 → 裁决 false（上层将整段兜底朗读）")
                    decision.complete(false)
                }
                for ((f, piece) in audio) {
                    if (!TtsPlayer.isActive(gen)) {
                        runCatching { f.delete() }
                        break
                    }
                    if (TtsPlayer.playPrepared(f, gen, piece)) markSpoke()
                    runCatching { f.delete() }
                }
                // 文件都写进音轨不等于播完了，等播放头追上写入量再收尾
                TtsPlayer.awaitPlaybackDone(gen)
            } catch (_: CancellationException) {
                TtsPlayer.stop()
            } catch (e: Throwable) {
                // 以前这里只 catch CancellationException：任何别的异常都会直接冲进 finally，
                // 裁决按 spoke=false 收了，上层整段兜底——而真正的原因一行日志都没有。
                ttsLog("LiveTts 播放协程异常：${e.javaClass.simpleName} ${e.message ?: ""}")
            } finally {
                // 兜底：任何路径退出时都要给出裁决，否则调用方会一直等
                if (!decision.isCompleted) decision.complete(spoke)
                ttsLog("LiveTts 会话结束：出声=$spoke 裁决=${if (decision.isCompleted) "已给" else "未给"}")
                TtsPlayer.endStreamSession(gen)
                completed.complete(spoke)
                runCatching { onFinished?.invoke(spoke) }
                // 这一轮结束：顺手把状态监听协程收掉，别留一个常驻 collect
                job.cancel()
            }
        }
    }

    /** 喂一段新吐出来的文本（可在任意线程调用） */
    @Synchronized
    fun feed(chunk: String) {
        if (chunk.isEmpty() || finished) return
        buffer.append(chunk)
        var cut = findCut(spokenUpTo, !firstPiece.isCompleted)
        while (cut >= 0) {
            val isFirst = !firstPiece.isCompleted
            val len = cut + 1 - spokenUpTo
            val minLen = if (isFirst) MIN_FIRST_PIECE else MIN_PIECE
            if (len < minLen) {
                // 太碎的片段不单独成段（「好。」「是的。」各自起播听感像结巴）：
                // 注意这里**不能动 spokenUpTo**，只是跳过这个切点，让它并进下一句
                // 关键：这里必须是「首句还没落地就继续按首句规则找」。
                // 写死 false 会导致「好的，……」这种短开头被跳过之后，
                // 下一次切点要等 40 字或句号——短回答于是整段合成，声音永远晚于文字。
                cut = findCut(cut + 1, !firstPiece.isCompleted)
                continue
            }
            val piece = buffer.substring(spokenUpTo, cut + 1).trim()
            spokenUpTo = cut + 1
            emit(piece)
            cut = findCut(spokenUpTo, !firstPiece.isCompleted)
        }
        // 长句兜底：一口气说到上限还没标点，先播出去，别让人干等
        val limit = if (!firstPiece.isCompleted) FIRST_TTS_CHARS else 48
        if (buffer.length - spokenUpTo >= limit) {
            val piece = buffer.substring(spokenUpTo).trim()
            spokenUpTo = buffer.length
            emit(piece)
        }
    }

    /** 回答结束：把最后没标点的余量播掉并收尾 */
    @Synchronized
    fun finish() {
        if (finished) return
        finished = true
        val tail = buffer.substring(spokenUpTo).trim()
        spokenUpTo = buffer.length
        if (tail.isNotEmpty()) emit(tail)
        // 全文没有可播内容时也要放行首句通道，否则播放器永远等在第一句上
        if (!firstPiece.isCompleted) firstPiece.complete(null)
        pieces.close()
    }

    /** 打断（用户又问了 / 离开页面）：立刻静音并释放 */
    fun cancel() {
        finished = true
        decision.complete(false)
        completed.complete(false)
        TtsPlayer.stop()
        job.cancel()
        pieces.close()
        runCatching { dir.listFiles()?.forEach { it.delete() } }
    }

    private fun markSpoke() {
        if (spoke) return
        spoke = true
        decision.complete(true)
        ttsLog("LiveTts 已出声（代次 $gen），裁决 true")
        runCatching { onFirstSound?.invoke() }
    }

    private fun emit(piece: String) {
        // 每段出声前清洗：emoji 不念、段首的信封字段头（"answer": / steps:[）不念
        val clean = TtsPlayer.spokenClean(piece)
        if (clean.isBlank()) return
        if (!firstPiece.complete(clean)) pieces.trySend(clean)
    }

    /** 从 [from] 起找句末标点；首句允许在逗号处切（8 字起），后续要求 40 字起 */
    private fun findCut(from: Int, isFirst: Boolean): Int {
        val pauseMin = if (isFirst) 8 else 40
        for (i in from until buffer.length) {
            val c = buffer[i]
            if ((c in "。！？!?；;…" || c.code == 10) && i - from + 1 >= 3) return i
            val isPause = c == '，' || c == ',' || c == '、' || c == '：' || c == ':'
            if (isPause && i - from + 1 >= pauseMin) return i
        }
        return -1
    }

    private companion object {
        const val MIN_FIRST_PIECE = 4
        const val MIN_PIECE = 10
        const val FIRST_TTS_CHARS = 18
    }
}
