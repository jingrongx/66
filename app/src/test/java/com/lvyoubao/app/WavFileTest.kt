package com.lvyoubao.app

import com.lvyoubao.app.ui.common.WavFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * v0.9.123 回归：流式 WAV 的"长度未知"头（RIFF/data 都是 0xFFFFFFFF）。
 *
 * DeepSeek TTS 真实返回就是这种头（2026-12-14 PC 直连抓包）：24kHz 单声道 16bit。
 * 旧解析按有符号读长度得 -1，判成解码失败退到 MediaPlayer，机器人上 Prepare failed，一句没播。
 */
class WavFileTest {

    private fun ByteArrayOutputStream.le32(v: Long) {
        write((v and 0xFF).toInt()); write(((v shr 8) and 0xFF).toInt())
        write(((v shr 16) and 0xFF).toInt()); write(((v shr 24) and 0xFF).toInt())
    }

    private fun ByteArrayOutputStream.le16(v: Int) {
        write(v and 0xFF); write((v shr 8) and 0xFF)
    }

    /** 按 DeepSeek 的块布局拼一个 WAV；两个长度字段由调用方指定 */
    private fun wav(riffSize: Long, dataSize: Long, bits: Int = 16, pcmBytes: Int = 100): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray()); out.le32(riffSize); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); out.le32(16); out.le16(1); out.le16(1)
        out.le32(24_000); out.le32(48_000); out.le16(2); out.le16(bits)
        out.write("data".toByteArray()); out.le32(dataSize)
        out.write(ByteArray(pcmBytes) { (it * 7).toByte() })
        return out.toByteArray()
    }

    private fun le32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or ((b[i + 1].toLong() and 0xFF) shl 8) or
            ((b[i + 2].toLong() and 0xFF) shl 16) or ((b[i + 3].toLong() and 0xFF) shl 24)

    @Test
    fun unknownSizesAreReadAsToEndOfFile() {
        val b = wav(riffSize = 0xFFFFFFFFL, dataSize = 0xFFFFFFFFL)
        assertTrue(WavFile.isWav(b))
        val pcm = WavFile.parsePcm16(b)!!
        assertEquals(44, pcm.dataOffset)      // RIFF 12 + fmt 8+16 + data 头 8
        assertEquals(100, pcm.dataSize)
        assertEquals(24_000, pcm.sampleRate)
        assertEquals(1, pcm.channels)
    }

    @Test
    fun fixupWritesRealSizesAndKeepsAudioBytes() {
        val b = wav(riffSize = 0xFFFFFFFFL, dataSize = 0xFFFFFFFFL, pcmBytes = 1000)
        val fixed = WavFile.fixupSizes(b)
        assertEquals(b.size - 8L, le32(fixed, 4))
        assertEquals(1000L, le32(fixed, 40))
        assertArrayEquals(b.copyOfRange(44, b.size), fixed.copyOfRange(44, fixed.size))
        // 原数组没被动过
        assertEquals(0xFFFFFFFFL, le32(b, 4))
        // 已经是对的就不复制
        assertSame(fixed, WavFile.fixupSizes(fixed))
    }

    @Test
    fun wellFormedWavIsUntouched() {
        val b = wav(riffSize = 36L + 100, dataSize = 100)
        assertSame(b, WavFile.fixupSizes(b))
        assertEquals(100, WavFile.parsePcm16(b)!!.dataSize)
    }

    @Test
    fun oversizedDataLengthIsClampedToEof() {
        val b = wav(riffSize = 0xFFFFFFFFL, dataSize = 5_000, pcmBytes = 60)
        assertEquals(60, WavFile.parsePcm16(b)!!.dataSize)
        assertEquals(60L, le32(WavFile.fixupSizes(b), 40))
    }

    @Test
    fun unsupportedInputsAreRejectedNotMisread() {
        assertFalse(WavFile.isWav("not audio at all".toByteArray()))
        assertFalse(WavFile.isWav(ByteArray(8)))
        assertNull(WavFile.parsePcm16("""{"code":0}""".toByteArray()))
        // 8-bit 不是这条链支持的格式
        assertNull(WavFile.parsePcm16(wav(0xFFFFFFFFL, 0xFFFFFFFFL, bits = 8)))
        // 只有头没有数据
        assertNull(WavFile.parsePcm16(wav(0xFFFFFFFFL, 0xFFFFFFFFL, pcmBytes = 0)))
    }
}
