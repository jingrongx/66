package com.lvyoubao.app.ui.common

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * 笔顺卡专用逐笔语音：把「撇」「横折钩」这类笔画名分别合成成很短的音频并缓存，
 * 卡里画到第几笔就播第几笔的名字——不用 TtsPlayer 整段念，整段念没法跟动画对齐。
 *
 * 首次用某个笔画名要联网合成（≤4.5 秒总超时，并行），之后读缓存瞬时出声；
 * 合成失败不阻塞动画，由卡片回退成整段朗读。
 */
object HanziVoice {

    private const val CACHE_DIR = "hanzi_tts_v2"
    private const val PREPARE_TIMEOUT_MS = 4_500L

    /** 旧版并行合成撞名留下的串音缓存，启动后第一次用时清掉 */
    @Volatile private var legacyCacheCleared = false

    private var session = 0
    private var player: MediaPlayer? = null
    private var playCont: CancellableContinuation<Boolean>? = null

    /** 新开一轮播放（会打断上一轮）；返回代次，播放时带上它防旧卡片串音 */
    fun newSession(): Int = synchronized(this) { ++session }

    /** 预合成一组文本；返回 文本 -> 音频文件（失败的条目不在 map 里） */
    suspend fun prepare(context: Context, texts: List<String>): Map<String, File> =
        withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
            coroutineScope {
                texts.distinct().map { text ->
                    async(Dispatchers.IO) { text to clip(context, text) }
                }.awaitAll().mapNotNull { (text, file) -> file?.let { text to it } }.toMap()
            }
        } ?: emptyMap()

    private suspend fun clip(context: Context, text: String): File? = withContext(Dispatchers.IO) {
        clearLegacyCache(context)
        val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        val file = File(dir, "hz_" + cacheKey(text) + ".mp3")
        if (file.length() > 0) return@withContext file
        val tmp = TtsPlayer.synthesizeOnly(text, dir) ?: return@withContext null
        runCatching {
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            file.takeIf { it.length() > 0 }
        }.getOrNull()
    }

    private fun clearLegacyCache(context: Context) {
        if (legacyCacheCleared) return
        legacyCacheCleared = true
        runCatching { File(context.cacheDir, "hanzi_tts").deleteRecursively() }
    }

    private fun cacheKey(text: String): String {
        var h = 0x811c9dc5.toInt()
        for (c in text) h = (h xor c.code) * 0x01000193
        return h.toUInt().toString(16) + "_" + text.length
    }

    /** 音频时长（毫秒）；读不到返回 0，调用方按固定节拍走 */
    suspend fun durationMs(file: File): Long = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 播放一个短音频，播完/失败返回；被新会话接管时直接返回 false */
    suspend fun play(token: Int, file: File): Boolean {
        if (token != synchronized(this) { session }) return false
        return withContext(Dispatchers.Main) {
            if (token != synchronized(this@HanziVoice) { session }) return@withContext false
            stopPlayer()
            val mp = MediaPlayer()
            player = mp
            try {
                suspendCancellableCoroutine<Boolean> { cont ->
                    playCont = cont
                    fun finish(ok: Boolean) {
                        if (playCont === cont) playCont = null
                        if (cont.isActive) cont.resume(ok)
                    }
                    try {
                        mp.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        )
                        mp.setDataSource(file.absolutePath)
                        mp.setOnCompletionListener { finish(true) }
                        mp.setOnErrorListener { _, _, _ -> finish(false); true }
                        mp.prepare()
                        mp.start()
                    } catch (_: Exception) {
                        finish(false)
                    }
                    cont.invokeOnCancellation {
                        if (playCont === cont) playCont = null
                        runCatching { mp.release() }
                    }
                }
            } finally {
                if (player === mp) player = null
                runCatching { mp.release() }
            }
        }
    }

    /** 卡片销毁时调用：只有当前代次还归它管才停，避免旧卡片把新卡片的语音掐掉 */
    fun release(token: Int) {
        val mine = synchronized(this) {
            if (token == session) {
                session++
                true
            } else false
        }
        if (mine) stopPlayer()
    }

    /** 外部（消息「朗读」走 TtsPlayer）开始念时，让路停掉逐笔语音 */
    fun stop() {
        synchronized(this) { session++ }
        stopPlayer()
    }

    private fun stopPlayer() {
        // 释放播放器的同时把挂起的 play() 唤醒返回 false，
        // 否则卡片的 coroutineScope 会一直等一个永远不来的完成回调，动画停在半截
        playCont?.let { cont ->
            playCont = null
            if (cont.isActive) cont.resume(false)
        }
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
    }
}
