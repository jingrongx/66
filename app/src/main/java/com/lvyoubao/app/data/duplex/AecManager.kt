package com.lvyoubao.app.data.duplex

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.os.SystemClock
import com.lvyoubao.app.data.CallAudioRouter
import com.lvyoubao.app.data.DeviceProfile
import com.lvyoubao.app.data.LogStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * 全应用统一的回声消除（AEC）策略中心与软件参考总线：
 *
 * 1. **策略决策 [resolvePlan]**：综合用户设置（[MODE_AUTO] / [MODE_HARDWARE] / [MODE_SOFTWARE] / [MODE_OFF]）、
 *    设备能力（`AcousticEchoCanceler.isAvailable()`）、容器限制（鸿蒙卓易通免提锁听筒）与运行时健康状态，
 *    决定走「原生通信硬件 AEC」还是「高音质媒体外放 + SpeexDSP 软件 AEC」；
 * 2. **硬件 AEC 实效性自检**：部分设备虽然 `isAvailable()` 返回 true 但实际固件没消干净。
 *    在硬件 AEC 开启期间若连续 3 次触发回声拦截（EchoGuard），自动将本机标记为「硬件 AEC 不可靠」并切换到软件 AEC；
 * 3. **TTS 软件参考总线**：为经典通话与待机唤醒链路共享一条 SpeexDSP 实例，将 [TtsPlayer] 写入 AudioTrack 的 PCM
 *    （含硬件播放头延迟估算）实时喂给 [ContinuousConversation] 做回声抵消。
 */
object AecManager {

    const val MODE_AUTO = "auto"
    const val MODE_HARDWARE = "hardware"
    const val MODE_SOFTWARE = "software"
    const val MODE_OFF = "off"

    private const val PREFS_NAME = "aec_health_prefs"
    private const val KEY_HW_UNRELIABLE = "hw_aec_marked_unreliable"
    private const val LEAK_THRESHOLD = 3
    private const val REF_EXPIRY_MS = 1_500L

    data class AecPlan(
        val useCommunicationRoute: Boolean,
        val enableHardwareAec: Boolean,
        val enableSoftwareAec: Boolean,
        val allowSpeakerBargeIn: Boolean,
        val reason: String,
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var configuredMode: String = MODE_AUTO
        private set

    @Volatile
    var hwAecMarkedUnreliable: Boolean = false
        private set

    @Volatile
    private var consecutiveLeaks = 0

    private val _policyRevision = MutableStateFlow(0L)
    /** 策略或硬件健康状态发生变化时递增，通知活跃通话立即重算或切换通道 */
    val policyRevision: StateFlow<Long> = _policyRevision.asStateFlow()

    // 非全双工（TtsPlayer + ContinuousConversation）共用的软件 AEC 实例与活跃消费者计数
    private val ttsSoftwareAec = SoftwareAec()
    private val activeTtsConsumers = AtomicInteger(0)

    @Volatile
    private var ttsLastRefElapsedMs = 0L

    @Volatile
    private var ttsHasReference = false

    fun init(context: Context, initialMode: String) {
        val app = context.applicationContext
        appContext = app
        configuredMode = normalizeMode(initialMode)
        hwAecMarkedUnreliable = runCatching {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_HW_UNRELIABLE, false)
        }.getOrDefault(false)
    }

    fun setMode(mode: String) {
        val normalized = normalizeMode(mode)
        if (configuredMode != normalized) {
            configuredMode = normalized
            _policyRevision.value++
            LogStore.log("aec", "AEC 模式切换为：$normalized")
        }
    }

    fun normalizeMode(mode: String?): String = when (mode?.trim()?.lowercase()) {
        MODE_HARDWARE, MODE_SOFTWARE, MODE_OFF -> mode.trim().lowercase()
        else -> MODE_AUTO
    }

    fun isHardwareAecDeclared(): Boolean =
        runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)

    fun isSpeexNativeReady(): Boolean = SpeexAec.isAvailable()

    /**
     * 核心决策矩阵（纯逻辑，可直接 JVM 单元测试）：
     *
     * - [speakerphone] true=免提外放, false=听筒
     * - [hasExternalOutput] true=已接有线/蓝牙耳机等外部设备（无扬声器空气回声）
     * - [isDuplex] true=豆包全双工音频引擎, false=经典串行通话/待机监听
     */
    fun resolvePlan(
        mode: String,
        isZhuoyi: Boolean,
        isLandscapeRobot: Boolean,
        hasExternalOutput: Boolean,
        speakerphone: Boolean,
        hwDeclared: Boolean,
        hwUnreliable: Boolean,
        isDuplex: Boolean = false,
    ): AecPlan {
        val m = normalizeMode(mode)

        // 1. 听筒模式：物理听筒出声必须走通信路由，音量极小贴耳无需软件 AEC
        if (!speakerphone && !hasExternalOutput) {
            val useHw = hwDeclared && m != MODE_OFF && m != MODE_SOFTWARE
            return AecPlan(
                useCommunicationRoute = true,
                enableHardwareAec = useHw,
                enableSoftwareAec = false,
                allowSpeakerBargeIn = true,
                reason = if (useHw) "听筒通信路由+硬件AEC" else "听筒通信路由",
            )
        }

        // 2. 外接耳机/蓝牙耳机：物理隔离无扬声器空气回声；不启用软件 AEC 以保留人声通透度与省电
        if (hasExternalOutput) {
            val useComm = isDuplex && !isZhuoyi && m != MODE_OFF && m != MODE_SOFTWARE
            val useHw = useComm && hwDeclared
            return AecPlan(
                useCommunicationRoute = useComm,
                enableHardwareAec = useHw,
                enableSoftwareAec = false,
                allowSpeakerBargeIn = true,
                reason = "外接耳机/蓝牙设备（无外放回声）",
            )
        }

        // 3. 免提外放（主扬声器直出，回声最强场景）
        return when (m) {
            MODE_OFF -> AecPlan(
                useCommunicationRoute = false,
                enableHardwareAec = false,
                enableSoftwareAec = false,
                allowSpeakerBargeIn = false,
                reason = "已关闭 AEC（媒体高音质+半双工防回声）",
            )

            MODE_SOFTWARE -> AecPlan(
                useCommunicationRoute = false,
                enableHardwareAec = false,
                enableSoftwareAec = true,
                allowSpeakerBargeIn = true,
                reason = "强制软件 AEC（媒体高音质外放+SpeexDSP）",
            )

            MODE_HARDWARE -> if (isZhuoyi) {
                AecPlan(
                    useCommunicationRoute = false,
                    enableHardwareAec = false,
                    enableSoftwareAec = false,
                    allowSpeakerBargeIn = false,
                    reason = "卓易通容器免提锁死通信路，无法启用硬件 AEC",
                )
            } else {
                AecPlan(
                    useCommunicationRoute = true,
                    enableHardwareAec = hwDeclared,
                    enableSoftwareAec = false,
                    allowSpeakerBargeIn = hwDeclared && !isLandscapeRobot,
                    reason = if (hwDeclared) "强制硬件通信 AEC" else "硬件 AEC 不可用（设备未声明）",
                )
            }

            else -> when {
                isZhuoyi -> AecPlan(
                    useCommunicationRoute = false,
                    enableHardwareAec = false,
                    enableSoftwareAec = true,
                    allowSpeakerBargeIn = true,
                    reason = "智能模式：卓易通免提绕过通道+软件 SpeexDSP AEC",
                )

                hwDeclared && !hwUnreliable && !isLandscapeRobot -> AecPlan(
                    useCommunicationRoute = true,
                    enableHardwareAec = true,
                    enableSoftwareAec = false,
                    allowSpeakerBargeIn = true,
                    reason = "智能模式：硬件通信 AEC",
                )

                else -> {
                    val why = when {
                        isLandscapeRobot -> "机器人硬件AEC无效"
                        hwUnreliable -> "硬件AEC实测失效"
                        else -> "设备无硬件AEC"
                    }
                    AecPlan(
                        useCommunicationRoute = false,
                        enableHardwareAec = false,
                        enableSoftwareAec = true,
                        // 横屏机器人（如 Visbot）单麦外放大、算力有限，默认走半双工防回声，
                        // 避免播报期持续录音把自身回复收录进去；手机/卓易通仍保持软件 AEC 双工打断
                        allowSpeakerBargeIn = !isLandscapeRobot,
                        reason = "智能模式：$why，已切媒体外放+软件 SpeexDSP AEC" +
                            if (isLandscapeRobot) "（半双工防回声）" else "",
                    )
                }
            }
        }
    }

    /** 便捷解析当前设备环境下的生效方案 */
    fun currentPlan(
        context: Context,
        speakerphone: Boolean,
        isDuplex: Boolean = false,
    ): AecPlan {
        val app = context.applicationContext
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val hasExt = am?.let { CallAudioRouter.hasExternalAudioOutput(it) } ?: false
        return resolvePlan(
            mode = configuredMode,
            isZhuoyi = DeviceProfile.isZhuoyiContainer(app),
            isLandscapeRobot = DeviceProfile.isLandscapeRobot,
            hasExternalOutput = hasExt,
            speakerphone = speakerphone,
            hwDeclared = isHardwareAecDeclared(),
            hwUnreliable = hwAecMarkedUnreliable,
            isDuplex = isDuplex,
        )
    }

    /**
     * 运行时反馈：本次在硬件 AEC 模式下发生了喇叭回声漏音（被 EchoGuard/TranscriptEcho 拦截）。
     * 仅在 `MODE_AUTO` 且使用硬件 AEC 时累计，连续 [LEAK_THRESHOLD] 次即判定该机硬件 AEC 不可靠并切换软件 AEC。
     */
    fun recordHardwareEchoLeak(usedHardwareAec: Boolean) {
        if (!usedHardwareAec || configuredMode != MODE_AUTO || hwAecMarkedUnreliable) return
        val leaks = ++consecutiveLeaks
        LogStore.log("aec", "硬件 AEC 期间发生回声漏音（连续 $leaks/$LEAK_THRESHOLD 次）")
        if (leaks >= LEAK_THRESHOLD) {
            markHardwareAecUnreliable(true)
        }
    }

    /** 运行时反馈：收到正常人类有效发言（非回声），清零连续漏音计数 */
    fun recordCleanHumanSpeech() {
        consecutiveLeaks = 0
    }

    /** 手动或自动设置硬件 AEC 可靠性标记，并持久化 */
    fun markHardwareAecUnreliable(unreliable: Boolean) {
        consecutiveLeaks = 0
        if (hwAecMarkedUnreliable == unreliable) return
        hwAecMarkedUnreliable = unreliable
        appContext?.let { app ->
            runCatching {
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_HW_UNRELIABLE, unreliable)
                    .apply()
            }
        }
        _policyRevision.value++
        LogStore.log(
            "aec",
            if (unreliable) "已自动标记本机硬件 AEC 实效不足，切换至 SpeexDSP 软件 AEC"
            else "已重置本机硬件 AEC 状态，重新允许自动探测硬件 AEC",
        )
    }

    // ───────────────────── 非全双工（TtsPlayer + ContinuousConversation）软件参考总线 ─────────────────────

    /** 注册一个正在运行且需要软件 AEC 的采集消费者 */
    fun registerTtsAecConsumer() {
        activeTtsConsumers.incrementAndGet()
    }

    /** 注销软件 AEC 采集消费者；当最后一个退出时复位状态释放资源 */
    fun unregisterTtsAecConsumer() {
        val left = activeTtsConsumers.decrementAndGet().coerceAtLeast(0)
        if (left == 0) {
            activeTtsConsumers.set(0)
            ttsSoftwareAec.reset()
            ttsHasReference = false
            ttsLastRefElapsedMs = 0L
        }
    }

    /** TtsPlayer 向 AudioTrack 写入 PCM 后调用，重采样至 16k 并送入软件 AEC 缓冲 */
    fun feedTtsAudioReference(
        pcmBytes: ByteArray,
        offset: Int,
        len: Int,
        sampleRate: Int,
        channels: Int,
        queuedTrackFrames: Long,
    ) {
        if (activeTtsConsumers.get() <= 0 || len <= 0) return
        val ref16 = downsampleTo16kShorts(pcmBytes, offset, len, sampleRate, channels)
        if (ref16.isEmpty()) return
        val queued16k = if (sampleRate > 0 && queuedTrackFrames > 0L) {
            ((queuedTrackFrames * 16_000L) / sampleRate).toInt().coerceAtLeast(0)
        } else 0
        val nowMs = SystemClock.elapsedRealtime()
        ttsSoftwareAec.feedReferenceShorts(ref16, ref16.size, queued16k, nowMs)
        ttsHasReference = true
        ttsLastRefElapsedMs = nowMs
    }

    /** 播报停止/打断时立刻清空参考与滤波器，防止新讲话被旧参考当成回声消掉 */
    fun resetTtsReference() {
        ttsHasReference = false
        ttsLastRefElapsedMs = 0L
        ttsSoftwareAec.reset()
    }

    fun hasActiveTtsReference(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        ttsHasReference && (nowElapsedMs - ttsLastRefElapsedMs) < REF_EXPIRY_MS

    /** 对经典通话/唤醒采集的 16k ShortArray 帧执行软件回声消除 */
    fun processTtsUpstream(frame16k: ShortArray, nowElapsedMs: Long = SystemClock.elapsedRealtime()): ShortArray {
        if (!hasActiveTtsReference(nowElapsedMs)) return frame16k
        return ttsSoftwareAec.processShorts(frame16k, nowElapsedMs)
    }

    fun ttsSoftwareAecStats(): String = ttsSoftwareAec.stats()

    /** 将常见采样率（48k / 44.1k / 24k / 16k 等）PCM16LE 字节块转为 16kHz 单声道 ShortArray */
    internal fun downsampleTo16kShorts(
        src: ByteArray,
        offset: Int,
        len: Int,
        sampleRate: Int,
        channels: Int,
    ): ShortArray {
        val ch = channels.coerceAtLeast(1)
        val frameBytes = 2 * ch
        val inFrames = minOf(len, src.size - offset) / frameBytes
        if (inFrames <= 0 || sampleRate <= 0) return ShortArray(0)

        // 先转单声道 ShortArray
        val mono = ShortArray(inFrames)
        for (f in 0 until inFrames) {
            val base = offset + f * frameBytes
            if (ch == 1) {
                mono[f] = ((src[base + 1].toInt() shl 8) or (src[base].toInt() and 0xFF)).toShort()
            } else {
                var sum = 0
                for (c in 0 until ch) {
                    val idx = base + c * 2
                    sum += ((src[idx + 1].toInt() shl 8) or (src[idx].toInt() and 0xFF)).toShort().toInt()
                }
                mono[f] = (sum / ch).coerceIn(-32768, 32767).toShort()
            }
        }

        if (sampleRate == 16_000) return mono
        if (sampleRate == 48_000) {
            val outN = inFrames / 3
            val out = ShortArray(outN)
            for (i in 0 until outN) {
                val base = i * 3
                out[i] = ((mono[base].toInt() + mono[base + 1].toInt() + mono[base + 2].toInt()) / 3).toShort()
            }
            return out
        }
        if (sampleRate == 24_000) {
            val outN = inFrames * 2 / 3
            val out = ShortArray(outN)
            for (n in 0 until outN) {
                val srcPos = n * 3
                val i0 = srcPos / 2
                val frac = srcPos % 2
                val s0 = mono[i0.coerceAtMost(mono.lastIndex)].toInt()
                val s1 = mono[(i0 + 1).coerceAtMost(mono.lastIndex)].toInt()
                out[n] = (if (frac == 0) s0 else (s0 + s1) / 2).toShort()
            }
            return out
        }

        // 通用线性重采样到 16kHz（覆盖 44.1k / 22.05k / 8k 等情况）
        val outN = ((inFrames.toLong() * 16_000L) / sampleRate).toInt().coerceAtLeast(0)
        if (outN <= 0) return ShortArray(0)
        val out = ShortArray(outN)
        val step = sampleRate.toDouble() / 16_000.0
        for (i in 0 until outN) {
            val pos = i * step
            val i0 = pos.toInt().coerceIn(0, mono.lastIndex)
            val i1 = (i0 + 1).coerceAtMost(mono.lastIndex)
            val frac = pos - i0
            val v = mono[i0] + (mono[i1] - mono[i0]) * frac
            out[i] = v.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** 诊断摘要字符串（供诊断报告与网页配置页展示） */
    fun diagnosticSummary(context: Context): String {
        val app = context.applicationContext
        val hw = isHardwareAecDeclared()
        val spx = isSpeexNativeReady()
        val zhuoyi = DeviceProfile.isZhuoyiContainer(app)
        val plan = currentPlan(app, speakerphone = true, isDuplex = false)
        return buildString {
            append("配置模式=").append(configuredMode)
            append(" | 硬件AEC声明=").append(if (hw) "支持" else "不支持")
            if (hw && hwAecMarkedUnreliable) append("(实测漏音已自动降级)")
            append(" | SpeexDSP原生=").append(if (spx) "就绪" else "回退Kotlin")
            if (zhuoyi) append(" | 容器=卓易通")
            append(" | 免提策略=").append(plan.reason)
        }
    }
}
