package com.lvyoubao.app.data.duplex

import kotlin.math.max
import kotlin.math.sqrt

/**
 * 端侧软件回声消除（AEC）：
 * - 真机首选 **SpeexDSP 1.2.1**（NDK C 库 `speexdsp_jni`）：150ms（2400 taps @16k）多延迟分块频域
 *   自适应滤波（MDF）+ 双路径防双讲发散 + 非线性残余回声抑制（Preprocess）；
 * - 若原生库未就绪或运行在 JVM 单元测试环境，无缝退回纯 Kotlin NLMS 实现。
 *
 * 相比旧版的三大核心修正：
 * 1. **参考时间方向修正**：严格按时间正序提取 `[refWrite - delay - n + s]` 与 `mic[s]` 对齐，修复旧版时间轴倒置导致真实人声消不掉的问题；
 * 2. **播放头进度追踪**：结合 `AudioTrack` 实际排队未播样本数 `queuedSamples` 与按流逝时间的自然推进，不再硬等 1.2 秒才启动、也不因 `AudioTrack` 缓冲较长而失锁；
 * 3. **延迟锁定防抖**：在 Speex 150ms 因果滤波器覆盖范围内（±20ms 内）保持对齐锚点不动，避免滤波器反复重置丢失已收敛的房间脉冲响应。
 */
internal class SoftwareAec(
    private val sampleRate: Int = 16000,
    private val filterLen: Int = 512,           // Kotlin NLMS 兜底抽头（32ms @16k）
    private val maxDelayMs: Int = 1500,         // 无播放头提示时的最大全窗搜索延迟
    private val stepSize: Float = 0.45f,
    private val useNative: Boolean = true,
) {
    companion object {
        private const val FRAME_MS = 20
        private const val RING_SECONDS = 4
        private const val DT_SPEECH_FACTOR = 1.6f
        private const val DT_HANG_MS = 400
        private const val SPEEX_CAUSAL_LEAD_SAMPLES = 256  // 16ms 因果余量，让直达声和混响都落进 150ms MDF 窗口
        private const val NLMS_CAUSAL_LEAD_SAMPLES = 32    // 2ms 因果余量
        private const val DELAY_SWITCH_THRESHOLD = 320     // 超过 20ms 才触发 Speex 重对齐
    }

    private val frameSamples = sampleRate * FRAME_MS / 1000 // 320 @16k
    private val maxDelaySamples = sampleRate * maxDelayMs / 1000
    private val ringCapacity = sampleRate * RING_SECONDS + filterLen + frameSamples * 4
    private val refBuffer = ShortArray(ringCapacity)
    private var refWrite = 0
    private var refCount = 0

    // 播放排队状态追踪：AudioTrack 里还积压着多少样本没出喇叭
    private var lastQueuedSamples = 0
    private var lastFeedMs = 0L
    private var hasQueueHint = false

    // 原生 SpeexDSP 会话（150ms MDF + 残余抑制）
    private var speexSession: SpeexAec.Session? = null
    private var speexInitTried = false

    // Kotlin NLMS 兜底状态
    private val weights = FloatArray(filterLen)
    private val xVec = FloatArray(filterLen)
    private var doubleTalkUntilMs = 0L

    // 延迟对齐状态
    private var delaySamples = 0
    private var delayConfident = false
    private var lastAlignCheckMs = 0L
    private var lastFullScanMs = 0L
    private var pendingShiftDelay = -1
    private var pendingShiftHits = 0
    private var lastScore = 0f
    private var nativeFrames = 0L

    private fun maskedIndex(i: Int): Int {
        var v = i % ringCapacity
        if (v < 0) v += ringCapacity
        return v
    }

    private fun ensureSpeex(): SpeexAec.Session? {
        if (!useNative) return null
        speexSession?.let { if (it.active) return it }
        if (speexInitTried) return null
        speexInitTried = true
        speexSession = SpeexAec.createSession(
            frameSize = frameSamples,
            filterLength = SpeexAec.DEFAULT_FILTER_SAMPLES,
            sampleRate = sampleRate,
        )
        return speexSession
    }

    /**
     * 喂入下行参考音频（16kHz mono PCM16LE）。
     * @param queuedSamples 本次写入后播放端缓冲中仍待播出的估算样本数（16k 域）；0 表示不提供队列提示，由互相关全窗搜索。
     */
    @Synchronized
    fun feedReference(pcm16: ByteArray, queuedSamples: Int = 0, nowMs: Long = System.currentTimeMillis()) {
        var i = 0
        while (i + 1 < pcm16.size) {
            val v = ((pcm16[i + 1].toInt() shl 8) or (pcm16[i].toInt() and 0xFF)).toShort()
            refBuffer[maskedIndex(refWrite)] = v
            refWrite++
            if (refCount < ringCapacity) refCount++
            i += 2
        }
        if (queuedSamples > 0) {
            lastQueuedSamples = queuedSamples.coerceAtMost(ringCapacity - frameSamples * 4)
            lastFeedMs = nowMs
            hasQueueHint = true
        }
    }

    /** 喂入 16kHz ShortArray 参考音频（免字节转换，供 TtsPlayer 共用音轨使用） */
    @Synchronized
    fun feedReferenceShorts(pcm16: ShortArray, count: Int = pcm16.size, queuedSamples: Int = 0, nowMs: Long = System.currentTimeMillis()) {
        val n = count.coerceIn(0, pcm16.size)
        for (i in 0 until n) {
            refBuffer[maskedIndex(refWrite)] = pcm16[i]
            refWrite++
            if (refCount < ringCapacity) refCount++
        }
        if (queuedSamples > 0) {
            lastQueuedSamples = queuedSamples.coerceAtMost(ringCapacity - frameSamples * 4)
            lastFeedMs = nowMs
            hasQueueHint = true
        }
    }

    /**
     * 处理上行麦克风帧（16kHz mono PCM16LE ByteArray）。
     */
    @Synchronized
    fun process(mic16: ByteArray, nowMs: Long, forcePassthrough: Boolean = false): ByteArray {
        if (forcePassthrough || mic16.size < 2) return mic16
        val n = mic16.size / 2
        val micShorts = ShortArray(n)
        var i = 0
        var p = 0
        while (i + 1 < mic16.size) {
            micShorts[p++] = ((mic16[i + 1].toInt() shl 8) or (mic16[i].toInt() and 0xFF)).toShort()
            i += 2
        }
        val outShorts = processShortsInternal(micShorts, nowMs, forcePassthrough)
        if (outShorts === micShorts) return mic16
        val out = ByteArray(n * 2)
        for (s in 0 until n) {
            val v = outShorts[s].toInt()
            out[s * 2] = (v and 0xFF).toByte()
            out[s * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * 直接处理 16kHz ShortArray 帧（长度应为 320 的整数倍，如 320 或 1280）。
     */
    @Synchronized
    fun processShorts(mic: ShortArray, nowMs: Long, forcePassthrough: Boolean = false): ShortArray =
        processShortsInternal(mic, nowMs, forcePassthrough)

    private fun processShortsInternal(mic: ShortArray, nowMs: Long, forcePassthrough: Boolean): ShortArray {
        val n = mic.size
        if (forcePassthrough || n <= 0 || refCount < n) return mic

        val native = ensureSpeex()
        val effectiveQueued = estimateEffectiveQueued(nowMs)
        val availMaxDelay = minOf(
            ringCapacity - n - (if (native == null) filterLen else 0),
            maxOf(0, refCount - n),
        )
        if (availMaxDelay < 0) return mic

        val checkIntervalMs = if (!delayConfident) 0L else 400L
        if (!delayConfident || nowMs - lastAlignCheckMs >= checkIntervalMs) {
            lastAlignCheckMs = nowMs
            updateDelayAlignment(mic, n, effectiveQueued, availMaxDelay, native != null, nowMs)
        }

        val activeDelay = delaySamples.coerceIn(0, availMaxDelay)

        if (native != null && n % native.frameSize == 0) {
            val refSlice = ShortArray(n)
            val startPos = refWrite - n - activeDelay
            for (s in 0 until n) {
                refSlice[s] = refBuffer[maskedIndex(startPos + s)]
            }
            val out = ShortArray(n)
            if (native.process(mic, refSlice, out, n, enablePostFilter = true)) {
                nativeFrames++
                return out
            }
        }

        // 兜底：纯 Kotlin NLMS（严格按时间正序采样 + 参考帧对齐）
        return processNlmsFallback(mic, n, activeDelay, nowMs)
    }

    private fun estimateEffectiveQueued(nowMs: Long): Int {
        if (!hasQueueHint || lastQueuedSamples <= 0) return 0
        val elapsedMs = (nowMs - lastFeedMs).coerceAtLeast(0L)
        val consumed = ((elapsedMs * sampleRate) / 1000L).toInt()
        return (lastQueuedSamples - consumed).coerceAtLeast(0)
    }

    private fun updateDelayAlignment(
        mic: ShortArray,
        n: Int,
        effectiveQueued: Int,
        availMaxDelay: Int,
        isNative: Boolean,
        nowMs: Long,
    ) {
        val lead = if (isNative) SPEEX_CAUSAL_LEAD_SAMPLES else NLMS_CAUSAL_LEAD_SAMPLES
        val minBound: Int
        val maxBound: Int
        if (hasQueueHint && effectiveQueued > 0) {
            // 播放端给出了硬件队列深度：围绕该锚点在 [-60ms .. +280ms] 窄窗精搜
            minBound = (effectiveQueued - (sampleRate * 60 / 1000)).coerceIn(0, availMaxDelay)
            maxBound = (effectiveQueued + (sampleRate * 280 / 1000)).coerceIn(minBound, availMaxDelay)
        } else {
            minBound = 0
            maxBound = minOf(maxDelaySamples, availMaxDelay)
        }

        var (bestDelay, bestScore) = searchBestDelay(mic, n, minBound, maxBound)

        // 若窄窗几乎无相关度且允许全窗回退搜，补充全窗扫描防止播放头计数偶发跳变
        if (bestScore < 0.22f && hasQueueHint && nowMs - lastFullScanMs >= 1_500L) {
            lastFullScanMs = nowMs
            val fullMax = minOf(maxDelaySamples + lastQueuedSamples, availMaxDelay)
            val (fullDelay, fullScore) = searchBestDelay(mic, n, 0, fullMax)
            if (fullScore > bestScore) {
                bestDelay = fullDelay
                bestScore = fullScore
            }
        }

        lastScore = bestScore
        if (bestScore <= 0.25f) {
            // 相关性低（静音或强近端人声主导）：保持当前延迟不变，不乱跳
            pendingShiftHits = 0
            return
        }

        val target = (bestDelay - lead).coerceIn(0, availMaxDelay)
        if (!delayConfident) {
            delaySamples = target
            delayConfident = true
            pendingShiftHits = 0
            return
        }

        val diff = kotlin.math.abs(target - delaySamples)
        if (!isNative || diff >= DELAY_SWITCH_THRESHOLD) {
            if (isNative) {
                if (pendingShiftDelay >= 0 && kotlin.math.abs(target - pendingShiftDelay) < DELAY_SWITCH_THRESHOLD) {
                    pendingShiftHits++
                } else {
                    pendingShiftDelay = target
                    pendingShiftHits = 1
                }
                if (pendingShiftHits >= 2) {
                    delaySamples = target
                    pendingShiftHits = 0
                    pendingShiftDelay = -1
                    speexSession?.reset()
                }
            } else {
                delaySamples = target
            }
        } else {
            pendingShiftHits = 0
        }
    }

    private fun searchBestDelay(mic: ShortArray, n: Int, fromDelay: Int, toDelay: Int): Pair<Int, Float> {
        if (toDelay < fromDelay) return fromDelay to 0f
        val step = 32 // 2ms @16kHz
        val micLen = minOf(n, frameSamples)
        var bestDelay = fromDelay
        var bestScore = -1f
        var d = fromDelay
        while (d <= toDelay) {
            var corr = 0f
            var refPower = 0f
            var micPower = 0f
            val basePos = refWrite - n - d
            var s = 0
            while (s < micLen) {
                val ref = refBuffer[maskedIndex(basePos + s)].toFloat()
                val m = mic[s].toFloat()
                corr += ref * m
                refPower += ref * ref
                micPower += m * m
                s += 4
            }
            val denom = sqrt(refPower * micPower) + 1e-3f
            val score = corr / denom
            if (score > bestScore) {
                bestScore = score
                bestDelay = d
            }
            d += step
        }
        return bestDelay to bestScore
    }

    private fun processNlmsFallback(mic: ShortArray, n: Int, activeDelay: Int, nowMs: Long): ShortArray {
        val inputRms = rms(mic, 0, n)
        val startPos = refWrite - n - activeDelay
        val refRms = referenceRms(startPos, n)
        val doubleTalk = refRms > 0.002f && inputRms > refRms * DT_SPEECH_FACTOR
        if (doubleTalk) doubleTalkUntilMs = nowMs + DT_HANG_MS
        val freezeUpdate = nowMs < doubleTalkUntilMs

        val out = ShortArray(n)
        for (s in 0 until n) {
            val samplePos = startPos + s
            for (k in 0 until filterLen) {
                xVec[k] = refBuffer[maskedIndex(samplePos - k)].toFloat() / 32768f
            }
            val dNorm = mic[s].toFloat() / 32768f
            var y = 0f
            for (j in 0 until filterLen) {
                y += weights[j] * xVec[j]
            }
            val e = dNorm - y
            if (!freezeUpdate) {
                var power = 0f
                for (j in 0 until filterLen) {
                    power += xVec[j] * xVec[j]
                }
                val mu = stepSize / (power + 1e-4f)
                for (j in 0 until filterLen) {
                    weights[j] += mu * e * xVec[j]
                }
            }
            out[s] = (e * 32768f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun referenceRms(startPos: Int, n: Int): Float {
        var sum = 0f
        for (s in 0 until n) {
            val v = refBuffer[maskedIndex(startPos + s)].toFloat() / 32768f
            sum += v * v
        }
        return sqrt(sum / max(1, n))
    }

    private fun rms(buf: ShortArray, from: Int, len: Int): Float {
        var sum = 0f
        for (i in from until from + len) {
            val v = buf[i].toFloat() / 32768f
            sum += v * v
        }
        return sqrt(sum / max(1, len))
    }

    @Synchronized
    fun reset() {
        refWrite = 0
        refCount = 0
        lastQueuedSamples = 0
        lastFeedMs = 0L
        hasQueueHint = false
        delaySamples = 0
        delayConfident = false
        lastAlignCheckMs = 0L
        lastFullScanMs = 0L
        pendingShiftDelay = -1
        pendingShiftHits = 0
        lastScore = 0f
        doubleTalkUntilMs = 0L
        java.util.Arrays.fill(weights, 0f)
        speexSession?.reset()
    }

    @Synchronized
    fun close() {
        reset()
        speexSession?.close()
        speexSession = null
    }

    @Synchronized
    fun stats(): String {
        val engine = if (speexSession?.active == true) "SpeexDSP(150ms)" else "KotlinNLMS"
        return "AEC[$engine delay=${delaySamples * 1000 / sampleRate}ms queued=${lastQueuedSamples * 1000 / sampleRate}ms corr=${"%.2f".format(lastScore)} frames=$nativeFrames]"
    }
}
