package com.lvyoubao.app.ui.common

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.lvyoubao.app.data.LogStore

/**
 * 端侧轻量 Silero VAD（0.61MB ONNX）人声概率校验器：
 * 只在切段结束准备送入云端 ASR 之前瞬间调用一次（约 10~20ms），不占用采集线程实时 CPU。
 * 用于配合能量统计彻底识别「风扇嗡嗡声 / 拍桌杂音 / 低音量无意义环境噪」，避免上传垃圾音频与引发 ASR「嗯嗯嗯」幻觉。
 * 原生库缺失或加载异常时返回 null，调用方无缝回退到纯能量双门限质检。
 */
object SileroVadGate {

    private const val ASSET_MODEL_PATH = "vad/silero_vad.onnx"
    private const val SAMPLE_RATE = 16_000
    const val WINDOW_SAMPLES = 512 // 32ms @ 16kHz

    private val lock = Any()

    @Volatile
    private var vad: Vad? = null

    @Volatile
    private var initFailed = false

    private fun getOrInit(context: Context): Vad? {
        vad?.let { return it }
        if (initFailed) return null
        return synchronized(lock) {
            vad?.let { return@synchronized it }
            if (initFailed) return@synchronized null
            val t0 = SystemClock.elapsedRealtime()
            val created = runCatching {
                val cfg = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = ASSET_MODEL_PATH,
                        threshold = 0.42f,
                        minSilenceDuration = 0.25f,
                        minSpeechDuration = 0.12f,
                        windowSize = WINDOW_SAMPLES,
                        maxSpeechDuration = 30f,
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false,
                )
                Vad(context.applicationContext.assets, cfg)
            }.getOrElse { e ->
                initFailed = true
                LogStore.log("conv", "Silero VAD 加载失败（将沿用能量+RNNoise判定）：${e.message}")
                null
            }
            if (created != null) {
                vad = created
                LogStore.log("conv", "Silero VAD 就绪（耗时 ${SystemClock.elapsedRealtime() - t0}ms）")
            }
            created
        }
    }

    /** 预加载 VAD 模型（可在进入通话或录音准备时异步触发） */
    fun warmUp(context: Context) {
        getOrInit(context)
    }

    /**
     * 对一段 16kHz PCM16 数据按 512 点（32ms）步长计算每窗人声概率 [0f..1f]。
     * 线程安全，调用完自动复位内部循环状态。若模型不可用返回 null。
     */
    fun computeWindowProbs(context: Context, pcm16: ShortArray): FloatArray? {
        if (pcm16.size < WINDOW_SAMPLES) return null
        val instance = getOrInit(context) ?: return null
        return synchronized(lock) {
            runCatching {
                instance.reset()
                val winCount = pcm16.size / WINDOW_SAMPLES
                val probs = FloatArray(winCount)
                val buf = FloatArray(WINDOW_SAMPLES)
                for (w in 0 until winCount) {
                    val base = w * WINDOW_SAMPLES
                    for (i in 0 until WINDOW_SAMPLES) {
                        buf[i] = pcm16[base + i] / 32768f
                    }
                    probs[w] = instance.compute(buf).coerceIn(0f, 1f)
                }
                instance.reset()
                probs
            }.getOrNull()
        }
    }
}
