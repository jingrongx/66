package com.lvyoubao.app.ui.common

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.lvyoubao.app.data.LogStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 连续对话引擎（方案 B：半双工自动轮转 + 可选真·语音打断 barge-in）：
 * AudioRecord(VOICE_COMMUNICATION + 系统 AEC/NS) → 帧级 RMS 能量 VAD → 静音断句切段 WAV → 回调给调用方。
 *
 * 回声处理（打断效果好坏的关键）：
 * - 音源 VOICE_COMMUNICATION + AcousticEchoCanceler/NoiseSuppressor：免原生库，多数设备能压掉自己喇叭的回声；
 *   无 AEC 的设备（机器人 BSP 实测全不可用）压不住自己——所以打断**不能靠电平瞬时判**；
 * - **播报期间攒「打断候选段」**：灵敏度 >0 时照常断句（阈值抬高 + 开播 300ms 静默窗 + 连续 3 帧），
 *   候选段交付 onUtterance，由会话层转写后用 EchoGuard 裁决——回声丢弃、播报继续；真人话先停播报再发问；
 *   灵敏度 0 = 播报期间纯丢弃（半双工，打断靠点按/按住）；
 * - 混采候选段的转写质量一般，宁可打断晚 1~2 秒，也不冒「回答只出两三个字就被自己掐掉」的险。
 *
 * 断句节奏：说话中静音 800ms 判说完（老人语速慢，停顿不抢断）；最短语音 300ms（低于当噪声丢弃）；
 * 单段上限 30 秒强制切（防忘词录满内存）。320ms 前滚缓冲保证首字不被掐。
 *
 * 线程模型：专用采集线程阻塞读；对外只有回调（在音频线程触发，调用方自行切协程）。
 */
class ContinuousConversation(
    private val context: Context,
    private val listener: Listener,
    private val config: Config = Config(),
) {

    interface Listener {
        /** 刚检测到有人开口（开口后约 160~320ms）：给界面即时反馈，不用等整句识别完 */
        fun onSpeechStart() {}

        /** 一段完整语音（WAV 16k 单声道，调用方负责上传 ASR 并删除文件） */
        /**
         * 一段话录完。snrDb = 本段峰值 - 开口前环境底噪：
         * 单麦没有波束成形，这是「说话人离得多近/多响」最靠谱的代理——
         * 近讲 25~40dB，隔一个房间或电视串音通常 < 12dB。
         */
        fun onUtterance(wav: File, snrDb: Float)

        /** 播报中被真人开口打断（调用方应立刻停 TTS/取消在途回答） */
        fun onBargeIn()

        /** 空闲超时（一直没说话），调用方决定退出连续模式 */
        fun onAutoTimeout()

        /** 麦克风打不开等硬错误，调用方应停止引擎 */
        fun onError(message: String)
    }

    data class Config(
        val silenceEndMs: Long = 800L,      // 静音多久算说完
        val minSpeechMs: Long = 300L,       // 短于此的当噪声丢弃
        val maxUtteranceMs: Long = 30_000L, // 单段强制切断
        /**
         * 段内「还在说吗」的相对判定（dB）：低于本段峰值这么多就算这句说完了；0 = 关闭。
         * 嘈杂环境里噪声底一抬高，绝对门槛就再也压不下去——实测一句 2 秒的话能被拖成 18 秒，
         * 转写跟着慢一个量级。人声通常比环境高 15~25dB，掉到峰值以下 16dB 就是收段时机。
         */
        val peakDropDb: Float = 0f,
        val bargeInSensitivity: Int = 1,    // 0=关（半双工）1=标准 2=灵敏
        val echoWindowMs: Long = 300L,      // TTS 起振静默窗
        /**
         * 空闲多久回调超时（一直没人说话）。<= 0 = 永不超时：
         * 免按通话整场都靠这口麦轮转，退出只认「挂断」，不能安静一会儿就被收走。
         */
        val idleTimeoutMs: Long = 60_000L,
        /**
         * 播报结束后的静默期：房间混响/回声尾音还在衰减（无 AEC 设备尤其明显），
         * 这段时间采到的一律当回声丢弃——「播完才能收听」的最后一道闸。
         * 灵敏度 0 的半双工模式下，它兜住播报刚停那几百毫秒最容易漏进来的尾巴。
         */
        val postTtsBlackoutMs: Long = 1_000L,
        /**
         * 软静默：黑窗内不再「直接丢帧」，而是先把帧攒进前滚缓冲；一旦电平在回升（真人开口）
         * 就带着黑窗开头的音频立刻起振。解决「播报刚停马上说话，头几个字被吞」——
         * 硬黑窗下用户那 1 秒根本没进缓冲，再准的 ASR 也认不出不存在的字。
         * 喇叭余音是单调衰减的，用「电平回升 + RNNoise 人声概率」跟真人开口分开。
         */
        val postTtsSoftListen: Boolean = true,
        // 待机唤醒用的起振灵敏度：相对底噪的余量越小、绝对阈值越低，越容易开口就触发。
        // 默认值沿用原行为（12dB / -45dBFS）；唤醒监听按设置里的灵敏度档位覆盖。
        val onsetMarginDb: Float = 12f,
        val minOnsetDb: Float = -45f,
        /** 是否用 RNNoise 做神经网络降噪（48k 域推理；不可用/太慢会自动退回不降噪） */
        val denoise: Boolean = true,
        /**
         * 语速自适应收段：老人说话常有 1~2 秒的思考停顿，固定静音判据会把一句话切成两半，
         * 后半句单独送去识别就是「还没说完就发出去了」。
         * 打开后会记住本句内出现过的最长停顿，收段门槛 = max(silenceEndMs, 最长停顿×1.7，上限 1.6 秒）。
         */
        val adaptiveSilence: Boolean = false,
        /**
         * 待机档的「这段到底像不像人话」门槛（RNNoise 语音概率 0~1）。
         * 只靠电平分不开「用户喊小源小源」和「直播里的人在说话」——实测两者都能到 -10dBFS / 20dB 信噪比。
         * 之前取 0.2 太松（纯背景人声常常也能擦线过），0.45 是 RNNoise 在人声/噪声上的常用分界。
         * 播报中（barge-in）不吃这条：那时用户就是要打断，宁可松一点。
         * RNNoise 不可用时 denoiseVad = -1，自动放行，不会把耳朵堵死。
         */
        val standbyVadMin: Float = 0.45f,
    )

    companion object {
        private const val SAMPLE_RATE = 16_000

        // 100Hz 一阶高通系数：R/(R+dt)，R=1/(2π·100)，dt=1/16000
        private const val HP_ALPHA = 0.9622f
        private const val FRAME_SAMPLES = 1_280          // 80ms @ 16kHz
        private const val FRAME_MS = 80L
        private const val PREROLL_FRAMES = 4             // 320ms 前滚，保首字
        private const val ONSET_RUN_STANDBY = 3          // 待机档连续 3 帧（240ms）：配合模型概率去抖，压掉直播里的短促气口
        private const val ONSET_RUN_TTS = 3              // 播报中连续 3 帧才算真人（240ms，防回声误触发）
        private const val MIN_ABS_ONSET_DB = -45f        // 安静房间的绝对起点
        private const val BARGE_ABS_DB_STD = -35f        // 打断绝对阈值（标准档）
        private const val BARGE_ABS_DB_HOT = -42f        // 打断绝对阈值（灵敏档）
        private const val MAX_READ_ERRORS = 60           // 连续读失败 ~5 秒判麦克风被占
    }

    private val stateLock = Any()
    @Volatile private var running = false
    @Volatile private var starting = false
    @Volatile private var stopRequested = false
    @Volatile private var ttsActive = false
    @Volatile private var ttsEchoRisk = false
    @Volatile private var ttsStartedAt = 0L
    @Volatile private var ttsEndedAt = 0L
    @Volatile private var busy = false

    /** 一组采集配置：采样率 x 采集源 */
    private data class CaptureCfg(val rate: Int, val source: Int, val label: String)

    /**
     * 采集配置阶梯（v0.9.20）：这台设备的 **16k 通道是废的**——
     * 直采出来全是满量程削顶方波（实测峰值 0dBFS），ASR 只会瞎猜，表现就是「喊破嗓子也唤不醒」。
     * 全双工通话早就改成「48k 采 + 软件降采样」才好；唤醒监听一直是 16k 直采，等于一直喂废数据。
     * 顺序按实测可用性排：48k/voip 最稳，往下逐级降级。
     */
    private val captureLadder = listOf(
        // MIC 源优先：按住说话走的就是 MIC（MediaRecorder 44.1k），实测波形干净、识别准；
        // voip 源在没切 MODE_IN_COMMUNICATION 时增益会被拉满，实测峰值 0dBFS 削顶。
        CaptureCfg(48_000, MediaRecorder.AudioSource.MIC, "48k/mic"),
        CaptureCfg(48_000, MediaRecorder.AudioSource.VOICE_RECOGNITION, "48k/asr"),
        CaptureCfg(16_000, MediaRecorder.AudioSource.MIC, "16k/mic"),
        CaptureCfg(16_000, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "16k/voip"),
    )

    /**
     * 采集顺序按「当下是否在播 TTS」动态排：这台设备的 HAL 在播报时不允许
     * MIC 源起麦（start() 直接 -38 EINVAL），实测连试三次全失败才降级到 asr 源，
     * 白扔 240ms 起振时间。播报中直接把 asr 源排第一位，一次就成。
     */
    private fun captureOrder(): List<CaptureCfg> =
        if (!ttsActive) captureLadder else listOf(
            // 播报中走通话模式（MODE_IN_COMMUNICATION），voip 源增益正常且自带系统回声消除：
            // 念题/回答的外放声不再混进识别（这台机 MIC 源播报中起不来、asr 源无 AEC，实测识别差）。
            // 全双工链路早已 voip 优先，同设备实测可用；启动失败会自动逐级降级，风险可控。
            CaptureCfg(48_000, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "48k/voip（播报中）"),
            CaptureCfg(48_000, MediaRecorder.AudioSource.VOICE_RECOGNITION, "48k/asr（播报中）"),
            CaptureCfg(48_000, MediaRecorder.AudioSource.MIC, "48k/mic"),
            CaptureCfg(16_000, MediaRecorder.AudioSource.MIC, "16k/mic"),
            CaptureCfg(16_000, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "16k/voip"),
        )

    @Volatile private var activeRate = SAMPLE_RATE

    private var record: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var startThread: Thread? = null
    private var audioThread: Thread? = null

    // VAD 状态（仅音频线程访问）
    private var noiseFloorDb = -60f

    /** RNNoise 本帧的人声概率（0~1），-1 = 没跑降噪 */
    private var denoiseVad = -1f

    /** 当前环境噪声底（dBFS）：只给上层写日志/调参看，别拿它做判活决策 */
    fun debugNoiseFloorDb(): Float = noiseFloorDb

    /** 距上一人声帧的静默毫秒数（免按通话的「等他说完」预算用）；还没听过人声返回极大值 */
    fun currentSilenceMs(): Long {
        val last = lastVoiceAt
        return if (last == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - last
    }

    /** 空转惩罚：待机起振门槛临时抬高的幅度（dB）与截止时刻 */
    @Volatile private var onsetBoostDb = 0f
    @Volatile private var onsetBoostUntil = 0L

    /**
     * 临时抬高待机起振门槛。用在「待机反复开麦、云端却转写为空」的场景：
     * 屋里直播/旁人聊天能过电平门槛，但根本不是对机器说话。连续空转时就把耳朵暂时捂上几十秒，
     * 省电、省云端配额，也少占采集通道（真人喊唤醒词时不容易撞车）。传 0 立即恢复。
     */
    fun boostOnset(boostDb: Float, durationMs: Long) {
        onsetBoostDb = boostDb
        onsetBoostUntil = if (boostDb <= 0f) 0L else SystemClock.elapsedRealtime() + durationMs
        if (boostDb > 0f) {
            LogStore.log("wake", "待机起振门槛临时 +${boostDb.toInt()}dB（${durationMs / 1000} 秒）")
        }
    }

    private fun standbyBoost(): Float =
        if (onsetBoostUntil > SystemClock.elapsedRealtime()) onsetBoostDb else 0f
    private var voiceRun = 0
    private var inSpeech = false
    private var speechStartAt = 0L
    private var speechPeakDb = -120f

    /** 本句内出现过的最长停顿（毫秒）：说话人越慢，收段门槛自动越宽 */
    private var longestPauseMs = 0L
    private var segmentNoiseDb = -60f

    /** 播后黑窗内攒的帧：真人一开口就整段带回，不再吞掉头几个字 */
    private val blackoutFrames = ArrayDeque<ShortArray>()
    private var lastBlackoutDb = -120f
    private var lastClipLogAt = 0L

    // 100Hz 一阶高通的状态（去空调/桌面震动/手持低频轰鸣）
    private var hpPrevIn = 0f
    private var hpPrevOut = 0f
    @Volatile private var lastVoiceAt = 0L
    private var readErrors = 0
    private val preroll = ArrayDeque<ShortArray>(PREROLL_FRAMES)
    private var segment = ByteArrayOutputStream()
    private var segmentSamples = 0
    private var lastActivityAt = 0L

    private fun releaseAudioHandles(
        rec: AudioRecord?,
        aec: AcousticEchoCanceler?,
        ns: NoiseSuppressor?,
    ) {
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
    }

    /**
     * 启动采集（后台重试，不阻塞调用方）。
     * 音频策略在旧录音刚 release 的交接期，新 AudioRecord 的 startRecording 会不生效
     * （构造成功但停在 STOPPED）——退出应用/停唤醒后马上点连聊最容易撞上。后台重试 5 次
     * （每次重建 AudioRecord，约 1.5 秒窗口）；最终失败才回调一次 onError。
     */
    fun start() {
        synchronized(stateLock) {
            if (running || starting) return
            stopRequested = false
            starting = true
            startThread = thread(name = "conv-start") {
                try {
                    var lastReason = "麦克风启动失败"
                    for (attempt in 0 until 5) {
                        if (stopRequested) return@thread // 重试期间被 stop：放弃启动
                        val reason = tryStartOnce()
                        if (reason == null) return@thread // 成功：tryStartOnce 内已进入采集态并起采集线程
                        lastReason = reason
                        if (stopRequested) return@thread
                        if (attempt < 4) {
                            try {
                                Thread.sleep(300)
                            } catch (_: InterruptedException) {
                                return@thread
                            }
                        }
                    }
                    if (!stopRequested) {
                        listener.onError(lastReason)
                    }
                } finally {
                    synchronized(stateLock) {
                        starting = false
                        if (startThread === Thread.currentThread()) {
                            startThread = null
                        }
                    }
                }
            }
        }
    }

    /** 尝试创建 AudioRecord 并进入采集态；成功返回 null（已起采集线程），失败返回原因（已自清理） */
    @SuppressLint("MissingPermission")
    private fun tryStartOnce(): String? {
        var lastError = "这台设备的麦克风参数读不出来，连续对话用不了"
        var opened: AudioRecord? = null
        var openedCfg: CaptureCfg? = null
        for (cfg in captureOrder()) {
            if (stopRequested) return "已取消启动"
            val minBuf = AudioRecord.getMinBufferSize(
                cfg.rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                lastError = "麦克风参数读不出来（${cfg.label}）"
                continue
            }
            val rec = try {
                AudioRecord(
                    cfg.source,
                    cfg.rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, cfg.rate / 1000 * 80 * 2 * 4),
                )
            } catch (e: Exception) {
                lastError = "麦克风启动失败：${e.message ?: "被占用"}"
                continue
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                lastError = "麦克风被占用或无权限，连续对话开不了"
                continue
            }
            // 必须显式 startRecording：v0.8.90 漏了这一步，AudioRecord 不进入采集态，read 全部失败，
            // 5 秒后误报「麦克风读不到数据」退出（长按说话走 MediaRecorder 是另一条路所以没事）
            runCatching { rec.startRecording() }
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING && !stopRequested) {
                // 上一路会话刚释放时 start() 常回 -38（ENOSYS），等一下重试同一路大概率就成。
                // 不重试的话会白白降级到 16k/voip 那条削顶通道（实测 48k/mic 是唯一干净的一路）。
                try {
                    Thread.sleep(80)
                } catch (_: InterruptedException) {
                    releaseAudioHandles(rec, null, null)
                    return "已取消启动"
                }
                if (!stopRequested) {
                    runCatching { rec.startRecording() }
                }
            }
            if (stopRequested) {
                releaseAudioHandles(rec, null, null)
                return "已取消启动"
            }
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                rec.release()
                lastError = "麦克风没能开始采集（${cfg.label} 被占用）"
                LogStore.log("conv", "采集配置 ${cfg.label} 启动失败，降级下一路")
                continue
            }
            opened = rec
            openedCfg = cfg
            break
        }
        val cfg = openedCfg ?: return lastError
        val rec = opened ?: return lastError

        if (stopRequested) {
            releaseAudioHandles(rec, null, null)
            return "已取消启动"
        }
        if (config.denoise) {
            // 懒加载：第一次开麦才加载 .so，失败也只是没有降噪
            if (!RnNoise.ensure()) LogStore.log("conv", "降噪不可用，按原始音频继续")
        }
        if (stopRequested) {
            releaseAudioHandles(rec, null, null)
            return "已取消启动"
        }
        LogStore.log("conv", "采集配置：${cfg.label}（VAD 在 16k 上跑，${cfg.rate / SAMPLE_RATE} 倍降采样）")
        // 系统 AEC/NS：压掉自己喇叭的回声与稳态噪声，打断体验的底线（拿不到就靠动态阈值兜底）
        // 系统 AEC/NS：以前只 create 没 setEnabled，效果器一直是关的（等于白建）。
        // 现在真正打开并回读状态——这台 BSP 支不支持，日志里一眼能看到。
        val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId) else null
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId) else null
        // 回声消除只在「允许打断」的会话里开：单麦设备的 AEC 没有干净的参考信号，
        // 常把近讲人声也当回声压掉；待机唤醒用不到打断，宁可不冒这个险。
        if (config.bargeInSensitivity > 0) runCatching { aec?.enabled = true }
        runCatching { ns?.enabled = true }
        LogStore.log(
            "conv",
            "系统音效：降噪 ${if (ns?.enabled == true) "开" else "不可用"}，" +
                "回声消除 ${if (aec?.enabled == true) "开" else "不可用"}",
        )
        // 在锁内原子检查 stopRequested 并挂载句柄 + 置 running=true，消灭启动与 stop() 之间的孤儿竞态
        val aborted = synchronized(stateLock) {
            if (stopRequested) {
                true
            } else {
                record = rec
                activeRate = cfg.rate
                echoCanceler = aec
                noiseSuppressor = ns
                noiseFloorDb = -60f
                denoiseVad = -1f
                voiceRun = 0
                inSpeech = false
                readErrors = 0
                lastActivityAt = SystemClock.elapsedRealtime()
                running = true
                audioThread = thread(name = "conv-audio") {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                    captureLoop()
                }
                false
            }
        }
        if (aborted) {
            releaseAudioHandles(rec, aec, ns)
            return "已取消启动"
        }
        return null
    }

    fun stop() {
        val st: Thread?
        val at: Thread?
        val rec: AudioRecord?
        val aec: AcousticEchoCanceler?
        val ns: NoiseSuppressor?
        val wasActive: Boolean
        synchronized(stateLock) {
            wasActive = running || starting || record != null
            stopRequested = true
            running = false
            st = startThread
            at = audioThread
            rec = record
            aec = echoCanceler
            ns = noiseSuppressor
            audioThread = null
            record = null
            echoCanceler = null
            noiseSuppressor = null
        }
        if (!wasActive) {
            LogStore.log("conv", "stop 跳过：会话未启动")
            return
        }
        // 先打断睡眠中的启动线程，并停掉 AudioRecord 唤醒阻塞中的 read()，再 join，避免无谓卡顿或并发释放
        st?.interrupt()
        runCatching { rec?.stop() }
        if (st != null && st !== Thread.currentThread()) {
            runCatching { st.join(2000) }
        }
        if (at != null && at !== Thread.currentThread()) {
            runCatching { at.join(1500) }
        }
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { rec?.release() }
        LogStore.log("conv", "stop 已释放 AudioRecord（mic 让出）")
    }

    /** TTS 开始/结束播报（播报中：攒打断候选段，回声裁决在会话层）；结束时记静默期起点 */
    fun setTtsActive(active: Boolean) {
        if (active) {
            ttsStartedAt = SystemClock.elapsedRealtime()
            blackoutFrames.clear()
            lastBlackoutDb = -120f
        } else {
            ttsEndedAt = SystemClock.elapsedRealtime()
        }
        if (ttsActive != active) {
            ttsActive = active
            LogStore.log(
                "wake",
                "采集会话#${hashCode()} 播报状态=$active" + if (active) "（回声风险=$ttsEchoRisk → KWS${if (ttsEchoRisk) "停喂" else "照喂可打断"}）" else "（KWS 恢复常喂）",
            )
        }
    }

    /**
     * TTS 正在播的这句含不含唤醒词（回声风险）。含（喇叭在念「小源」）时播报期间停喂 KWS，
     * 防自己触发自己；不含时照喂——播报中喊「小源小源」就能打断答非所问的回答。
     */
    fun setTtsEchoRisk(risk: Boolean) {
        if (ttsEchoRisk != risk) {
            ttsEchoRisk = risk
            if (ttsActive) LogStore.log("wake", "采集会话#${hashCode()} 播报中回声风险=$risk → KWS${if (risk) "停喂" else "照喂可打断"}")
        }
    }

    /** 调用方正忙着处理（转写/AI/编排）：暂停空闲计时 */
    fun setBusy(value: Boolean) {
        busy = value
        if (value) lastActivityAt = SystemClock.elapsedRealtime()
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val factor = (activeRate / SAMPLE_RATE).coerceAtLeast(1)
        val raw = ShortArray(FRAME_SAMPLES * factor)
        try {
            while (running) {
                // AudioRecord 常短读：补齐一整帧（80ms）再判活，帧长稳定 VAD 才准
                var filled = 0
                while (filled < raw.size && running) {
                    val rec = record ?: return
                    val n = try {
                        rec.read(raw, filled, raw.size - filled)
                    } catch (e: Exception) {
                        return
                    }
                    if (n <= 0) break
                    filled += n
                }
                if (!running) break
                if (filled < raw.size) {
                    if (++readErrors > MAX_READ_ERRORS) {
                        running = false
                        listener.onError("麦克风连续读不到数据（可能被其他应用占用）")
                        break
                    }
                    continue
                }
                readErrors = 0
                repairClipping(raw)
                // 降噪必须在 48k 原始域上做（RNNoise 的模型就是按 48k/10ms 训练的），
                // 处理完再降到 16k 给 VAD 与 WAV。降噪后的电平才是「人说话 vs 电视在响」
                // 能分得开的依据——不降噪时底噪一抬到 -24dBFS，峰值回落判据就永远不成立。
                if (RnNoise.enabled) {
                    denoiseVad = RnNoise.processInPlace(raw, activeRate)
                    RnNoise.takeStats()?.let { LogStore.log("denoise", it) }
                }
                processFrame(if (factor == 1) raw else downsampleTo16k(raw, factor), FRAME_SAMPLES)
            }
        } finally {
            // 若采集循环因错误自行退出而外部未先调用 stop()，确保自身把 AudioRecord 释掉
            val rec: AudioRecord?
            val aec: AcousticEchoCanceler?
            val ns: NoiseSuppressor?
            synchronized(stateLock) {
                running = false
                if (audioThread === Thread.currentThread()) audioThread = null
                rec = record
                aec = echoCanceler
                ns = noiseSuppressor
                record = null
                echoCanceler = null
                noiseSuppressor = null
            }
            if (rec != null || aec != null || ns != null) {
                releaseAudioHandles(rec, aec, ns)
                LogStore.log("conv", "采集线程退出自清理完成（mic 已让出）")
            }
        }
    }

    /**
     * 满量程削顶修复：这台 BSP 的 mic 增益偏高，日志里大量「峰0dBFS」——
     * 削顶后方波谐波会把 SenseVoice 带偏，转写出「It is red / The letter add sound」这类胡话。
     * 对连续 ±32767 的平顶段做线性插值，尽量还原包络；硬件增益仍建议调低，这里只是兜底。
     */
    private fun repairClipping(buf: ShortArray) {
        var clipped = 0
        var i = 0
        while (i < buf.size) {
            val v = buf[i].toInt()
            if (v != 32767 && v != -32768) {
                i++
                continue
            }
            clipped++
            val start = i
            while (i < buf.size && (buf[i].toInt() == 32767 || buf[i].toInt() == -32768)) i++
            val end = i
            val left = if (start > 0) buf[start - 1].toInt() else if (end < buf.size) buf[end].toInt() else 0
            val right = if (end < buf.size) buf[end].toInt() else left
            for (k in start until end) {
                val t = (k - start + 1).toFloat() / (end - start + 1)
                buf[k] = (left + (right - left) * t).coerceIn(-32000f, 32000f).toInt().toShort()
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (clipped > buf.size / 20 && now - lastClipLogAt > 5_000L) {
            lastClipLogAt = now
            LogStore.log("conv", "采集削顶：本帧 $clipped/${buf.size} 点满量程，已插值修复（ASR 错字多时请降低 mic 增益）")
        }
    }

    /** 48k 采集降采样到 16k（factor 点均值）：VAD 与 WAV 都还按 16k 走，上游不用改 */
    private fun downsampleTo16k(src: ShortArray, factor: Int): ShortArray {
        val outSamples = src.size / factor
        val out = ShortArray(outSamples)
        var i = 0
        var o = 0
        while (i + factor <= src.size) {
            var sum = 0
            var k = 0
            while (k < factor) {
                sum += src[i + k]
                k++
            }
            out[o] = (sum / factor).coerceIn(-32768, 32767).toShort()
            o++
            i += factor
        }
        return out
    }

    /**
     * 100Hz 一阶高通：低音炮/空调/桌面共振占了噪声能量的一大半，却一点人声信息都没有。
     * 滤掉之后底噪能降几 dB，VAD 的相对判据才有东西可比。
     */
    private fun highPass(buf: ShortArray, n: Int) {
        for (i in 0 until n) {
            val x = buf[i].toFloat()
            val y = HP_ALPHA * (hpPrevOut + x - hpPrevIn)
            hpPrevIn = x
            hpPrevOut = y
            buf[i] = y.coerceIn(-32768f, 32767f).toInt().toShort()
        }
    }

    private fun processFrame(buf: ShortArray, n: Int) {
        val now = SystemClock.elapsedRealtime()
        highPass(buf, n)
        val frame = buf.copyOf(n)
        // 端侧唤醒词：待机时把这一帧喂给 KWS。播报中**只有念到「小源」的句子**（回声风险）停喂，
        // 其余句子照喂——半双工收音虽丢弃，但 KWS 一直活着，答非所问的回答播到一半，
        // 喊「小源小源」就能打断重听（打断后收音在唤醒流程里重新开）。feed() 只是入队，
        // 模型前向在 kws-decoder 线程。
        if (!ttsActive || !ttsEchoRisk) LocalKws.feed(frame)
        val db = (20.0 * log10(rmsOf(frame) / 32768.0 + 1e-6)).toFloat()

        // 空闲帧缓慢跟踪噪声底（只在非语音帧更新，说话时不许把底噪拉高）
        if (!inSpeech && db > -90f) {
            noiseFloorDb = noiseFloorDb * 0.95f + db * 0.05f
        }

        // ---------- 播报期间：攒「打断候选段」，绝不因电平瞬时停播 ----------
        // 无 AEC 的设备（机器人实测系统音效全不可用）喇叭自己的声音轻松越过打断阈值，
        // 起振即停播 = 回答只出两三个字就被自己掐掉。电平分不开「真人插话」和「自己念」，
        // 所以播报中照常攒候选段（阈值抬高 + 起振静默窗 + 连续 3 帧），到静音交付
        // onUtterance，由会话层转写后用 EchoGuard 裁决：是回声 → 丢弃、播报继续；
        // 是真人话 → 先停播报/取消在途回答再发问。代价是打断晚 1~2 秒，换来不再自打断。
        if (ttsActive) {
            pushPreroll(frame)
            if (config.bargeInSensitivity == 0) return
            val onsetDb = if (config.bargeInSensitivity >= 2) {
                maxOf(noiseFloorDb + 12f, BARGE_ABS_DB_HOT)
            } else {
                maxOf(noiseFloorDb + 20f, BARGE_ABS_DB_STD)
            }
            if (inSpeech) {
                lastVoiceAt = now
                lastActivityAt = now
                if (db > speechPeakDb) speechPeakDb = db
                appendSegment(frame)
                if (now - lastVoiceAt > config.silenceEndMs) endSpeech(now)
                if (inSpeech && now - speechStartAt > config.maxUtteranceMs) endSpeech(now)
            } else {
                if (db >= onsetDb && now - ttsStartedAt >= config.echoWindowMs) {
                    if (++voiceRun >= ONSET_RUN_TTS) startSpeech(now, frame)
                } else {
                    voiceRun = 0
                }
            }
            return
        }

        // 播报刚结束的静默期：混响/回声尾音还在衰减。
        // 旧版直接 return，用户播完立刻开口时头 1 秒根本没进缓冲——ASR 再好也认不出没录到的字。
        // 现在把黑窗内的帧攒起来；只有「电平回升 + RNNoise 认为像人声」才提前起振并带回这些帧，
        // 单调衰减的喇叭余音不会误触发；黑窗结束仍没人说话就整段丢弃。
        val sinceTtsEnd = now - ttsEndedAt
        if (!inSpeech && sinceTtsEnd < config.postTtsBlackoutMs) {
            blackoutFrames.addLast(frame)
            val keep = (config.postTtsBlackoutMs / FRAME_MS).toInt() + 2
            while (blackoutFrames.size > keep) blackoutFrames.removeFirst()
            val bargeOnset = maxOf(noiseFloorDb + config.onsetMarginDb, config.minOnsetDb)
            val rising = db > lastBlackoutDb + 1.5f
            val voiceLike = denoiseVad < 0f || denoiseVad >= config.standbyVadMin
            if (config.postTtsSoftListen && sinceTtsEnd >= 160L &&
                db >= bargeOnset && rising && voiceLike
            ) {
                LogStore.log("conv", "播报尾音未散但检测到真人起振（${sinceTtsEnd}ms），带前滚开听")
                preroll.clear()
                blackoutFrames.forEach { preroll.addLast(it) }
                blackoutFrames.clear()
                startSpeech(now, frame)
                return
            } else {
                lastBlackoutDb = db
            }
        } else if (!inSpeech && blackoutFrames.isNotEmpty()) {
            // 黑窗里全是余音/安静：整段丢掉，不让尾音混进下一句的前滚
            blackoutFrames.clear()
            lastBlackoutDb = -120f
        }

        val onsetDb = maxOf(noiseFloorDb + config.onsetMarginDb, config.minOnsetDb) + standbyBoost()
        // 峰值回落：段内电平掉到峰值以下 peakDropDb，即便还高于绝对门槛也认为这句说完了。
        // 不加这条，屋里有人聊天/开着电视时，一段话永远等不到「静音」，只能靠 maxUtteranceMs 硬切。
        val peakSilent = inSpeech && config.peakDropDb > 0f && db < speechPeakDb - config.peakDropDb
        // 模型判定「这一帧不像人话」时，即使电平够也不起振：
        // 电视/直播/旁人聊天经常比安静人声还响（实测 -10dBFS、20dB 信噪比），光看电平分不开。
        val vadVeto = !inSpeech && denoiseVad >= 0f && denoiseVad < config.standbyVadMin
        val isVoice = db >= onsetDb && !peakSilent && !vadVeto
        val requiredRun = ONSET_RUN_STANDBY
        // 上一帧人声距今多久：用来学「这个人一句话里能停多长」
        val gapSinceVoice = if (lastVoiceAt == 0L) 0L else now - lastVoiceAt

        if (isVoice) {
            // 停顿后又开口：把这次停顿记下来当本句的节奏参考（<300ms 是字间气口，不算）
            if (inSpeech && gapSinceVoice in 300..4_000 && gapSinceVoice > longestPauseMs) {
                longestPauseMs = gapSinceVoice
            }
            lastVoiceAt = now
            lastActivityAt = now
            if (!inSpeech) {
                voiceRun++
                if (voiceRun >= requiredRun) startSpeech(now, frame)
                // 起振窗内的帧先进前滚缓冲，窗一过若继续说话能带上开头
                if (!inSpeech) pushPreroll(frame)
            } else {
                appendSegment(frame)
            }
            if (db > speechPeakDb) speechPeakDb = db
        } else {
            voiceRun = 0
            if (inSpeech) {
                appendSegment(frame) // 静音帧也录，保留自然尾音
                // 收段门槛跟着说话人自己的节奏走：本句里他停过 1.5 秒，就等他 2.4 秒再收，
                // 而不是死守 1.15 秒把人家的后半句切成新的一句（"还没说完就发出去了"）。
                // 上限从 2.6 秒收到 1.6 秒：按 ×1.7 推，句中停 1 秒就要多等 2.6 秒才收段，
                // 用户体感是「我说完了它还在发呆」。1.6 秒已经能盖住正常换气停顿。
                val needSilence = if (config.adaptiveSilence) {
                    maxOf(config.silenceEndMs, minOf(longestPauseMs * 17 / 10, 1_600L))
                } else {
                    config.silenceEndMs
                }
                if (now - lastVoiceAt > needSilence) endSpeech(now)
            }
        }

        // 单段上限：说个没完也强制切，防内存涨满
        if (inSpeech && now - speechStartAt > config.maxUtteranceMs) endSpeech(now)

        // 空闲超时：既没在说话也没在放 TTS、调用方也不忙，安静太久交还控制权
        // （idleTimeoutMs <= 0 = 关闭：免按通话整场挂在这口麦上，退出只认挂断）
        if (config.idleTimeoutMs > 0 && !inSpeech && !ttsActive && !busy &&
            now - maxOf(lastActivityAt, lastVoiceAt) > config.idleTimeoutMs
        ) {
            lastActivityAt = now // 只报一次，等调用方 stop()
            listener.onAutoTimeout()
        }
    }

    private fun startSpeech(now: Long, currentFrame: ShortArray) {
        inSpeech = true
        runCatching { listener.onSpeechStart() } // 音频线程直接回调，调用方只做轻量状态更新
        speechStartAt = now
        speechPeakDb = -120f
        longestPauseMs = 0L
        segmentNoiseDb = noiseFloorDb
        segment = ByteArrayOutputStream()
        segmentSamples = 0
        preroll.forEach { appendSegmentInternal(it) } // 前滚带上首字
        preroll.clear()
        appendSegmentInternal(currentFrame)
    }

    private fun pushPreroll(frame: ShortArray) {
        preroll.addLast(frame)
        while (preroll.size > PREROLL_FRAMES) preroll.removeFirst()
    }

    private fun appendSegment(frame: ShortArray) {
        if (!inSpeech) return
        appendSegmentInternal(frame)
    }

    private fun appendSegmentInternal(frame: ShortArray) {
        val bytes = ByteArray(frame.size * 2)
        frame.forEachIndexed { i, s ->
            bytes[i * 2] = (s.toInt() and 0xFF).toByte()
            bytes[i * 2 + 1] = (s.toInt() shr 8 and 0xFF).toByte()
        }
        segment.write(bytes)
        segmentSamples += frame.size
    }

    private fun endSpeech(now: Long) {
        inSpeech = false
        val speechMs = now - speechStartAt
        val data = segment.toByteArray()
        segment = ByteArrayOutputStream()
        segmentSamples = 0
        if (speechMs < config.minSpeechMs) return // 太短当噪声丢弃
        val wav = pcmToWav(data)
        val file = File(context.cacheDir, "conv_${System.currentTimeMillis()}.wav")
        val snrDb = speechPeakDb - segmentNoiseDb
        runCatching {
            FileOutputStream(file).use { it.write(wav) }
            listener.onUtterance(file, snrDb)
        }.onFailure {
            listener.onError("录音保存失败，请重试")
        }
    }

    private fun rmsOf(frame: ShortArray): Double {
        var sum = 0.0
        for (s in frame) {
            val v = s.toDouble()
            sum += v * v
        }
        return sqrt(sum / frame.size)
    }

    /** 16kHz 单声道 PCM16 → WAV（44 字节头），硅基流动直接收 */
    private fun pcmToWav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val total = 36 + pcm.size
        val header = ByteArray(44)
        fun le32(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = (value shr 8 and 0xFF).toByte()
            header[offset + 2] = (value shr 16 and 0xFF).toByte()
            header[offset + 3] = (value shr 24 and 0xFF).toByte()
        }
        fun le16(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = (value shr 8 and 0xFF).toByte()
        }
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        le32(4, total)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        le32(16, 16)          // fmt 块长度
        le16(20, 1)           // PCM
        le16(22, 1)           // 单声道
        le32(24, sampleRate)
        le32(28, sampleRate * 2) // byteRate
        le16(32, 2)           // blockAlign
        le16(34, 16)          // bitsPerSample
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        le32(40, pcm.size)
        return header + pcm
    }
}
