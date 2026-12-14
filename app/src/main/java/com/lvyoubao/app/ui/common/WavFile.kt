package com.lvyoubao.app.ui.common

/**
 * PCM WAV（RIFF）头的读写。纯函数，不碰 Android API（解码链和单测共用）。
 *
 * 为什么需要它：PCM 本来不需要解码器，但服务端边生成边吐的 WAV 常把 RIFF 和 data 两个长度
 * 写成 0xFFFFFFFF（"未知，读到文件尾"）。这个值按有符号读是 -1——v0.9.122 的 wav 解码
 * 因此判定失败退到 MediaPlayer，而这台 MTK/Android 8.1 的 MediaPlayer 对它同样
 * Prepare failed，最后一句都没播出来。这里长度一律按无符号读，越界的按"到文件尾"截断。
 */
object WavFile {

    /** 长度字段的"未知"约定值 */
    private const val UNKNOWN_SIZE = 0xFFFFFFFFL

    class Pcm16(val dataOffset: Int, val dataSize: Int, val sampleRate: Int, val channels: Int)

    /** 是不是 RIFF/WAVE 文件 */
    fun isWav(b: ByteArray): Boolean = b.size >= 12 && ascii(b, 0) == "RIFF" && ascii(b, 8) == "WAVE"

    /**
     * 读 fmt / data 两个块。只支持 16-bit PCM；不是 WAV、结构不完整、或不是 16-bit 都返回 null
     * （调用方换别的播放方式）。data 长度声明为未知或超出文件时，按"到文件尾"算。
     */
    fun parsePcm16(b: ByteArray): Pcm16? {
        if (!isWav(b)) return null
        var pos = 12
        var rate = 0
        var channels = 0
        var bits = 0
        while (pos + 8 <= b.size) {
            val id = ascii(b, pos)
            val size = le32(b, pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> if (body + 16 <= b.size) {
                    channels = le16(b, body + 2)
                    rate = le32(b, body + 4).toInt()
                    bits = le16(b, body + 14)
                }
                "data" -> {
                    val available = (b.size - body).toLong()
                    if (available <= 0 || rate <= 0 || channels <= 0 || bits != 16) return null
                    return Pcm16(body, minOf(size, available).toInt(), rate, channels)
                }
            }
            val next = body + size + (size and 1L) // 块按偶数对齐
            if (next <= pos || next > b.size) return null
            pos = next.toInt()
        }
        return null
    }

    /**
     * 把 RIFF / data 的长度补成真实字节数，返回补好的字节数组；本来就对就原样返回。
     * 合成结果落盘前调一次，自家解码器和系统 MediaPlayer 就都不用再猜"未知长度"。
     */
    fun fixupSizes(b: ByteArray): ByteArray {
        if (!isWav(b)) return b
        var out = b
        val actual = (b.size - 8).toLong()
        val riffSize = le32(b, 4)
        if (riffSize == UNKNOWN_SIZE || riffSize > actual) {
            out = b.copyOf()
            putLe32(out, 4, actual)
        }
        var pos = 12
        while (pos + 8 <= out.size) {
            val size = le32(out, pos + 4)
            val body = pos + 8
            val available = (out.size - body).toLong()
            if (ascii(out, pos) == "data" && (size == UNKNOWN_SIZE || size > available)) {
                if (out === b) out = b.copyOf()
                putLe32(out, pos + 4, available)
            }
            val next = body + size + (size and 1L)
            if (next <= pos || next > out.size) break
            pos = next.toInt()
        }
        return out
    }

    private fun ascii(b: ByteArray, i: Int): String = String(b, i, 4, Charsets.US_ASCII)

    private fun le16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or
            ((b[i + 1].toLong() and 0xFF) shl 8) or
            ((b[i + 2].toLong() and 0xFF) shl 16) or
            ((b[i + 3].toLong() and 0xFF) shl 24)

    private fun putLe32(b: ByteArray, i: Int, v: Long) {
        b[i] = (v and 0xFF).toByte()
        b[i + 1] = ((v shr 8) and 0xFF).toByte()
        b[i + 2] = ((v shr 16) and 0xFF).toByte()
        b[i + 3] = ((v shr 24) and 0xFF).toByte()
    }
}
