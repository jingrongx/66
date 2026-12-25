package com.lvyoubao.app.data.speaker

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.ui.common.AudioSegmentFilter
import com.lvyoubao.app.ui.common.ContinuousConversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * 端侧离线声纹识别引擎（Alibaba 3D-Speaker CAM++ 中文 16k 模型 + sherpa-onnx 原生推理）。
 * 1. 模型按需下载到应用私有目录 `filesDir/speaker_id/3dspeaker_campplus_zh.onnx`（约 27MB）；
 * 2. 提取特征前自动裁剪低于 -42dBFS 的静默帧，只用纯净发声段计算 192 维 embedding，大幅提高准确度；
 * 3. 与云端 ASR 并发运行在后台：识别每次约 30~70ms，零额外感知延迟；
 * 4. 暂存最近一次有效语音的 16kHz embedding，支持说话人用一句「记住我的声音，我是爸爸」当场免重录建档。
 */
class SpeakerRecognizer(
    context: Context,
    val store: VoiceprintStore,
) {
    sealed class EngineState {
        data object NotDownloaded : EngineState()
        data class Downloading(
            val progress: Float,
            val downloadedMb: Float,
            val totalMb: Float,
        ) : EngineState()
        data object Ready : EngineState()
        data class Error(val reason: String) : EngineState()
    }

    data class RecentVoiceCapture(
        val embedding: FloatArray,
        val activeSpeechMs: Int,
        val capturedAtMs: Long,
    )

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MODEL_DIR = "speaker_id"
        private const val MODEL_FILE = "3dspeaker_campplus_zh.onnx"
        private const val MIN_MODEL_BYTES = 25_000_000L
        private const val MIN_IDENTIFY_SPEECH_MS = 450
        private const val MIN_ENROLL_SPEECH_MS = 1_100
        private const val ACTIVE_VOICE_DB = -45f

        private const val MODEL_ORIGIN_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"

        private val DOWNLOAD_CANDIDATES = listOf(
            "https://hf-mirror.com/csukuangfj/speaker-embedding-models/resolve/main/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
            "https://gh-proxy.com/$MODEL_ORIGIN_URL",
            "https://ghproxy.net/$MODEL_ORIGIN_URL",
            "https://ghfast.top/$MODEL_ORIGIN_URL",
            MODEL_ORIGIN_URL,
        )

        /** 保留超过阈值的活跃发声样本（按 20ms=320 帧剔除纯静音，最多截取前 8 秒） */
        internal fun extractActiveSpeechFloats(
            samples: FloatArray,
            sampleRate: Int = SAMPLE_RATE,
            minFrameDb: Float = ACTIVE_VOICE_DB,
        ): Pair<FloatArray, Int> {
            val frameSize = (sampleRate / 50).coerceAtLeast(160) // 20ms
            val maxSamples = sampleRate * 8
            val out = FloatArray(minOf(samples.size, maxSamples))
            var written = 0
            var activeFrames = 0
            var pos = 0
            while (pos + frameSize <= samples.size && written + frameSize <= out.size) {
                var sumSq = 0.0
                for (i in pos until pos + frameSize) {
                    val v = samples[i].toDouble()
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / frameSize)
                val db = (20.0 * kotlin.math.log10(rms + 1e-6)).toFloat()
                if (db >= minFrameDb) {
                    System.arraycopy(samples, pos, out, written, frameSize)
                    written += frameSize
                    activeFrames++
                }
                pos += frameSize
            }
            return out.copyOf(written) to (activeFrames * 20)
        }
    }

    private val appContext = context.applicationContext
    private val modelDir = File(appContext.filesDir, MODEL_DIR)
    private val modelFile = File(modelDir, MODEL_FILE)
    private val initLock = Any()

    @Volatile
    private var extractor: SpeakerEmbeddingExtractor? = null

    @Volatile
    private var recentCapture: RecentVoiceCapture? = null

    private val _engineState = MutableStateFlow(
        if (isModelFileValid()) EngineState.Ready else EngineState.NotDownloaded,
    )
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun isModelFileValid(): Boolean = modelFile.exists() && modelFile.length() >= MIN_MODEL_BYTES

    /** 按需加载端侧提取器；失败时置 Error 并返回 null */
    private fun ensureExtractor(): SpeakerEmbeddingExtractor? {
        extractor?.let { return it }
        if (!isModelFileValid()) {
            _engineState.value = EngineState.NotDownloaded
            return null
        }
        return synchronized(initLock) {
            extractor?.let { return@synchronized it }
            val t0 = SystemClock.elapsedRealtime()
            val built = runCatching {
                val cfg = SpeakerEmbeddingExtractorConfig(
                    model = modelFile.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                )
                SpeakerEmbeddingExtractor(null, cfg).also { check(it.dim() > 0) { "无效声纹维度" } }
            }.getOrElse { e ->
                LogStore.log("speaker", "声纹引擎加载失败：${e.message}")
                _engineState.value = EngineState.Error("模型损坏或设备架构不兼容：${e.message}")
                null
            }
            if (built != null) {
                extractor = built
                _engineState.value = EngineState.Ready
                LogStore.log("speaker", "端侧声纹引擎就绪（dim=${built.dim()}，耗时 ${SystemClock.elapsedRealtime() - t0}ms）")
            }
            built
        }
    }

    /** 预热声纹模型（进入对话/开启功能后异步加载，耗时约 150ms） */
    fun warmUpAsync() {
        if (!isModelFileValid() || extractor != null) return
        thread(isDaemon = true, name = "speaker-warm") {
            ensureExtractor()
        }
    }

    /**
     * 下载并校验约 27MB 的中文 CAM++ 声纹 ONNX 模型，支持国内多加速节点自动轮询。
     */
    suspend fun downloadModel(): Boolean = withContext(Dispatchers.IO) {
        if (isModelFileValid() && ensureExtractor() != null) {
            _engineState.value = EngineState.Ready
            return@withContext true
        }
        if (_engineState.value is EngineState.Downloading) return@withContext false

        modelDir.mkdirs()
        val tmpFile = File(modelDir, "$MODEL_FILE.part")
        var lastError = "无法连接到模型下载节点"

        for (url in DOWNLOAD_CANDIDATES) {
            try {
                _engineState.value = EngineState.Downloading(0f, 0f, 27.0f)
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Lvyoubao-App/1.0")
                    .build()
                downloadClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code}"
                        return@use
                    }
                    val body = resp.body ?: run {
                        lastError = "空响应"
                        return@use
                    }
                    val total = body.contentLength().coerceAtLeast(28_281_139L)
                    val totalMb = total / 1024f / 1024f
                    var downloaded = 0L
                    var lastEmitAt = 0L
                    tmpFile.delete()
                    FileOutputStream(tmpFile).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                out.write(buf, 0, read)
                                downloaded += read
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastEmitAt >= 120L) {
                                    lastEmitAt = now
                                    val p = (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 0.99f)
                                    _engineState.value = EngineState.Downloading(p, downloaded / 1024f / 1024f, totalMb)
                                }
                            }
                        }
                    }
                    if (tmpFile.length() >= MIN_MODEL_BYTES) {
                        modelFile.delete()
                        if (tmpFile.renameTo(modelFile) && ensureExtractor() != null) {
                            LogStore.log("speaker", "离线声纹模型下载完成（${modelFile.length() / 1024 / 1024}MB）")
                            _engineState.value = EngineState.Ready
                            return@withContext true
                        }
                        lastError = "模型校验失败"
                    } else {
                        lastError = "下载不完整（${tmpFile.length()}B）"
                    }
                }
            } catch (ce: CancellationException) {
                tmpFile.delete()
                throw ce
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
                LogStore.log("speaker", "声纹下载线路失败 $url：$lastError")
            } finally {
                tmpFile.delete()
            }
        }
        _engineState.value = EngineState.Error("模型下载失败：$lastError")
        false
    }

    /** 删除已下载的模型文件，释放约 27MB 存储 */
    fun removeModelFile() {
        synchronized(initLock) {
            runCatching { extractor?.release() }
            extractor = null
            modelFile.delete()
            _engineState.value = EngineState.NotDownloaded
        }
    }

    /**
     * 对内存 16kHz 小端 PCM16 字节数组提取声纹并识别（供全双工通话实时帧流直接复用，无需写盘）。
     */
    suspend fun processPcm16kBytes(
        pcm16kLe: ByteArray,
        enabled: Boolean,
    ): VoiceprintMatcher.MatchOutcome? = withContext(Dispatchers.Default) {
        if (!enabled || pcm16kLe.size < 320) return@withContext null
        val sampleCount = pcm16kLe.size / 2
        val floats = FloatArray(sampleCount) { i ->
            val lo = pcm16kLe[i * 2].toInt() and 0xFF
            val hi = pcm16kLe[i * 2 + 1].toInt()
            ((hi shl 8) or lo).toShort() / 32768f
        }
        processFloatSamples(floats)
    }

    /**
     * 对磁盘音频文件（.wav 或 .m4a）提取声纹向量并匹配当前说话人，同时缓存本轮向量供口头快速建档。
     */
    suspend fun processAudioFileForIdentity(
        file: File,
        enabled: Boolean,
    ): VoiceprintMatcher.MatchOutcome? = withContext(Dispatchers.Default) {
        if (!enabled) return@withContext null
        if (!isModelFileValid()) {
            LogStore.log("speaker", "已开启声纹识别，但离线声纹模型尚未下载，跳过识别")
            return@withContext null
        }
        val samples = decodeFileTo16kFloats(file) ?: return@withContext null
        processFloatSamples(samples)
    }

    /** 对内存 16kHz 采样点直接提取声纹与识别 */
    fun processFloatSamples(samples16k: FloatArray): VoiceprintMatcher.MatchOutcome? {
        val ext = ensureExtractor() ?: return null
        val (active, activeMs) = extractActiveSpeechFloats(samples16k, SAMPLE_RATE)
        if (activeMs < MIN_IDENTIFY_SPEECH_MS) {
            LogStore.log("speaker", "有效发声 ${activeMs}ms 过短（<${MIN_IDENTIFY_SPEECH_MS}ms），跳过本轮切人判定")
            return null
        }
        val emb = computeEmbeddingLocked(ext, active) ?: return null
        recentCapture = RecentVoiceCapture(emb, activeMs, System.currentTimeMillis())

        if (store.profiles.value.isEmpty()) {
            LogStore.log("speaker", "已缓存最近语音声纹（active=${activeMs}ms），但尚未录入任何成员声纹档案")
            return null
        }
        val t0 = SystemClock.elapsedRealtime()
        val outcome = store.identifyAndApply(emb)
        val cost = SystemClock.elapsedRealtime() - t0
        when (outcome) {
            is VoiceprintMatcher.MatchOutcome.Identified ->
                LogStore.log("speaker", "声纹识别命中：${outcome.profile.name} (${"%.0f".format(outcome.score * 100)}%, gap=${"%.2f".format(outcome.margin)}, active=${activeMs}ms, match=${cost}ms)")
            is VoiceprintMatcher.MatchOutcome.Ambiguous ->
                LogStore.log("speaker", "声纹识别存疑：${outcome.topName}(${"%.0f".format(outcome.topScore * 100)}%) vs ${outcome.secondName}(${"%.0f".format(outcome.secondScore * 100)}%)")
            is VoiceprintMatcher.MatchOutcome.Unknown ->
                LogStore.log("speaker", "未匹配已注册成员（最高 ${outcome.bestCandidateName ?: "-"}=${"%.0f".format(outcome.bestScore * 100)}%, active=${activeMs}ms）")
        }
        return outcome
    }

    /**
     * 用刚缓存的上一句语音直接给某位成员口头建档（如「记住我的声音，我是爸爸」）。
     * 仅使用真实音频抽取到的 L2 声纹向量，声音太短或模型未就绪会直白返回失败提示。
     */
    suspend fun enrollFromRecentUtterance(
        name: String,
        markAsOwner: Boolean = false,
    ): Result<VoiceprintProfile> {
        if (!isModelFileValid()) {
            return Result.failure(IllegalStateException("还没有下载离线声纹模型，请先去设置页面的「用户身份识别」点击下载后再对小源说一遍"))
        }
        val cap = recentCapture
        if (cap == null || System.currentTimeMillis() - cap.capturedAtMs > 20_000L) {
            return Result.failure(IllegalStateException("没有抓到有效语音，请先开启「用户身份识别」，再用声音自然说「记住我的声音，我是$name」"))
        }
        if (cap.activeSpeechMs < MIN_ENROLL_SPEECH_MS) {
            return Result.failure(IllegalStateException("刚才说话有效时长只有 ${cap.activeSpeechMs / 1000f} 秒，再多说几个字让我记牢你的声音吧"))
        }
        return store.enroll(name, cap.embedding, markAsOwner = markAsOwner)
    }

    /** 从一组实时录入的 16kHz PCM16 样本注册或补充成员声纹（设置页录音框使用） */
    suspend fun enrollFromPcm16(
        name: String,
        pcm16: ShortArray,
        personaNote: String? = null,
        markAsOwner: Boolean? = null,
    ): Result<VoiceprintProfile> = withContext(Dispatchers.Default) {
        val ext = ensureExtractor()
            ?: return@withContext Result.failure(IllegalStateException("离线声纹模型尚未下载或加载失败"))
        val floats = FloatArray(pcm16.size) { pcm16[it] / 32768f }
        val (active, activeMs) = extractActiveSpeechFloats(floats, SAMPLE_RATE)
        LogStore.log(
            "speaker",
            "声纹录入：样本 ${pcm16.size * 1000L / SAMPLE_RATE}ms，有效发声 ${activeMs}ms",
        )
        if (pcm16.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("没有录到声音：麦克风可能被其他录音占用，请关闭其他录音或通话后再试"),
            )
        }
        if (activeMs < MIN_ENROLL_SPEECH_MS) {
            return@withContext Result.failure(
                IllegalStateException("有效发声太短（仅 ${activeMs}ms），请按住自然说满 2~4 秒完整句子"),
            )
        }
        val emb = computeEmbeddingLocked(ext, active)
            ?: return@withContext Result.failure(IllegalStateException("未能提取出有效声纹特征，请靠近麦克风重录"))
        store.enroll(name, emb, personaNote, markAsOwner = markAsOwner)
    }

    /**
     * 处理口头声纹身份控制短语（「记住我的声音，我是XX」「我是谁」）。
     * 命中返回即答回复文本；未命中返回 null，交给常规对话流程继续。
     */
    suspend fun handleVoiceCommand(
        text: String,
        speakerIdEnabled: Boolean,
    ): String? {
        return when (val action = SpeakerIntent.parse(text)) {
            is SpeakerIntent.Action.Enroll -> {
                if (!speakerIdEnabled) {
                    "用户身份识别还没打开，请先去设置页面开启「用户身份识别」并下载声纹模型。"
                } else {
                    val isOwnerEnroll = action.name == "机主"
                    val targetName = if (isOwnerEnroll) {
                        store.ownerRole().name
                    } else {
                        action.name
                    }
                    enrollFromRecentUtterance(targetName, markAsOwner = isOwnerEnroll).fold(
                        onSuccess = { profile ->
                            val ownerDesc = if (profile.isOwner) "（已设为机主）" else ""
                            "好嘞，${profile.name}$ownerDesc，我已经记住你的声音啦！以后你跟我说话我就能认出你（已存 ${profile.embeddings.size} 条声样）。"
                        },
                        onFailure = { e -> e.message ?: "这次没有录到清晰声音，请靠近再说一遍" },
                    )
                }
            }
            is SpeakerIntent.Action.WhoAmI -> {
                when {
                    !speakerIdEnabled ->
                        "用户身份识别还没有开启，你可以到设置页面打开「用户身份识别」功能。"
                    !isModelFileValid() ->
                        "离线声纹模型还没有下载，请先到设置页面的「用户身份识别」点击下载。"
                    store.profiles.value.isEmpty() ->
                        "我还没记住任何家庭成员的声音呢，你可以对我说「记住我的声音，我是爸爸」让我现场记住。"
                    else -> {
                        val live = store.liveSpeaker.value
                        val fresh = live != null && (System.currentTimeMillis() - live.updatedAt <= 60_000L)
                        when {
                            fresh && !live?.speakerName.isNullOrBlank() -> {
                                val ownerTag = if (live!!.isOwner && live.speakerName != "机主") "（机主）" else ""
                                "你是${live.speakerName}$ownerTag 呀，声音匹配度 ${(live.score * 100).toInt()}%。"
                            }
                            fresh && live?.isAmbiguous == true ->
                                "刚才这句话声音和两位成员很接近（${live.hint}），多聊两句我就能分清了。"
                            else ->
                                "我还没认出你的声音（${live?.hint ?: "请说一句长一点的话"}），如果还没录过声纹，可以对我说「记住我的声音，我是某某」。"
                        }
                    }
                }
            }
            null -> null
        }
    }

    private fun computeEmbeddingLocked(
        ext: SpeakerEmbeddingExtractor,
        floats16k: FloatArray,
    ): FloatArray? = synchronized(initLock) {
        runCatching {
            val stream = ext.createStream()
            try {
                stream.acceptWaveform(floats16k, SAMPLE_RATE)
                stream.inputFinished()
                if (!ext.isReady(stream)) return@runCatching null
                val raw = ext.compute(stream)
                VoiceprintMatcher.l2Normalize(raw)
            } finally {
                runCatching { stream.release() }
            }
        }.getOrNull()
    }

    /**
     * 解码 .wav 或 .m4a (AAC) 磁盘音频为 16kHz 单声道 FloatArray [-1f..1f]。
     */
    private fun decodeFileTo16kFloats(file: File): FloatArray? {
        if (!file.exists() || file.length() < 64) return null
        if (file.name.endsWith(".wav", ignoreCase = true)) {
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
            val pcm16 = AudioSegmentFilter.readWavPcm16(bytes) ?: return null
            return FloatArray(pcm16.size) { pcm16[it] / 32768f }
        }
        return decodeCompressedAudioTo16kFloats(file)
    }

    private fun decodeCompressedAudioTo16kFloats(file: File): FloatArray? = runCatching {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        var audioTrack = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                audioTrack = i
                format = f
                break
            }
        }
        if (audioTrack < 0 || format == null) {
            extractor.release()
            return null
        }
        extractor.selectTrack(audioTrack)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else SAMPLE_RATE
        var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val pcmBuffer = ArrayList<Short>(SAMPLE_RATE * 4)
        val info = MediaCodec.BufferInfo()
        var eos = false
        var outputDone = false
        val maxSamplesCap = srcRate * channels * 10 // 声纹特征最多取前 10 秒足够极准且省内存

        try {
            while (!outputDone && pcmBuffer.size < maxSamplesCap) {
                if (!eos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx >= 0 -> {
                        val outBuf: ByteBuffer? = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val sb = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val chunk = ShortArray(sb.remaining())
                            sb.get(chunk)
                            if (channels <= 1) {
                                for (s in chunk) pcmBuffer.add(s)
                            } else {
                                var idx = 0
                                while (idx + channels <= chunk.size) {
                                    var sum = 0
                                    for (c in 0 until channels) sum += chunk[idx + c]
                                    pcmBuffer.add((sum / channels).toShort())
                                    idx += channels
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }

        if (pcmBuffer.isEmpty()) return null
        if (srcRate == SAMPLE_RATE) {
            return FloatArray(pcmBuffer.size) { pcmBuffer[it] / 32768f }
        }
        // 线性重采样至 16kHz
        val ratio = srcRate.toDouble() / SAMPLE_RATE.toDouble()
        val outLen = (pcmBuffer.size / ratio).toInt().coerceAtLeast(1)
        FloatArray(outLen) { i ->
            val srcPos = i * ratio
            val i0 = srcPos.toInt().coerceIn(0, pcmBuffer.lastIndex)
            val i1 = (i0 + 1).coerceAtMost(pcmBuffer.lastIndex)
            val frac = (srcPos - i0).toFloat()
            val v = pcmBuffer[i0] * (1f - frac) + pcmBuffer[i1] * frac
            v / 32768f
        }
    }.getOrNull()

    /**
     * 设置页按住录入声纹用的轻量单声道录制器。
     * 48k 采（这台设备 16k 直采会削顶）→ 结束时 3 倍降采样回 16k 交给声纹模型。
     * 录音期间由调用方先 WakeHub.stopStandby() 让出麦克风：Android 8.1 只允许一个 AudioRecord 供声，
     * 否则 read() 返回 -38、样本为 0，说多久都只会报「有效发声太短（仅 0ms）」。
     */
    class EnrollRecorder(
        private val onAmplitude: (Float) -> Unit,
    ) {
        @Volatile
        private var running = false
        private var worker: Thread? = null
        private val samples = ArrayList<Short>(SAMPLE_RATE * 12)
        @Volatile
        private var inputRate: Int = SAMPLE_RATE
        @Volatile
        private var readErrors: Int = 0
        @Volatile
        private var lastReadCode: Int = 0

        @SuppressLint("MissingPermission")
        fun start(): Boolean {
            if (running) return false
            var rec: AudioRecord? = null
            var chosenRate = 0
            for (rate in intArrayOf(48_000, 16_000)) {
                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minBuf <= 0) continue
                val r = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf * 2, rate / 1000 * 40 * 2),
                    )
                }.getOrNull() ?: continue
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { r.release() }
                    continue
                }
                runCatching { r.startRecording() }
                if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    // 上一路录音刚释放时 startRecording 常回 -38：稍等重试一次再降级
                    runCatching { Thread.sleep(80) }
                    runCatching { r.startRecording() }
                }
                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec = r
                    chosenRate = rate
                    break
                }
                runCatching { r.release() }
            }
            val audioRecord = rec ?: return false
            synchronized(samples) { samples.clear() }
            inputRate = chosenRate
            readErrors = 0
            lastReadCode = 0
            running = true
            worker = thread(name = "voiceprint-rec") {
                val frame = ShortArray(640) // 40ms
                val maxRawSamples = chosenRate * 10
                var total = 0
                try {
                    while (running && total < maxRawSamples) {
                        val n = try {
                            audioRecord.read(frame, 0, frame.size)
                        } catch (_: Throwable) {
                            -1
                        }
                        if (n <= 0) {
                            readErrors++
                            lastReadCode = n
                            if (readErrors > 30) break
                            runCatching { Thread.sleep(20) }
                            continue
                        }
                        synchronized(samples) {
                            for (i in 0 until n) samples.add(frame[i])
                        }
                        total += n
                        var sumSq = 0.0
                        for (i in 0 until n) sumSq += frame[i].toDouble() * frame[i].toDouble()
                        val rms = sqrt(sumSq / n)
                        onAmplitude(sqrt((rms / 32767.0).coerceIn(0.0, 1.0)).toFloat().coerceIn(0.06f, 1f))
                    }
                    if (readErrors > 0 && total == 0) {
                        LogStore.log("speaker", "声纹录音读不到数据（read 返回 $lastReadCode，共 $readErrors 次），麦克风可能仍被其他录音占用")
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { audioRecord.stop() }
                    runCatching { audioRecord.release() }
                }
            }
            return true
        }

        fun stopAndGetPcm16(): ShortArray {
            running = false
            runCatching { worker?.join(1_500) }
            worker = null
            val raw = synchronized(samples) { samples.toShortArray() }
            if (raw.isEmpty()) return raw
            return if (inputRate == SAMPLE_RATE) raw
            else ContinuousConversation.downsampleBlock(raw, inputRate / SAMPLE_RATE)
        }
    }
}
