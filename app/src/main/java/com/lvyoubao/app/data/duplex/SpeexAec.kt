package com.lvyoubao.app.data.duplex

import com.lvyoubao.app.data.LogStore

/**
 * SpeexDSP（MDF 多延迟频域自适应滤波 + Preprocess 残余回声抑制）的原生桥接层。
 *
 * 与 [RnNoise] 同级：加载失败或运行在 JVM 单元测试环境时静默标记不可用，
 * 上层 [SoftwareAec] 自动回退到纯 Kotlin NLMS 实现，保证测试与低端环境不崩溃。
 */
internal object SpeexAec {

    const val DEFAULT_SAMPLE_RATE = 16_000
    const val DEFAULT_FRAME_SAMPLES = 320     // 20ms @16kHz
    const val DEFAULT_FILTER_SAMPLES = 2_400  // 150ms 回声尾长（覆盖手机/车机扬声器混响）

    @Volatile private var libReady = false
    @Volatile private var libFailed = false

    @Synchronized
    fun isAvailable(): Boolean {
        if (libReady) return true
        if (libFailed) return false
        return try {
            System.loadLibrary("speexdsp_jni")
            libReady = true
            LogStore.log("aec", "SpeexDSP 原生 AEC 引擎已加载（MDF + 残余回声抑制）")
            true
        } catch (t: Throwable) {
            libFailed = true
            LogStore.log("aec", "SpeexDSP 原生库未就绪（${t.javaClass.simpleName}），使用 Kotlin 回退实现")
            false
        }
    }

    class Session internal constructor(
        private var handle: Long,
        val frameSize: Int,
        val filterLength: Int,
        val sampleRate: Int,
    ) {
        @Volatile var active: Boolean = handle != 0L
            private set

        /**
         * 处理一块或多块 [frameSize] 整数倍采样（16kHz / 单声道）：
         * - [mic] 近端麦克风输入
         * - [ref] 延迟对齐后的远端播放参考
         * - [out] 输出抵消回声与残余抑制后的音频
         */
        @Synchronized
        fun process(
            mic: ShortArray,
            ref: ShortArray,
            out: ShortArray,
            sampleCount: Int = mic.size,
            enablePostFilter: Boolean = true,
        ): Boolean {
            if (!active || handle == 0L) return false
            if (sampleCount <= 0 || sampleCount > mic.size || sampleCount > ref.size || sampleCount > out.size) {
                return false
            }
            if (sampleCount % frameSize != 0) return false
            return runCatching {
                nativeProcess(handle, mic, ref, out, sampleCount, enablePostFilter) == 0
            }.getOrElse {
                close()
                false
            }
        }

        @Synchronized
        fun reset() {
            if (!active || handle == 0L) return
            runCatching { nativeReset(handle) }
        }

        @Synchronized
        fun close() {
            active = false
            val h = handle
            handle = 0L
            if (h != 0L) runCatching { nativeDestroy(h) }
        }
    }

    fun createSession(
        frameSize: Int = DEFAULT_FRAME_SAMPLES,
        filterLength: Int = DEFAULT_FILTER_SAMPLES,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
    ): Session? {
        if (!isAvailable()) return null
        val h = runCatching { nativeCreate(frameSize, filterLength, sampleRate) }.getOrDefault(0L)
        if (h == 0L) return null
        return Session(h, frameSize, filterLength, sampleRate)
    }

    private external fun nativeCreate(frameSize: Int, filterLength: Int, sampleRate: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(
        handle: Long,
        mic: ShortArray,
        ref: ShortArray,
        out: ShortArray,
        sampleCount: Int,
        enablePostFilter: Boolean,
    ): Int
}
