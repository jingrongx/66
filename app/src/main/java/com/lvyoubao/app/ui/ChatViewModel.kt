package com.lvyoubao.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.AiClient
import com.lvyoubao.app.data.AiSettings
import com.lvyoubao.app.data.AmapClient
import com.lvyoubao.app.data.AppTools
import com.lvyoubao.app.data.CalendarContext
import com.lvyoubao.app.data.HotwordCorrector
import com.lvyoubao.app.data.KidAnswerResult
import com.lvyoubao.app.data.KidQuizEngine
import com.lvyoubao.app.data.KidQuizUi
import com.lvyoubao.app.data.KidQuizTutor
import com.lvyoubao.app.data.LocalCommandRouter
import com.lvyoubao.app.data.LocationContext
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.data.OutMessage
import com.lvyoubao.app.data.RichBlocks
import com.lvyoubao.app.data.VoicePolish
import com.lvyoubao.app.data.observation.FatigueEngine
import com.lvyoubao.app.data.MapCardData
import com.lvyoubao.app.data.MapIntent
import com.lvyoubao.app.data.MapPoi
import com.lvyoubao.app.data.MemoryStore
import com.lvyoubao.app.data.RouteMode
import com.lvyoubao.app.data.RuleValidator
import com.lvyoubao.app.data.SessionMessage
import com.lvyoubao.app.data.SessionStore
import com.lvyoubao.app.data.WeatherClient
import com.lvyoubao.app.data.duplex.DuplexCallController
import com.lvyoubao.app.data.duplex.DuplexCallSetup
import com.lvyoubao.app.ui.common.EdgeTts
import com.lvyoubao.app.ui.common.HoldTalkController
import com.lvyoubao.app.ui.common.LiveTtsSession
import com.lvyoubao.app.ui.common.TtsPlayer
import com.lvyoubao.app.ui.common.WakeHub
import com.lvyoubao.app.ui.spark.CameraSnapshotHelper
import com.lvyoubao.app.data.presetById
import com.lvyoubao.app.data.speaker.RoleConversations
import com.lvyoubao.app.data.speaker.SpeakerRole
import com.lvyoubao.app.data.speaker.SpeakerRoles
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class ChatViewModel(app: TravelApp) : ViewModel() {

    private val repo = app.settingsRepository
    private val sessions = app.sessionStore
    private val memory = app.memoryStore
    private val noteStore = app.noteStore
    private val speakerRecognizer = app.speakerRecognizer
    private val voiceprintStore = app.voiceprintStore
    private val observationStore = app.observationStore
    /** 端侧声纹识别出的当前活跃说话人（用于顶部与气泡实时显示） */
    val liveSpeaker = voiceprintStore.liveSpeaker
    /** 当前对话对象（机主 / 某位声纹成员）：历史、记忆、提示词归属都以它为准 */
    val activeRole = voiceprintStore.activeRole
    /** 端侧声纹引擎下载与就绪状态 */
    val voiceEngineState = speakerRecognizer.engineState
    /** 角色 → 会话切换串行化：声纹自动切、手动切、发送时 ensure 可能同时发生，不能各建一份会话 */
    private val roleSessionMutex = Mutex()

    /** 与云端 ASR 并发执行的端侧声纹识别 */
    suspend fun identifyVoiceFile(file: File) {
        val enabled = repo.settings.firstOrNull()?.speakerIdEnabled ?: false
        speakerRecognizer.processAudioFileForIdentity(file, enabled)
    }

    /** 全双工实时音频帧（16kHz PCM16LE）端侧声纹识别 */
    suspend fun identifyVoicePcm16k(pcm16kLe: ByteArray) {
        val enabled = repo.settings.firstOrNull()?.speakerIdEnabled ?: false
        speakerRecognizer.processPcm16kBytes(pcm16kLe, enabled)
    }

    /**
     * 计算消息卡片上显示的说话人身份标签：
     * - 家庭成员始终显示称呼；
     * - 开启声纹或配置过机主称呼/绑定时，机主消息也显示清晰身份（不再隐藏为 null）；
     * - 若本次语音经过声纹识别但未匹配已知成员（且已录有档案），显示明确状态提示方便排查。
     */
    private fun resolveSpeakerBadge(
        isVoiceInput: Boolean,
        settingsValue: AiSettings,
        roleOverride: SpeakerRole? = null,
    ): String? {
        val role = roleOverride ?: voiceprintStore.activeRole.value
        val hasConfiguredOwner = voiceprintStore.hasConfiguredOwner()
        val live = voiceprintStore.liveSpeaker.value
        val freshLive = live != null && (System.currentTimeMillis() - live.updatedAt <= 15_000L)
        val liveMatched = isVoiceInput && settingsValue.speakerIdEnabled && freshLive && !live?.speakerName.isNullOrBlank()
        val unmatchedHint = if (isVoiceInput && settingsValue.speakerIdEnabled && freshLive &&
            live?.speakerName.isNullOrBlank() && voiceprintStore.profiles.value.isNotEmpty()
        ) {
            if (live?.isAmbiguous == true) "声音相近待分清" else "未匹配声纹"
        } else {
            null
        }
        return SpeakerRoles.messageSpeakerLabel(
            role = role,
            speakerIdEnabled = settingsValue.speakerIdEnabled,
            hasConfiguredOwner = hasConfiguredOwner,
            liveMatchedByVoice = liveMatched,
            voiceUnmatchedHint = unmatchedHint,
        )
    }
    // 语音自动发送用应用级 Context 调 send（定位/工具/存储都用得着，不需要 Activity）
    private val appContext: Context = app.applicationContext

    /** 统一按住说话控制器（普通模式、大字模式主界面及经典通话共用） */
    val holdTalk = HoldTalkController(viewModelScope)

    /** 全双工开工时锁定的对话对象与会话：整通电话只落这个角色的历史/记忆（全双工没有逐轮声纹） */
    private var duplexRole: SpeakerRole = SpeakerRoles.OWNER
    private var duplexSessionId: String? = null

    /** 统一豆包全双工通话控制器（普通模式、大字模式共用） */
    val callController = DuplexCallController(
        context = appContext,
        scope = viewModelScope,
        onCommitTurn = { asr, answer, paths ->
            appendDuplexTurn(asr, answer, paths)
            summarizeCallTurns()
        },
        onAttachMapCard = { card -> attachDuplexMapCard(card) },
    )

    /** 统一启用/刷新普通与大字模式的待机语音唤醒（全部逻辑沉入 WakeHub，页面只负责分发动作） */
    fun syncStandbyWake(
        context: Context,
        settings: AiSettings,
        shouldSuppressHit: () -> Boolean,
        onWakeCall: () -> Unit,
        onWakeText: (text: String, directFromWake: Boolean) -> Unit,
    ) {
        val allowed = WakeHub.standbyAllowed.value &&
            settings.wakeWordEnabled &&
            !holdTalk.state.value.isBusy &&
            !shouldSuppressHit() &&
            com.lvyoubao.app.ui.common.SpeechInput.hasRecordPermission(context)
        if (!allowed) {
            WakeHub.stopStandby()
            return
        }
        WakeHub.startStandby(
            context = context,
            config = WakeHub.StandbyConfig(
                sensitivity = settings.voiceBargeIn,
                asrKey = settings.asrKey,
                dialect = settings.effectiveVoiceDialect(),
                asrModel = settings.voiceAsrModel,
                deepSeekKey = settings.apiKey,
                aiSettings = settings,
                amapKey = settings.amapKey,
                preferDirectCall = settings.wakeAction == "call",
                shouldSuppressHit = { holdTalk.state.value.isBusy || shouldSuppressHit() },
                // 出题卡等待作答时：待机语音不喊唤醒词也能直接送达答题拦截（说「第一个」有反应）
                acceptUngatedSpeech = { kidQuizEngine?.awaiting == true },
                onIdentifyAudio = { file -> identifyVoiceFile(file) },
            ),
            listener = object : WakeHub.Listener {
                override fun onWakeCallRequested() {
                    viewModelScope.launch { onWakeCall() }
                }

                override fun onTranscript(text: String, fromDirectWake: Boolean) {
                    viewModelScope.launch {
                        HotwordCorrector.buildIfNeeded(sessionList.value, quickNotes, memoryFacts)
                        val corrected = HotwordCorrector.correct(text)
                        onWakeText(corrected, fromDirectWake)
                    }
                }
            },
        )
    }

    /** 统一开启豆包全双工通话 */
    fun startDuplexCall(settings: AiSettings) {
        // 开始全双工实时通话前同步停止流式 TTS 与残余朗读状态，避免通话期间或挂断后重复出声
        liveSpeakEnabled = false
        activeReplyTurnId++
        kidQuizStartJob?.cancel()
        kidQuizStartJob = null
        cancelLiveTts()
        _speech.value = Speech.NONE
        viewModelScope.launch {
            runCatching {
                val role = voiceprintStore.activeRole.value
                duplexRole = role
                duplexSessionId = ensureSessionForRole(role)
                callController.start(
                    settings = settings,
                    persona = DuplexCallSetup.PERSONA_TRAVEL,
                    history = duplexHistory(duplexSessionId),
                    deviceTools = true,
                    autoCollapse = false,
                    ownerSpeakerId = role.id,
                    ownerSpeakerName = role.name,
                    onIdentifyAudioPcm16k = { pcm -> identifyVoicePcm16k(pcm) },
                )
            }
        }
    }

    /** 当前草稿是否由语音识别注入（发送时据此切用 voiceLlmModel，手清草稿时复位） */
    private var hasVoiceInputInDraft = false

    /** 统一按住说话按下入口（普通/大字主界面与经典通话共用） */
    fun beginHoldTalk(
        context: Context,
        settings: AiSettings,
        autoSend: Boolean,
        prompt: String = "请说话",
        onRequestPermission: () -> Unit,
    ) {
        val voiceSettings = settings.copy(dialectMode = settings.effectiveVoiceDialect())
        holdTalk.begin(
            context = context,
            settings = voiceSettings,
            prompt = prompt,
            onBeforeMic = {
                cancelAutoSend()
                // 按住麦克风准备说话时取消挂起的待弹题任务，避免说到一半题卡抢播
                kidQuizStartJob?.cancel()
                kidQuizStartJob = null
            },
            onRequestPermission = onRequestPermission,
            onError = { uiMsg, _ -> setTransientError(uiMsg) },
            onSystemTranscript = { spoken ->
                handleHoldTalkTranscript(context, voiceSettings, spoken, autoSend)
            },
        )
    }

    /** 统一按住说话松手入口 */
    fun endHoldTalk(context: Context, settings: AiSettings, autoSend: Boolean) {
        val voiceSettings = settings.copy(dialectMode = settings.effectiveVoiceDialect())
        holdTalk.release(
            settings = voiceSettings,
            prepareCorpus = { HotwordCorrector.buildIfNeeded(sessionList.value, quickNotes, memoryFacts) },
            onIdentifyAudio = { file -> identifyVoiceFile(file) },
            onTranscript = { spoken ->
                handleHoldTalkTranscript(context, voiceSettings, spoken, autoSend)
            },
            onError = { uiMsg, _ -> setTransientError(uiMsg) },
        )
    }

    /**
     * 按住说话转写统一落点：
     * 1. 若当前正处于边聊边学出题/等待期，优先把这句话当做答题提交（或缓存抢答），不进草稿箱；
     * 2. 否则写入主界面草稿箱，并按是否自动发送决定直接发起语音提问还是进入纠错倒计时。
     */
    private fun handleHoldTalkTranscript(
        context: Context,
        settings: AiSettings,
        spoken: String,
        autoSend: Boolean,
    ) {
        val clean = spoken.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            val latest = repo.settings.firstOrNull() ?: settings
            if (consumeKidAnswerText(context, clean, settingsValue = latest)) {
                return@launch
            }
            HotwordCorrector.buildIfNeeded(sessionList.value, quickNotes, memoryFacts)
            hasVoiceInputInDraft = true
            appendVoiceTranscript(clean, polish = !autoSend)
            if (autoSend) send(context, voiceTurn = true, isCallTurn = false)
        }
    }

    /** 唤醒语音统一落点：同样接入边聊边学答题拦截，并不干扰主界面草稿箱 */
    fun submitVoiceOrQuiz(context: Context, text: String, directQuestion: Boolean = true) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            val latest = repo.settings.firstOrNull() ?: AiSettings()
            if (consumeKidAnswerText(context, clean, settingsValue = latest)) {
                return@launch
            }
            if (directQuestion) {
                send(context, directQuestion = clean, voiceTurn = true, isCallTurn = false)
            } else {
                HotwordCorrector.buildIfNeeded(sessionList.value, quickNotes, memoryFacts)
                hasVoiceInputInDraft = true
                appendVoiceTranscript(clean, polish = false)
                send(context, voiceTurn = true, isCallTurn = false)
            }
        }
    }

    /** 手指滑入/滑出上滑取消热区 */
    fun setHoldTalkCancelling(cancelling: Boolean) {
        holdTalk.setCancelling(cancelling)
    }

    /** 上滑取消松手：停录删音频并静音恢复待机 */
    fun cancelHoldTalk() {
        holdTalk.cancelTalk()
    }

    private var callTurnJob: Job? = null

    // ---------- 边聊边学（经典串行通话 / 按住说话 / 主对话通用） ----------
    private data class KidQuizConfigKey(
        val enabled: Boolean,
        val every: Int,
        val ageStage: String,
        val subjects: Set<String>,
        val customTopic: String,
        val presetId: String,
        val model: String,
        val apiKey: String,
    )

    @Volatile private var classicCallActive = false
    private val _classicCallHangUp = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val classicCallHangUp: SharedFlow<Unit> = _classicCallHangUp.asSharedFlow()
    private var kidQuizEngine: KidQuizEngine? = null
    private var lastKidQuizConfig: KidQuizConfigKey? = null
    private val _kidQuiz = MutableStateFlow<KidQuizUi?>(null)
    val kidQuiz: StateFlow<KidQuizUi?> = _kidQuiz.asStateFlow()
    private var kidDismissJob: Job? = null
    private var kidQuizStartJob: Job? = null
    @Volatile private var activeReplyTurnId = 0L

    /** 经典通话界面挂载/卸载时记录状态并取消挂起的出题调度（已弹出的题目卡片在通话与按住说话间无缝共享） */
    fun setClassicCallActive(active: Boolean) {
        classicCallActive = active
        activeReplyTurnId++
        kidQuizStartJob?.cancel()
        kidQuizStartJob = null
    }

    /** 跟随设置变化同步「边聊边学」引擎（不再限制仅通话生效，开启后通话与按住说话共用） */
    private fun syncKidQuizSettings(settings: AiSettings) {
        if (!settings.kidLearningEnabled) {
            kidQuizStartJob?.cancel()
            kidQuizStartJob = null
            kidDismissJob?.cancel()
            kidDismissJob = null
            kidQuizEngine = null
            lastKidQuizConfig = null
            _kidQuiz.value = null
            return
        }
        val key = KidQuizConfigKey(
            enabled = true,
            every = settings.kidQuizEvery,
            ageStage = settings.kidAgeStage,
            subjects = settings.kidSubjects,
            customTopic = settings.kidCustomTopic,
            presetId = settings.presetId,
            model = settings.model,
            apiKey = settings.apiKey,
        )
        val curEngine = kidQuizEngine
        if (curEngine == null || (lastKidQuizConfig != key && !curEngine.awaiting && !curEngine.pending)) {
            kidQuizEngine = KidQuizTutor.engine(settings, settings.kidQuizEvery)
            lastKidQuizConfig = key
            if (settings.apiKey.isNotBlank()) {
                kidQuizEngine?.let { viewModelScope.launch { it.pregenerate() } }
            }
        }
    }

    private fun ensureKidQuiz(settings: AiSettings) {
        syncKidQuizSettings(settings)
    }

    /** 手动点击题目卡喇叭按钮：立刻重读当前题目 */
    fun speakCurrentKidQuiz(context: Context) {
        val spoken = kidQuizEngine?.currentQuestion?.spoken?.takeIf { it.isNotBlank() }
            ?: _kidQuiz.value?.prompt
            ?: return
        TtsPlayer.speak(context, spoken)
    }

    /** 点选题卡上的选项：与语音作答走同一套（大模型）判题，答错不解锁 */
    fun answerKidQuiz(context: Context, text: String) {
        val engine = kidQuizEngine ?: return
        if (!engine.awaiting || kidJudging) return
        viewModelScope.launch {
            val s = repo.settings.firstOrNull() ?: AiSettings()
            submitKidQuiz(context, text, engine, shouldSpeak = classicCallActive || s.autoSpeak)
        }
    }

    /** 点卡片「求助」：AI 讲解答案，本次不得分 */
    fun requestKidHelp(context: Context) {
        val engine = kidQuizEngine ?: return
        if (!engine.awaiting || kidJudging) return
        viewModelScope.launch {
            val s = repo.settings.firstOrNull() ?: AiSettings()
            if (!s.kidHelpEnabled) return@launch
            submitKidQuiz(context, "", engine, help = true, shouldSpeak = classicCallActive || s.autoSpeak)
        }
    }

    /** 大模型判题中：挡住重复提交 */
    private var kidJudging = false

    private suspend fun consumeKidAnswerText(
        context: Context,
        text: String,
        settingsValue: AiSettings,
    ): Boolean {
        ensureKidQuiz(settingsValue)
        val quiz = kidQuizEngine ?: return false
        val speakQuizAudio = classicCallActive || settingsValue.autoSpeak
        if (quiz.awaiting) {
            val askHelp = settingsValue.kidHelpEnabled && quiz.isHelpRequest(text)
            submitKidQuiz(context, text, quiz, help = askHelp, shouldSpeak = speakQuizAudio)
            return true
        }
        if (quiz.pending) {
            quiz.stashAnswer(text)
            LogStore.log("kid-quiz", "出题生成中，缓存抢答：${text.take(30)}")
            return true
        }
        return false
    }

    private suspend fun submitKidQuiz(
        context: Context,
        text: String,
        engine: KidQuizEngine,
        help: Boolean = false,
        shouldSpeak: Boolean = true,
    ) {
        if (kidJudging) return
        kidJudging = true
        engine.current()?.copy(thinking = true, feedback = if (help) "老师正在讲解…" else "老师想想…")
            ?.let { _kidQuiz.value = it }
        val result: KidAnswerResult = if (help) engine.askHelp() else engine.submit(text)
        kidJudging = false
        _kidQuiz.value = result.ui
        kidDismissJob?.cancel()
        if (result.dismissAfterMs > 0) {
            kidDismissJob = viewModelScope.launch {
                delay(result.dismissAfterMs)
                if (_kidQuiz.value === result.ui) _kidQuiz.value = null
            }
        }
        if (shouldSpeak && result.spoken.isNotBlank()) {
            TtsPlayer.speak(context, result.spoken)
        }
        LogStore.log(
            "kid-quiz",
            if (help) "边聊边学求助讲解（不得分），星星 ${engine.stars}"
            else "边聊边学作答：${text.take(30)} → ${if (result.correct) "答对" else "答错"}，星星 ${engine.stars}",
        )
        // 这一题了结了：趁聊天继续的空档把下一题预生成好
        viewModelScope.launch { engine.pregenerate() }
    }

    /** 等待上一轮回答（含流式合成与音轨缓冲/整段兜底）完全播完后再安全弹卡出题，严防打断回答播报 */
    private fun scheduleKidQuizAfterPlayback(
        turnId: Long,
        context: Context,
        settingsValue: AiSettings,
        live: LiveTtsSession?,
        waitedFallback: Boolean,
        allowSpeakQuiz: Boolean,
    ) {
        kidQuizStartJob?.cancel()
        kidQuizStartJob = viewModelScope.launch {
            if (live != null) {
                val ok = live.awaitSpoken(4_000L)
                if (!isActive || turnId != activeReplyTurnId) return@launch
                _speech.value = if (ok) Speech.STREAMING else Speech.FALLBACK
                if (!ok && waitedFallback) {
                    // 等 AutoSpeakEffect 收到 FALLBACK 并启动 TtsPlayer.speak（最多等 600ms，一旦起播立即推进）
                    var waitedMs = 0L
                    while (isActive && waitedMs < 600L && TtsPlayer.state.value is TtsPlayer.State.Idle) {
                        delay(50L)
                        waitedMs += 50L
                    }
                }
                live.awaitCompleted(60_000L)
            }
            if (!isActive || turnId != activeReplyTurnId) return@launch
            if (TtsPlayer.state.value !is TtsPlayer.State.Idle) {
                TtsPlayer.awaitIdle(60_000L)
            }
            if (!isActive || turnId != activeReplyTurnId) return@launch
            if (_ui.value.sending || holdTalk.state.value.isBusy || callController.ui.value.active) return@launch
            maybeStartKidQuiz(context, settingsValue, shouldSpeak = allowSpeakQuiz)
        }
    }

    /** 一轮正常聊天回答彻底播完后调用：到点出题（预生成缓存命中则瞬间上屏）并按需念题 */
    private suspend fun maybeStartKidQuiz(
        context: Context,
        settings: AiSettings,
        shouldSpeak: Boolean = true,
    ) {
        ensureKidQuiz(settings)
        val engine = kidQuizEngine ?: return
        val expectedTurn = activeReplyTurnId
        // 下一轮该出题了：趁现在预生成，别等触发点才现算
        engine.pregenerate()
        // pregenerate 期间可能已有新提问/按住麦/全双工切入，再次复核防止幽灵弹卡
        if (expectedTurn != activeReplyTurnId ||
            _ui.value.sending ||
            holdTalk.state.value.isBusy ||
            callController.ui.value.active
        ) return
        if (shouldSpeak && TtsPlayer.state.value !is TtsPlayer.State.Idle) {
            TtsPlayer.awaitIdle(10_000L)
        }
        if (expectedTurn != activeReplyTurnId) return
        val card = engine.onChatTurn() ?: return
        kidDismissJob?.cancel()
        _kidQuiz.value = card
        val spoken = engine.currentQuestion?.spoken.orEmpty()
        if (shouldSpeak && spoken.isNotBlank()) {
            TtsPlayer.speak(context, spoken)
        }
        LogStore.log("kid-quiz", "边聊边学出题（出声=$shouldSpeak）：${card.category} · ${card.prompt}")
        // 生成题目那 1~8 秒里孩子抢说的话：念完题自动当答案判，不能丢
        val stash = engine.takeStashedAnswer()
        if (!stash.isNullOrBlank() && !kidJudging) {
            if (shouldSpeak && spoken.isNotBlank()) {
                TtsPlayer.awaitIdle(20_000L)
            }
            if (kidQuizEngine === engine && engine.awaiting && expectedTurn == activeReplyTurnId) {
                LogStore.log("kid-quiz", "抢答自动判题：${stash.take(30)}")
                submitKidQuiz(context, stash, engine, shouldSpeak = shouldSpeak)
            }
        }
    }

    /**
     * 免按通话一句话进来：热词纠错 → 发送，AI 智能纠错按句长分流。
     *
     * v0.9.105 把纠错整体挪到发送之后异步回填，省了 1~8 秒首字延迟——但真机暴露了代价：
     * 异步回填**只改气泡文本，模型拿到的还是错字**。「啤酒浸膏」被识别成「啤酒敬高」，
     * 照着错字回答自然跑偏。这类专有名词恰恰集中在短问句里，答错比慢 1~2 秒糟糕得多。
     *
     * 所以按句长分流：
     * - 短问句（≤ [CALL_SYNC_POLISH_MAX] 字）→ **同步纠错**，纠错稿真正进模型；
     * - 长句（叙述性的，识别错一两个字不影响主旨）→ 继续异步回填，保首字延迟。
     */
    fun sendCallTurn(context: Context, text: String) {
        callTurnJob?.cancel()
        callTurnJob = viewModelScope.launch {
            // 安全网：播报还在放（正常已在会话层停过）就再停一次，幂等
            stopAnswering()
            val settingsValue = repo.settings.firstOrNull() ?: AiSettings()
            // 儿童闯关：答题期间这句话只当答案，绝不发给模型（「答不对就不能聊」）；
            // 出题生成中（pending）也锁住——这 1~8 秒里说的话先缓存，念完题自动判
            if (consumeKidAnswerText(context, text, settingsValue = settingsValue)) {
                return@launch
            }
            // 这轮聊完就该出题了：现在就预生成，回答播完的瞬间题目已就绪
            kidQuizEngine?.let { viewModelScope.launch { it.pregenerate() } }
            val callSettings = settingsValue.resolveLlmSettings(settingsValue.callLlmModel)
            HotwordCorrector.buildIfNeeded(sessionList.value, quickNotes, memoryFacts)
            val draft = HotwordCorrector.correct(text)
            EdgeTts.warmUp()
            val canPolish = draft.length >= 4 &&
                callSettings.apiKey.isNotBlank() &&
                !LocalCommandRouter.isInstantLocalCommand(draft)
            val recent = if (canPolish) recentDialogue() else ""
            val callRole = voiceprintStore.activeRole.value
            val facts = if (canPolish) memory.profileFacts(callRole.id).take(8).joinToString("；") else ""
            val callDialect = settingsValue.effectiveCallDialect()

            // 通话问句（≤ CALL_SYNC_POLISH_MAX 字）：限时同步 AI 纠错，纠错稿真正进模型
            if (canPolish && draft.length <= CALL_SYNC_POLISH_MAX) {
                val polished = VoicePolish.correct(
                    settings = callSettings,
                    draft = draft,
                    recent = recent,
                    facts = facts,
                    dialectOverride = callDialect,
                    timeoutMs = 2_200L,
                )
                val finalText = polished ?: draft
                LogStore.log("call", "通话同步纠错：$draft → $finalText")
                send(context, directQuestion = finalText, voiceTurn = true, isCallTurn = true)
                return@launch
            }

            send(context, directQuestion = draft, voiceTurn = true, isCallTurn = true)
            // 超长叙述句异步纠错：结果回来就地改气泡
            if (canPolish) {
                launch {
                    val polished = VoicePolish.correct(
                        settings = callSettings,
                        draft = draft,
                        recent = recent,
                        facts = facts,
                        dialectOverride = callDialect,
                        timeoutMs = 6_000L,
                    ) ?: return@launch
                    val sid = currentSessionId.value ?: return@launch
                    sessions.updateLastUser(sid, draft, polished)
                }
            }
        }
    }

    /**
     * 免按通话的断句裁判：这段转写能否作为一句独立请求直接答复？
     * true=完整 false=不完整 null=判不了（会话层继续等静默预算，绝不因判不了发半截话）
     */
    suspend fun judgeTurnComplete(text: String): Boolean? {
        val settingsValue = repo.settings.firstOrNull() ?: return null
        return VoicePolish.judgeComplete(settingsValue, text)
    }

    /** 出题卡是否正在等答案：经典串行通话据此跳过语义裁决/碎片词过滤，答题语音直接派发 */
    fun isKidQuizAwaiting(): Boolean = kidQuizEngine?.awaiting == true

    /** 最近几轮对话拼成纠错参考（专有名词写法的来源） */
    private fun recentDialogue(): String = currentSessionId.value
        ?.let { sessions.get(it) }
        ?.messages
        ?.takeLast(6)
        ?.joinToString("\n") { m ->
            (if (m.role == "user") voiceprintStore.activeRole.value.name else "助手") + "：" + m.text.take(80)
        }
        .orEmpty()

    /**
     * 免按通话的「开口即打断」：停播报、取消在途回答。半截答案不落库（用户已经不想要它了），
     * 紧接着的新一句话会走正常发送。与 holdTalk.begin 里的 TtsPlayer.stop() 不同点在于
     * 这里还 cancelling LLM 流——不然旧回答继续流完，又会整段播出来压住用户的新问题。
     */
    fun stopAnswering() {
        activeReplyTurnId++
        kidQuizStartJob?.cancel()
        kidQuizStartJob = null
        sendJob?.cancel()
        sendJob = null
        cancelLiveTts()
        _speech.value = Speech.NONE
        _stream.value = null
        _ui.update { it.copy(sending = false) }
        TtsPlayer.stop()
    }

    init {
        // 启动时以「当前会话」的归属为准对齐当前对话对象（升级后旧会话默认归机主）；然后持续监听
        // activeRole 的任何变化（声纹命中/手动选择）立刻切会话，保证界面、历史、收藏状态始终同源。
        viewModelScope.launch {
            runCatching {
                val cur = repo.currentSessionId.firstOrNull()?.let { sessions.get(it) }
                if (cur != null) {
                    val role = voiceprintStore.resolveRole(cur.ownerId, cur.ownerName)
                    if (voiceprintStore.activeRole.value.id != role.id) {
                        voiceprintStore.selectRole(role.id, cur.ownerName)
                    }
                }
            }
            voiceprintStore.activeRole.collect { role ->
                runCatching {
                    val before = repo.currentSessionId.firstOrNull()
                    val target = ensureSessionForRole(role)
                    if (target != before && (_ui.value.sending || _stream.value != null)) {
                        // 用户/声纹切了对话对象：旧角色的在途回答不再显示在新角色会话上，取消掉
                        stopAnswering()
                    }
                }
            }
        }
        // 纠错飞轮：加载用户纠正记录（语音稿 vs 用户实际发送的差异对），AI 纠错时注入提示词
        HotwordCorrector.loadLearnedFixes(app.applicationContext)
        // 监听边聊边学设置，实时开关/更新出题引擎（通话与按住说话共享）
        viewModelScope.launch {
            repo.settings.collect { syncKidQuizSettings(it) }
        }
        // 图片垃圾回收：清理未被任何会话引用的孤立落盘图片
        viewModelScope.launch(Dispatchers.IO) {
            sessions.cleanOrphanImages()
        }
    }

    val settings = repo.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AiSettings())
    val sessionList = sessions.sessions
    val currentSessionId = sessions.currentSessionId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 热词词库语料：随手记 + 记忆画像（语音界面构词库时取用，越用越懂用户的口音词汇） */
    val quickNotes get() = noteStore.notes.value
    val memoryFacts
        get() = memory.profileFacts() +
            memory.entries.value.filter { it.kind == MemoryStore.MemoryEntry.EVIDENCE }.map { it.title }

    /** 已收藏证据的标题集：回答卡底部「收藏/已收藏」按钮状态的唯一数据源，收藏/取消收藏实时刷新 */
    val savedEvidenceTitles: StateFlow<Set<String>> =
        combine(memory.entries, voiceprintStore.activeRole) { list, role ->
            list.filter { it.kind == MemoryStore.MemoryEntry.EVIDENCE && it.ownerId == role.id }
                .map { it.title }.toSet()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** 回答对应的证据标题（与 MemoryStore.add 落盘时的 take(60) 截断规则一致，用于判断是否已收藏） */
    fun evidenceTitle(message: SessionMessage): String = message.text.take(60).ifBlank { "无标题" }

    val messages: StateFlow<List<SessionMessage>> =
        combine(sessions.sessions, currentSessionId) { list, id ->
            list.firstOrNull { it.id == id }?.messages ?: emptyList()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    data class PendingAttachment(
        // 从已发送消息恢复的附件没有原始 uri（编辑重发用），发送只依赖 dataUrl/localPath
        val uri: Uri = Uri.EMPTY,
        val name: String = "附件",
        val isImage: Boolean = false,
        val dataUrl: String? = null,
        // 发送时压缩图落盘的路径：会话里显示缩略图/点击看大图，下一轮随历史重发给模型
        val localPath: String? = null,
        val textContent: String? = null,
    )

    data class UiState(
        val question: String = "",
        val attachments: List<PendingAttachment> = emptyList(),
        val sending: Boolean = false,
        // 语音稿 AI 智能纠错进行中：发送禁用，改完自动回填（8 秒超时放行）
        val polishing: Boolean = false,
        val error: String? = null,
    )

    /** 流式输出：reasoning=思考内容，answer=正文增量累积 */
    data class StreamState(val reasoning: String = "", val answer: String = "")

    private val _stream = MutableStateFlow<StreamState?>(null)
    val stream: StateFlow<StreamState?> = _stream.asStateFlow()

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    fun updateQuestion(value: String) {
        // 手动改动草稿（打字/清掉重写）就别再自动发了——用户显然想自己控制
        cancelAutoSend()
        userEverEditedQuestion = true
        _ui.update { it.copy(question = value) }
    }

    /**
     * 按住说话的多段累积：松手一次就往草稿里追加一段，想分几句说都行，
     * 全部说完再点「发送」。两段之间自动补标点，避免句子粘在一起。
     */
    fun appendQuestion(value: String) {
        val piece = value.trim()
        if (piece.isEmpty()) return
        _ui.update { cur ->
            val old = cur.question.trimEnd()
            // 上一段以文字结尾（还没断句）就补个逗号再接下一段；以标点结尾则直接接
            val last = old.lastOrNull()
            val needsPunct = last != null && last.isLetterOrDigit()
            cur.copy(question = if (old.isEmpty()) piece else old + (if (needsPunct) "，" else "") + piece)
        }
    }

    /**
     * 语音稿两段式纠错：先本地热词（拼音同音替换，零延迟、离线可用），再交给 AI 结合
     * 最近对话与记忆画像做一次「识别纠错」——本地拼音法只能修纯汉字的同音词，修不了
     * 「90酸伐尼克兰→酒石酸伐尼克兰」这种数字混写。AI 修完回填输入框；用户已手动改动
     * 或已发送则不覆盖，绝不抢用户的编辑。
     */
    fun appendVoiceTranscript(text: String, polish: Boolean = true) {
        userEverEditedQuestion = false
        appendQuestion(HotwordCorrector.correct(text))
        // 记下「语音稿版本」：用户发送前若手动改过，发送稿与它的差异就是识别错在哪（纠错飞轮）
        lastVoiceText = _ui.value.question
        if (polish) {
            polishDraftWithAi()
            // 识别落定后按设置倒计时自动发送（设置：关/立即/1/3/5 秒）；
            // 连说几段时每段松手都会重新调度，上一次倒计时作废，最后一段说完才开始数
            scheduleAutoSendAfterVoice()
        }
    }

    /**
     * 豆包全双工一轮对话落会话历史：把用户语音识别稿与模型回答各存一条，
     * 通话中的拍照图片作为该轮 user 消息的附图一起落盘，刷新/重进/导出备份都不丢。
     * 纯语音 S2S 不解析图片内容（那是音视频版能力），图片只作记录随对话保存。
     *
     * FC 之后一轮可能分多段收口（模型先说「我查一下」→ 工具 → 再说结果）：
     * 同一句识别的后续段落就地并进最后一条 assistant，不再叠新卡片。
     */
    private val duplexCommitMutex = Mutex()

    fun appendDuplexTurn(asr: String, answer: String, imagePaths: List<String> = emptyList()) {
        if (asr.isBlank() && answer.isBlank() && imagePaths.isEmpty()) return
        viewModelScope.launch {
            duplexCommitMutex.withLock {
                // 用开工时锁定的归属会话：即使中途别人动了「当前对话对象」，这通电话的问答也不串角色
                var sid = duplexSessionId ?: sessions.currentSessionId.firstOrNull()
                if (sid == null || sessions.get(sid) == null) {
                    sid = ensureSessionForRole(duplexRole)
                    duplexSessionId = sid
                }
                val msgs = sessions.get(sid)?.messages.orEmpty()
                val norm = { s: String -> s.filterNot { it.isWhitespace() } }
                val lastTwo = msgs.takeLast(2)
                val sameTurn = lastTwo.size == 2 &&
                    lastTwo[0].role == "user" && lastTwo[1].role == "assistant" &&
                    asr.isNotBlank() && norm(lastTwo[0].text) == norm(asr) &&
                    System.currentTimeMillis() - lastTwo[1].ts < 30_000L
                if (sameTurn && answer.isNotBlank()) {
                    val prev = lastTwo[1].text
                    // 整段重复（同一轮被二次下发）直接吞掉；真是新段落才拼接
                    if (norm(answer) != norm(prev)) {
                        val merged = if (norm(answer).startsWith(norm(prev))) answer
                        else prev.trimEnd() + "\n" + answer.trimStart()
                        sessions.updateLastAssistant(sid, merged)
                    }
                    return@withLock
                }
                val hadImage = imagePaths.isNotEmpty()
                val curSettings = repo.settings.firstOrNull() ?: AiSettings()
                val live = voiceprintStore.liveSpeaker.value
                val freshLive = live != null && (System.currentTimeMillis() - live.updatedAt <= 20_000L)
                val turnRole = if (curSettings.speakerIdEnabled && freshLive && !live?.speakerId.isNullOrBlank()) {
                    voiceprintStore.resolveRole(live!!.speakerId, live.speakerName)
                } else {
                    duplexRole
                }
                val speakerLabel = resolveSpeakerBadge(
                    isVoiceInput = true,
                    settingsValue = curSettings,
                    roleOverride = turnRole,
                )
                sessions.appendMessage(
                    sid,
                    SessionMessage(
                        role = "user",
                        text = asr.ifBlank { if (hadImage) "（看看这个）" else "（语音）" },
                        hadImage = hadImage,
                        imagePaths = imagePaths,
                        ts = System.currentTimeMillis(),
                        speakerName = speakerLabel,
                        ownerId = turnRole.id,
                        ownerName = turnRole.name,
                    ),
                )
                if (answer.isNotBlank()) {
                    sessions.appendMessage(
                        sid,
                        SessionMessage(
                            role = "assistant",
                            text = answer,
                            ts = System.currentTimeMillis(),
                            fromDuplexCall = true,
                        ),
                    )
                }
            }
        }
    }

    /** 豆包通话开工配置用：当前会话转 OutMessage（DuplexCallSetup 裁成成对 QA 注入记忆） */
    fun duplexHistory(sid: String?): List<OutMessage> =
        sessions.get(sid)?.messages.orEmpty()
            .filter { (it.role == "user" || it.role == "assistant") && it.text.isNotBlank() }
            .map { OutMessage(role = it.role, text = it.toChatText()) }

    /** 通话中 FC 工具带回的地图卡，挂到当前会话最后一条回答上 */
    fun attachDuplexMapCard(card: com.lvyoubao.app.data.MapCardData) {
        viewModelScope.launch {
            val sid = duplexSessionId ?: sessions.currentSessionId.firstOrNull() ?: return@launch
            sessions.attachMapCard(sid, card)
        }
    }

    /** 通话落库后触发：通话也是会话，攒够新 user 消息就总结进长期画像（与文本聊天同口径） */
    fun summarizeCallTurns() {
        viewModelScope.launch {
            val sid = duplexSessionId ?: sessions.currentSessionId.firstOrNull() ?: return@launch
            maybeSummarizeSession(sid, repo.settings.firstOrNull() ?: AiSettings())
        }
    }

    // ---------- 语音识别后自动发送（设置 asrAutoSendSeconds：-1 关 /0 立即 /1/3/5 秒） ----------
    // 取消路径：点输入框（聚焦）、手动编辑草稿、清空、再次按住说话、手动/自动发送本身。

    private var autoSendJob: Job? = null

    /** 倒计时剩余秒数；null=没在倒计时（界面显示「N 秒后自动发送」） */
    private val _autoSendCountdown = MutableStateFlow<Int?>(null)
    val autoSendCountdown: StateFlow<Int?> = _autoSendCountdown.asStateFlow()

    /** 取消自动发送：任何用户介入（点输入框/打字/再按住/清空/手动发送）都走这里 */
    fun cancelAutoSend() {
        autoSendJob?.cancel()
        autoSendJob = null
        _autoSendCountdown.value = null
    }

    /**
     * 每段语音落定后（重新）调度：先等 AI 纠错结束（纠错中发送本来就禁用，最多等 10 秒兜底），
     * 再按设置倒数。倒计时里再来一段语音/用户点输入框，job 被取消重来。
     */
    private fun scheduleAutoSendAfterVoice() {
        autoSendJob?.cancel()
        autoSendJob = viewModelScope.launch {
            val delaySec = repo.settings.firstOrNull()?.asrAutoSendSeconds ?: -1
            if (delaySec < 0) return@launch   // 关闭（默认）：什么都不做
            var waited = 0
            // polishInFlight 在纠错协程启动那一刻就同步置位（viewModelScope 是 Main.immediate），
            // 只看 polishing 会漏掉「纠错刚起步还没来得及标 polishing」的窗口
            while ((polishInFlight.get() || _ui.value.polishing) && waited < 10_000) {
                delay(200)
                waited += 200
            }
            if (polishInFlight.get() || _ui.value.polishing) return@launch   // 纠错卡了 10 秒（极端网络），放弃自动发送
            if (delaySec > 0) {
                for (i in delaySec downTo 1) {
                    _autoSendCountdown.value = i
                    delay(1_000)
                }
            }
            _autoSendCountdown.value = null
            autoSendJob = null
            send(appContext)
        }
    }

    private val polishInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var polishJob: Job? = null

    /** 在途回答的发送协程：免按通话打断时取消（半截答案不落库），send() 里赋值 */
    private var sendJob: Job? = null

    /** 语音稿版本（本地热词纠完、AI 未动时的整段草稿）：发送时与用户认可稿对比，喂纠错飞轮 */
    private var lastVoiceText: String? = null
    /** 用户是否在语音识别之后亲自手动编辑过草稿（只有用户亲手改的才被视为黄金样本存入纠错飞轮） */
    private var userEverEditedQuestion = false

    /**
     * AI 智能纠错：结合最近对话与记忆画像修语音稿的识别错误（同音字、数字混写、断句粘连）。
     * 约束极其严格，宁可不改、不可改错：
     * - 只在语音入口触发（手动输入永不触碰）；纠错期间 UiState.polishing=true，发送被禁用，
     *   改完自动回填输入框，杜绝「发出去的还是错的」；
     * - 8 秒超时兜底（网络差就保留本地热词结果，放行发送）；
     * - 机械护栏：纠正稿长度必须与原稿基本一致、原文的词基本都还在——防 AI 把问题改写成回答
     *   或夹带无关内容；用户已手动改动/已发送则不覆盖。
     */
    private fun polishDraftWithAi() {
        val job = viewModelScope.launch {
            if (!polishInFlight.compareAndSet(false, true)) return@launch
            try {
                val rawSettings = repo.settings.firstOrNull() ?: return@launch
                val settingsValue = rawSettings.resolveLlmSettings(rawSettings.voiceLlmModel)
                val draft = _ui.value.question
                if (draft.length < 4) return@launch
                _ui.update { it.copy(polishing = true) }
                val recent = currentSessionId.value
                    ?.let { sessions.get(it) }
                    ?.messages
                    ?.takeLast(6)
                    ?.joinToString("\n") { m ->
                        (if (m.role == "user") voiceprintStore.activeRole.value.name else "助手") + "：" + m.text.take(80)
                    }
                    .orEmpty()
                val facts = memory.profileFacts(voiceprintStore.activeRole.value.id).take(8).joinToString("；")
                val polished = VoicePolish.correct(
                    settings = settingsValue,
                    draft = draft,
                    recent = recent,
                    facts = facts,
                    dialectOverride = rawSettings.effectiveVoiceDialect(),
                ) ?: return@launch
                // 用户没动过输入框、也还没发送才回填；动过就尊重用户的版本
                if (_ui.value.question == draft && !_ui.value.sending) {
                    _ui.update { it.copy(question = polished) }
                }
            } finally {
                polishInFlight.set(false)
                _ui.update { it.copy(polishing = false) }
            }
        }
        polishJob = job
        job.invokeOnCompletion { if (polishJob === job) polishJob = null }
    }

    private fun String.trimMatching(vararg quotes: Char): String {
        var t = trim()
        for (q in quotes) {
            if (t.length >= 2 && t.first() == q && t.last() == q) t = t.substring(1, t.length - 1).trim()
        }
        return t
    }

    /** 清空草稿（语音/拍照重新开始） */
    fun clearQuestion() {
        cancelAutoSend()
        userEverEditedQuestion = false
        lastVoiceText = null
        hasVoiceInputInDraft = false
        _ui.update { it.copy(question = "") }
    }

    // ---------- 用户消息的编辑/重发 ----------
    // 编辑：撤回这条及其后的所有消息，文本与图片回到输入框，改完再发；
    // 重发：撤回后原样再问一遍（对坏答案/空卡片最直接的补救）。

    /** 把已发送消息恢复成草稿：文本回输入框，带过的图从落盘文件恢复成附件 */
    private fun restoreToDraft(message: SessionMessage) {
        val restored = message.imagePaths.mapNotNull { path ->
            val dataUrl = imageFileToDataUrl(path) ?: return@mapNotNull null
            PendingAttachment(
                name = File(path).name,
                isImage = true,
                dataUrl = dataUrl,
                localPath = path,
            )
        }
        lastVoiceText = null
        _ui.update { it.copy(question = message.text, attachments = restored, error = null) }
    }

    fun editMessage(message: SessionMessage) {
        val state = _ui.value
        if (state.sending || state.polishing) return
        val sid = currentSessionId.value ?: return
        viewModelScope.launch {
            syncRoleFromSession(sid)
            sessions.truncateFrom(sid, message.ts)
            restoreToDraft(message)
        }
    }

    fun resendMessage(context: Context, message: SessionMessage) {
        val state = _ui.value
        if (state.sending || state.polishing) return
        val sid = currentSessionId.value ?: return
        viewModelScope.launch {
            syncRoleFromSession(sid)
            sessions.truncateFrom(sid, message.ts)
            restoreToDraft(message)
            send(context)
        }
    }

    /** 语音识别不支持等瞬时提示，走统一 error 条展示 */
    fun setTransientError(message: String) = _ui.update { it.copy(error = message) }

    fun addAttachment(attachment: PendingAttachment) =
        _ui.update { it.copy(attachments = it.attachments + attachment) }

    fun removeAttachment(attachment: PendingAttachment) =
        _ui.update { it.copy(attachments = it.attachments - attachment) }

    fun setThinking(value: Boolean) = updateSettings { it.copy(thinking = value) }

    fun setSearchEnabled(value: Boolean) = updateSettings { it.copy(searchEnabled = value) }

    /** 顶部「自动播报」开关：打开后每条新回答自动朗读 */
    fun setAutoSpeak(value: Boolean) = updateSettings { it.copy(autoSpeak = value) }

    // ---------- 边生成边播（普通模式 / 大字模式）----------
    // 与灵动模式同一条流水线：AI 一开始吐字就按句切、首句流式秒播。
    // 开关（自动朗读 / 通话中）由界面告知，这里只管「什么时候开始出声」。
    //
    // 必须 @Volatile + 锁内创建：onAnswer 是 OkHttp 读线程回调的，`liveTts ?: LiveTtsSession()`
    // 不是原子操作——两个线程都看到 null 各建一个，第二个的 startStreamSession() 会把第一个的
    // 代次顶掉，两个会话全废（一个合成好了播不出去、一个没人喂 firstPiece），
    // 最后 spoke=false 退化成「等全文完成再整段朗读」，白等 6 秒。
    // 真机日志实证：LiveTts 三段全走了文件链、首句流式日志缺失、speak 启动与全文完成同毫秒。
    @Volatile
    private var liveTts: LiveTtsSession? = null
    private val liveTtsLock = Any()

    /** 取当前播报会话，没有就在锁内建一个（保证同一轮只有一个会话、一个代次） */
    private fun liveTtsOrCreate(): LiveTtsSession = synchronized(liveTtsLock) {
        liveTts ?: LiveTtsSession(appContext).also {
            // 第一声真的出来时立刻置位：极短回答可能在 AI 结束时还没起播，
            // 界面那边靠这个状态判断「已接手」，别整段再读一遍
            it.onFirstSound = { _speech.value = Speech.STREAMING }
            liveTts = it
            _speech.value = Speech.PENDING
        }
    }

    /** 摘下当前播报会话（不取消，由调用方决定 cancel 还是 finish） */
    private fun takeLiveTts(): LiveTtsSession? = synchronized(liveTtsLock) {
        liveTts.also { liveTts = null }
    }

    /** 取消并清空当前播报会话（打断 / 重试 / 离开页面） */
    private fun cancelLiveTts() {
        val live = takeLiveTts()
        live?.cancel()
    }

    /**
     * 这一轮回答的播报状态，界面据此决定要不要整段兜底：
     *  NONE      = 这轮不播（自动朗读关着）
     *  PENDING   = 流式播报在跑，还没出声
     *  STREAMING = 已经出声 → 界面不要再整段读
     *  FALLBACK  = 首句彻底没出声 → 界面整段朗读兜底
     */
    enum class Speech { NONE, PENDING, STREAMING, FALLBACK }

    private val _speech = MutableStateFlow(Speech.NONE)
    val speechState: StateFlow<Speech> = _speech.asStateFlow()

    @Volatile
    private var liveSpeakEnabled = false

    /** 界面告诉 VM：这次回答要不要出声（自动朗读开着，或正在通话） */
    fun setLiveSpeakEnabled(on: Boolean) {
        liveSpeakEnabled = on
    }

    private fun updateSettings(transform: (AiSettings) -> AiSettings) {
        viewModelScope.launch { repo.save(transform(settings.value)) }
    }

    fun send(
        context: Context,
        directQuestion: String? = null,
        voiceTurn: Boolean = false,
        isCallTurn: Boolean = false,
    ) {
        // 发送即停倒计时（自动发送路径到这里时 job 已自己置空，不会误杀正在执行的协程）
        if (directQuestion == null) {
            autoSendJob?.cancel()
            autoSendJob = null
            _autoSendCountdown.value = null
        }
        val state = _ui.value
        val question = (directQuestion ?: state.question).trim()
        val attachmentsForSend = if (directQuestion == null) state.attachments else emptyList()
        // 用户主动点发送时不再让「智能纠错」拖住：取消在途纠错，直接用当前输入框里的稿子发。
        // 用户想等纠错可以等它自动回填；急着问就直接发——发送权永远优先于后台润色。
        if (directQuestion == null && state.polishing) {
            polishJob?.cancel()
            polishJob = null
            polishInFlight.set(false)
            _ui.update { it.copy(polishing = false) }
        }
        if ((question.isBlank() && attachmentsForSend.isEmpty()) || state.sending) return

        val isVoiceInput = voiceTurn || isCallTurn || (directQuestion == null && hasVoiceInputInDraft)
        if (directQuestion == null) {
            hasVoiceInputInDraft = false
            // 纠错飞轮：语音稿版本 vs 用户【亲自手动修改认可】的发送稿——
            // 差异就是识别错在哪，成对记下来，下次 AI 纠错时注入提示词直接照改；
            // 只有用户亲手改过的才记，如果是 AI 自动纠错回填或者用户没动过，绝不能记入飞轮，防止 AI 幻觉反向投毒！
            val voiceVersion = lastVoiceText
            lastVoiceText = null
            val wasUserManualEdit = userEverEditedQuestion
            userEverEditedQuestion = false
            if (wasUserManualEdit && voiceVersion != null && question.isNotBlank() && voiceVersion.trim() != question) {
                runCatching { HotwordCorrector.learnFix(context, voiceVersion, question) }
            }
        }

        val turnId = ++activeReplyTurnId
        kidQuizStartJob?.cancel()
        kidQuizStartJob = null

        sendJob = viewModelScope.launch {
            _ui.update { it.copy(sending = true, error = null) }

            val rawSettings = repo.settings.firstOrNull() ?: AiSettings()
            if (attachmentsForSend.isEmpty() && question.isNotBlank() &&
                consumeKidAnswerText(context, question, settingsValue = rawSettings)
            ) {
                _ui.update {
                    if (directQuestion == null) it.copy(sending = false, question = "", error = null)
                    else it.copy(sending = false, error = null)
                }
                return@launch
            }

            val llmOverride = when {
                isCallTurn -> rawSettings.callLlmModel
                isVoiceInput -> rawSettings.voiceLlmModel
                else -> ""
            }
            val settingsValue = rawSettings.resolveLlmSettings(llmOverride)
            if (settingsValue.apiKey.isBlank()) {
                _ui.update { it.copy(sending = false, error = "还没有配置 API Key。点右上角设置，选好服务商（默认 DeepSeek）填入 Key 即可。") }
                return@launch
            }

            // 图片上限按供应商预设：DeepSeek 系纯文本模型直接提示，多模态超限自动截断前 N 张
            val preset = presetById(settingsValue.presetId)
            val pickedImages = attachmentsForSend.filter { it.isImage }
            if (pickedImages.isNotEmpty() && preset.maxImages == 0) {
                _ui.update {
                    it.copy(
                        sending = false,
                        error = "当前服务商（${preset.label}）的模型不支持看图：去掉图片再发，或在设置里换智谱 GLM / 通义千问等多模态模型",
                    )
                }
                return@launch
            }
            val imageAttachments = if (pickedImages.size > preset.maxImages) {
                _ui.update { it.copy(error = "${preset.label}的模型一次最多 ${preset.maxImages} 张图，已只用前 ${preset.maxImages} 张") }
                pickedImages.take(preset.maxImages)
            } else pickedImages

            // 角色 → 会话：历史、滚动摘要、当前消息流都是这个人的；声纹命中/手动切换后在这里落到对应会话
            val role = voiceprintStore.activeRole.value
            val sessionId = ensureSessionForRole(role)

            val now = System.currentTimeMillis()
            val hadImage = imageAttachments.isNotEmpty()
            val textFiles = attachmentsForSend.filter { !it.isImage }
            val displayText = question.ifBlank {
                if (hadImage) "（看看这个）" else "（附件）"
            }
            val sentImagePaths = imageAttachments.mapNotNull { it.localPath }
            // 会话归属就是当前角色；开启声纹或配置机主后在卡片上清晰展示说话人身份
            val currentSpeaker = resolveSpeakerBadge(
                isVoiceInput = voiceTurn || isCallTurn,
                settingsValue = rawSettings,
                roleOverride = role,
            )
            sessions.appendMessage(
                sessionId,
                SessionMessage(
                    role = "user",
                    text = displayText,
                    hadImage = hadImage,
                    imagePaths = sentImagePaths,
                    ts = now,
                    speakerName = currentSpeaker,
                    ownerId = role.id,
                    ownerName = role.name,
                ),
            )

            val clearDraftUi: (UiState) -> UiState = { s ->
                if (directQuestion == null) s.copy(sending = false, question = "", attachments = emptyList(), error = null)
                else s.copy(sending = false, error = null)
            }

            // 口头声纹身份指令（「记住我的声音，我是爸爸」「我是谁」）：本地完成并语音确认
            if (imageAttachments.isEmpty() && textFiles.isEmpty()) {
                val speakerReply = speakerRecognizer.handleVoiceCommand(question, rawSettings.speakerIdEnabled)
                if (speakerReply != null) {
                    val willSpeak = liveSpeakEnabled || rawSettings.autoSpeak
                    if (willSpeak) _speech.value = Speech.STREAMING
                    sessions.appendMessage(
                        sessionId,
                        SessionMessage(role = "assistant", text = speakerReply, ts = System.currentTimeMillis()),
                    )
                    _ui.update(clearDraftUi)
                    if (willSpeak) TtsPlayer.speak(context, speakerReply)
                    return@launch
                }
            }

            // 本地快路与本机动作统一路由（时间/日期/电量/音量/计时闹钟/记事/查记忆/机器人动作）：
            // 三种模式共用同一套 LocalCommandRouter，不再普通/大字走模型干等或不支持本地指令
            if (imageAttachments.isEmpty() && textFiles.isEmpty()) {
                when (
                    val local = LocalCommandRouter.tryHandle(
                        context = context,
                        settings = settingsValue,
                        text = question,
                        noteStore = noteStore,
                        memoryStore = memory,
                        roleId = role.id,
                        roleName = role.name,
                        isContinuousActive = isCallTurn || classicCallActive,
                    )
                ) {
                    is LocalCommandRouter.Outcome.Replied -> {
                        val willSpeak = (liveSpeakEnabled || rawSettings.autoSpeak) && local.shouldSpeak && local.hanzi == null
                        if (willSpeak) _speech.value = Speech.STREAMING
                        sessions.appendMessage(
                            sessionId,
                            SessionMessage(
                                role = "assistant",
                                text = local.displayText,
                                // 笔顺回答的播报稿是逐笔念的，和屏幕上的短提示不同；持久化后「朗读」可重播
                                speechText = if (local.hanzi != null) local.spokenText.takeIf { it != local.displayText } else null,
                                hanziCard = local.hanzi,
                                ts = System.currentTimeMillis(),
                            ),
                        )
                        _ui.update(clearDraftUi)
                        if (willSpeak) {
                            TtsPlayer.speak(context, local.spokenText)
                        }
                        if (local.hanzi == null) {
                            scheduleKidQuizAfterPlayback(
                                turnId = turnId,
                                context = context,
                                settingsValue = rawSettings,
                                live = null,
                                waitedFallback = false,
                                allowSpeakQuiz = classicCallActive || rawSettings.autoSpeak,
                            )
                        }
                        return@launch
                    }
                    is LocalCommandRouter.Outcome.StopConversationRequested -> {
                        val willSpeak = liveSpeakEnabled || rawSettings.autoSpeak
                        if (willSpeak) _speech.value = Speech.STREAMING
                        sessions.appendMessage(
                            sessionId,
                            SessionMessage(role = "assistant", text = local.replyText, ts = System.currentTimeMillis()),
                        )
                        _ui.update(clearDraftUi)
                        if (willSpeak) {
                            TtsPlayer.speak(context, local.replyText)
                        }
                        if (isCallTurn || classicCallActive) {
                            if (willSpeak) TtsPlayer.awaitIdle(5_000L)
                            if (classicCallActive) _classicCallHangUp.tryEmit(Unit)
                        }
                        return@launch
                    }
                    is LocalCommandRouter.Outcome.LookRequested -> {
                        val lookResult = captureLookForChat(
                            context = context,
                            sessionId = sessionId,
                            userAsk = local.userAsk,
                            settingsValue = settingsValue,
                            rawSettings = rawSettings,
                            turnId = turnId,
                            clearDraft = directQuestion == null,
                        )
                        if (!lookResult) return@launch
                        // 若已抓拍成功，lookImageData 与提示会注入后续流程；下方继续或直接返回
                        return@launch
                    }
                    LocalCommandRouter.Outcome.NotHandled -> Unit
                }
            }

            // 只有天气/附近/路线这类真要位置的问题才等一次新鲜定位（最长 1.2 秒）；
            // 普通问题用 O(1) 的缓存位置直接放行，后台顺便预热，绝不再为每句话白等 8 秒。
            val wantsWeather = WEATHER_INTENT.containsMatchIn(question)
            val wantsPlace = wantsWeather || PLACE_INTENT.containsMatchIn(question)
            var place: LocationContext.Place? = LocationContext.current(context)
            if (wantsPlace) {
                place = withTimeoutOrNull(1_600L) {
                    LocationContext.fresh(context, timeoutMs = 1_200)
                } ?: place
            } else {
                LocationContext.prewarm(context)
            }
            // 组装上下文：位置 + 本地记忆（个人飞轮）
            val contextBlock = buildString {
                appendLine("【当前情境】")
                // 历法精确数据：北京时间/当地时区/农历/节气（到秒）/时辰起止/节日本地推算——大模型口算不可靠
                val calendarBlock = CalendarContext.block()
                if (calendarBlock != null) {
                    appendLine(calendarBlock)
                } else {
                    appendLine("时间：" + SimpleDateFormat("yyyy-MM-dd HH:mm EEEE", Locale.CHINA).format(Date()))
                }
                if (place != null) {
                    appendLine("位置：${place!!.description}")
                } else if (!LocationContext.hasPermission(context)) {
                    appendLine("位置：未授权定位（不要假设用户位置，答不了就问）")
                } else {
                    appendLine("位置：暂时没有可用的定位（不要假设用户位置，答不了就问）")
                }
                val home = settingsValue.homeAddress.trim()
                if (home.isNotBlank()) {
                    appendLine()
                    appendLine("【常用地址】家的地址：$home")
                    appendLine("用户问回家/回家的路怎么走时，目的地就是它：map 字段 type=route、destination 填这个地址、origin 留空（=当前位置），answer 一句话报距离和预计时间；绝不要反问回哪，也不要联想成歌名/游戏/影视。")
                }
                val profileBlock = memory.profileContext(role.id, role.name)
                if (profileBlock.isNotBlank()) {
                    appendLine()
                    append(profileBlock)
                }
                // 画像已整体注入，此处排除 PROFILE 避免同一条记忆在 Prompt 里重复出现两次
                val memoryBlock = memory.relevantContext(
                    query = question,
                    ownerId = role.id,
                    ownerName = role.name,
                    excludeKinds = setOf(MemoryStore.MemoryEntry.PROFILE),
                )
                if (memoryBlock.isNotBlank()) {
                    appendLine()
                    append(memoryBlock)
                }
                // 人物关系档案始终让 AI 知道（含「未登记的按陌生人」规则），不依赖声纹识别开关
                val relationBlock = voiceprintStore.relationshipContextBlock()
                if (relationBlock.isNotBlank()) {
                    appendLine()
                    append(relationBlock)
                }
                // 每轮都明确告诉模型「现在在和谁说话、下面的记忆属于谁」——不再依赖声纹开关或过期 live 状态
                appendLine()
                append(voiceprintStore.roleContextBlock(role.id, role.name))
            }

            val userText = buildString {
                append(question)
                textFiles.forEach { f ->
                    append("\n\n【附件：${f.name}】\n${f.textContent ?: "（无法读取该文件内容）"}")
                }
                if (hadImage && question.isBlank()) append("（请结合图片回答）")
            }

            // 历史轮次带上下文：按字符预算从最新往旧连续装（selectHistory），不再固定条数——
            // 短问答能带近百轮，长文本自动少带；预算外部分由滚动摘要压缩兜底。图片只在发送
            // 那一轮可见的教训保留：最近一轮带图的消息把落盘的压缩图随历史重发（最多 2 张，
            // 控制视觉请求体积）；更早的带图轮次补一句文字标注，免得模型误以为还看得见图
            val allMsgs = sessions.get(sessionId)?.messages ?: emptyList()
            val selection = selectHistory(allMsgs.dropLast(1), HISTORY_CHAR_BUDGET)
            val historyMessages = selection.kept
            val lastImageTurn = historyMessages.lastOrNull { it.role == "user" && it.imagePaths.isNotEmpty() }
            val history = historyMessages.map { m ->
                val fullText = m.toChatText()
                when {
                    m === lastImageTurn -> OutMessage(
                        role = m.role,
                        text = fullText,
                        images = m.imagePaths.take(2).mapNotNull { imageFileToDataUrl(it) },
                    )
                    m.role == "user" && m.imagePaths.isNotEmpty() ->
                        OutMessage(role = m.role, text = fullText + "\n（该轮用户发过图片，图片内容本轮未携带）")
                    else -> OutMessage(role = m.role, text = fullText)
                }
            }
            // 长会话滚动摘要：预算装不下的更早对话，由 AI 在上一轮回答后提前浓缩并持久化——
            // 杀进程/重启后依然有效，不会出现断崖式失忆
            val droppedCount = selection.droppedCount
            val sessionObj = sessions.get(sessionId)
            val summaryBlock = sessionObj
                ?.takeIf { droppedCount > 0 && it.summaryDroppedCount >= droppedCount && it.summaryText.isNotBlank() }
                ?.summaryText
                ?.let {
                    listOf(
                        OutMessage(
                            "system",
                            "【本会话更早内容的摘要】（这段发生在本轮携带的对话记录之前，用于延续话题）\n$it",
                        ),
                    )
                }
                ?: emptyList()

            // 天气类问题强制走专业数据源（Open-Meteo 数值预报），AI 只负责总结，不再依赖联网搜索。
            // 位置：先吃缓存（0ms），没有再定位 ≤1.2 秒；没授权定位也能走 IP 反查，别把天气整条堵死。
            // 预报本身在 WeatherClient 里有 10 分钟缓存——Open-Meteo 在境外，跨境查一次要一两秒。
            var weatherBlock: String? = null
            if (wantsWeather) {
                runCatching {
                    // 复用上面按位置意图拿到的新鲜定位，不再串行等第二次
                    val here = place
                    if (here != null) {
                        val fc = withContext(Dispatchers.IO) {
                            runCatching {
                                WeatherClient.forecast(
                                    here.lon,
                                    here.lat,
                                    amapKey = settingsValue.amapKey,
                                    cityHint = here.description,
                                )
                            }.getOrNull()
                        }.orEmpty()
                        if (fc.isNotBlank()) {
                            weatherBlock = buildString {
                                appendLine("【气象数据 · Open-Meteo 数值预报（更新于 " +
                                    SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date()) + "）】")
                                appendLine("位置：${here.description}")
                                append(fc)
                                appendLine()
                                append("回答天气类问题必须以上述数据为准：直接说哪天转晴/下雨、温度区间、降水概率；数据里没有的就明说，不要再去搜索。")
                            }
                        }
                    }
                }
            }

            val reminderMsg = if (settingsValue.presetId == "deepseek") {
                // 官方文档：latest_reminder 必须紧挨在它所属的 user 消息之前（放在 messages[0] 会 400：
                // a message with role 'latest_reminder' must be immediately followed by a message with role 'user'）
                val now = Date()
                val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(now)
                val weekStr = SimpleDateFormat("EEEE", Locale.CHINA).format(now)
                // 用本次上下文已解析的定位描述（缓存命中 0ms），不在组装提示词时再调 Geocoder
                val locDesc = place?.description?.ifBlank { "中国" } ?: "中国"
                // DeepSeek 契约头 <date>,<weekday>,<location>,<platform>,<language>：
                // platform 只认 App/Web（"Android" 被服务端 400 拒绝）；location 含逗号会把
                // 5 字段挤成 6 字段（描述里"坐标 114.70, 23.74"），逗号一律换成空格
                val locSafe = locDesc.replace(",", " ").replace("，", " ")
                OutMessage("latest_reminder", "$dateStr,$weekStr,$locSafe,App,中文")
            } else null

            val latestFatigue = observationStore.samples.value.lastOrNull()
            val travelCtxPrompt = com.lvyoubao.app.data.TravelContextProfile.buildContextPrompt(
                settings = settingsValue,
                fatigueScore = latestFatigue?.score ?: -1,
                fatigueBandLabel = latestFatigue?.band,
            )

            val payload = listOfNotNull(
                OutMessage("system", AiClient.SYSTEM_PROMPT),
                // 回答详略档（设置页：简洁/中等/详尽），优先级高于基础提示词里的长度要求
                OutMessage("system", AiClient.answerStyleRule(settingsValue.answerStyle)),
                // 群体情境层 + 推荐多样性（结合真实疲劳积分加权建议）
                OutMessage("system", travelCtxPrompt),
                // 经典串行通话期间注入简短口语规范，对齐豆包实时对话手感
                if (isCallTurn) OutMessage("system", AiClient.voiceCallRule()) else null,
                // 联网能力声明（DeepSeek 官方+联网开）：不声明的话模型不知道自己有服务端检索工具，会自称"无法联网"
                AiClient.webSearchRule(settingsValue)?.let { OutMessage("system", it) },
                OutMessage("system", contextBlock),
            ) + (weatherBlock?.let { listOf(OutMessage("system", it)) } ?: emptyList()) + summaryBlock + history + listOfNotNull(reminderMsg) + listOf(
                OutMessage(
                    role = "user",
                    text = userText,
                    images = imageAttachments.mapNotNull { it.dataUrl },
                ),
            )

            // 经典串行通话优先首字低延迟：屏蔽耗时的深度思考链
            val effectiveThinking = if (isCallTurn) false else settingsValue.thinking

            // 先把 TTS 主机的连接预热上：模型出首字的这一两秒里顺带完成 TLS，
            // 首句切出来时 WSS 握手已经不需要再等
            if (liveSpeakEnabled) EdgeTts.warmUp()

            // 工具层捕获的地图卡（问路线/地点时由 get_route / search_poi 带回）
            val mapCards = java.util.Collections.synchronizedList(mutableListOf<MapCardData>())

            _stream.value = StreamState()
            // 边生成边播：回答要不要出声由界面决定（自动朗读开关 / 通话中），
            // 但**什么时候开始出声**归这里管——老链路是「整段回答落地才开始整段合成」，
            // 普通模式和大字模式因此比灵动模式慢好几秒，同一个应用两套手感。
            cancelLiveTts()
            _speech.value = Speech.NONE
            AiClient(settingsValue).chat(
                messages = payload,
                thinking = effectiveThinking,
                searchEnabled = settingsValue.searchEnabled,
                // 官方文档：title 只在会话第一次请求开启（每次开会让回答结束后最多再等 5 秒）
                requestTitle = payload.count { it.role == "user" } <= 1,
                toolExecutor = { name, args ->
                    AppTools.execute(context, settingsValue, name, args) { card -> mapCards.add(card) }
                },
                onAnswer = { d ->
                    // 切角色/切会话/被打断后 activeReplyTurnId 已变：阻塞 IO 迟到的旧回调一律不接收，
                    // 否则会把旧角色的回答重新显示/念出来（并喂进新角色的播报会话）。
                    if (turnId == activeReplyTurnId) {
                        _stream.update { cur -> val s = cur ?: StreamState(); s.copy(answer = s.answer + d) }
                        // 要出声的话：这一段刚吐出来的字顺带喂给播报流水线，凑够一句就先开口
                        if (liveSpeakEnabled && d.isNotBlank()) {
                            liveTtsOrCreate().feed(d)
                        }
                    }
                },
                // 思考链展示清洗：模型在 reasoning_content 里也会"演练"工具调用（XML 标签逐字到达），
                // 原样上屏就是一坨代码——剥掉成对块、藏住未闭合的半截，普通思考内容不受影响
                onReasoning = { d ->
                    if (turnId == activeReplyTurnId) {
                        _stream.update { cur ->
                            val s = cur ?: StreamState()
                            s.copy(reasoning = AiClient.stripReasoningDisplay(s.reasoning + d))
                        }
                    }
                },
                // 退化输出自动重试时复位流式卡：重试的内容从头累积，不和上一轮的垃圾拼在一起
                onRetry = {
                    if (turnId == activeReplyTurnId) {
                        _stream.value = StreamState()
                        cancelLiveTts()
                        _speech.value = Speech.NONE
                    }
                },
                onTitle = { title ->
                    viewModelScope.launch {
                        sessions.updateTitle(sessionId, title)
                    }
                },
            ).fold(
                onSuccess = { reply ->
                    if (turnId == activeReplyTurnId) {
                        // 地图卡三级来源：工具捕获 > AI 输出的地图意图 > 关键词兜底
                        val mapCard = mapCards.lastOrNull()
                            ?: reply.map?.let { buildMapCardFromIntent(context, settingsValue, it) }
                            ?: buildFallbackPlaceCard(context, settingsValue, question)
                        sessions.appendMessage(
                            sessionId,
                            SessionMessage(
                                role = "assistant",
                                text = reply.answer,
                                steps = reply.steps,
                                action = reply.action,
                                // 兜底提示语本身不该再被规则校验挑刺（「没带数字」）
                                violations = if (reply.answer == AiClient.DEGENERATE_ANSWER) emptyList() else RuleValidator.validate(reply),
                                mapCard = mapCard,
                                ts = System.currentTimeMillis(),
                            ),
                        )
                        _stream.value = null
                        _ui.update(clearDraftUi)
                        // 播报收尾：等整段流式/兜底播报与音轨彻底排空后再协调「边聊边学」出题，严防抢弹中断播报
                        val live = takeLiveTts()
                        live?.finish()
                        if (live == null) {
                            _speech.value = Speech.NONE
                        }
                        scheduleKidQuizAfterPlayback(
                            turnId = turnId,
                            context = context,
                            settingsValue = rawSettings,
                            live = live,
                            waitedFallback = live != null && liveSpeakEnabled,
                            allowSpeakQuiz = classicCallActive || rawSettings.autoSpeak,
                        )
                        maybeSummarizeSession(sessionId, settingsValue)
                        refreshSessionSummary(sessionId, settingsValue)
                    }
                },
                onFailure = { e ->
                    if (turnId == activeReplyTurnId) {
                        cancelLiveTts()
                        _speech.value = Speech.NONE
                        _stream.value = null
                        _ui.update { it.copy(sending = false, error = e.message ?: "请求失败") }
                    }
                },
            )
        }
    }

    /** 当前角色 → 其会话：当前会话属于这个角色就不动；否则续上该角色最近的会话，没有就新建 */
    private suspend fun ensureSessionForRole(role: SpeakerRole): String = roleSessionMutex.withLock {
        // 以 DataStore 的当前会话为准（setCurrent 挂起直到写入完成），不用可能慢一帧的 stateIn 缓存
        val cur = runCatching { repo.currentSessionId.firstOrNull() }.getOrNull()
        RoleConversations.ensureSession(sessions, role, cur)
    }

    /** 手动选择对话对象（机主 / 某位声纹成员）：立刻显示这个人的历史并续上他的会话 */
    fun selectRole(roleId: String) {
        // activeRole 收集器会同步切换会话（含串行锁）
        voiceprintStore.selectRole(roleId)
    }

    fun newSession(onReady: (String) -> Unit = {}) {
        viewModelScope.launch {
            // 会话收尾：把还没总结过的内容补进画像，再开新会话
            currentSessionId.value?.let {
                maybeSummarizeSession(it, repo.settings.firstOrNull() ?: AiSettings(), force = true)
            }
            val role = voiceprintStore.activeRole.value
            onReady(sessions.create(role.id, role.name).id)
        }
    }

    fun switchSession(id: String, onReady: () -> Unit = {}) {
        viewModelScope.launch {
            val oldSid = currentSessionId.value
            sessions.setCurrent(id)
            // 打开别人的会话 = 切换当前对话对象；之后新问题归这个人，历史/记忆跟随该角色
            sessions.get(id)?.let { s ->
                if (sessions.get(oldSid)?.ownerId != s.ownerId && (_ui.value.sending || _stream.value != null)) {
                    // 切到另一个角色的会话：旧角色的在途回答不显示在这个人的页面上
                    stopAnswering()
                }
                if (voiceprintStore.activeRole.value.id != s.ownerId) {
                    // fallbackName 让已删除成员的旧会话仍保持自己的归档角色，不会被当成机主的
                    voiceprintStore.selectRole(s.ownerId, s.ownerName)
                }
            }
            onReady()
        }
    }

    /** 编辑/重发前把「当前对话对象」对齐到这条消息所在会话的角色，避免改机主的问题却发进别人的会话 */
    private suspend fun syncRoleFromSession(sessionId: String) {
        val s = sessions.get(sessionId) ?: return
        if (voiceprintStore.activeRole.value.id != s.ownerId) {
            voiceprintStore.selectRole(s.ownerId, s.ownerName)
        }
    }

    fun deleteSession(id: String) {
        viewModelScope.launch { sessions.delete(id) }
    }

    /** 窗口选取结果：kept 为从新往旧的连续历史段（时间正序），droppedCount 为预算外条数（交滚动摘要兜底） */
    private data class HistorySelection(val kept: List<SessionMessage>, val droppedCount: Int)

    /**
     * 历史窗口选取：按字符预算从最新往旧连续装入，装不下为止（不再固定条数）。
     * 模型上下文再大（deepseek-flash 1M），请求体积也要封顶——长会话的费用与首字延迟才有上界。
     * 整条消息参与预算、不做条内截断（截断丢的恰恰是用户要的关键信息）；预算装不下的整条
     * 让位给更新的消息，交给滚动摘要兜底。prior 传「去掉当前用户消息后的历史」（发送侧）
     * 或全量（摘要预排侧），两条路径必须同源，口径漂移就会回到摘要永远对不上号的老坑
     */
    private fun selectHistory(prior: List<SessionMessage>, charBudget: Int): HistorySelection {
        if (prior.isEmpty()) return HistorySelection(emptyList(), 0)
        var used = 0
        var keptCount = 0
        for (m in prior.asReversed()) {
            val cost = m.toChatText().length + HISTORY_MSG_OVERHEAD_CHARS + m.imagePaths.size * HISTORY_IMAGE_COST_CHARS
            if (keptCount >= HISTORY_MIN_MESSAGES && used + cost > charBudget) break
            used += cost
            keptCount++
        }
        return HistorySelection(prior.takeLast(keptCount), prior.size - keptCount)
    }

    // ---------- 长会话增量递归摘要（补字符预算窗口外的上下文） ----------
    // 借鉴 Anthropic 与 MemGPT 递归摘要思路：交互间隙做「离线巩固」——每轮回答完在后台把
    // 预算外被截掉的对话浓缩成摘要并持久化，等下一轮用户提问时直接取现成的注入，不阻塞发送。
    // 支持增量递归（已有旧摘要 + 新滑出的对话 -> 更新摘要），杜绝跳过中段消息的信息黑洞。
    private val summaryInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 每轮回答完成后后台刷新摘要：增量递归摘要并持久化，预算外条数变了才重新生成 */
    private fun refreshSessionSummary(sessionId: String, settings: AiSettings) {
        if (settings.apiKey.isBlank()) return
        val currentSession = sessions.get(sessionId) ?: return
        val msgs = currentSession.messages
        val targetDropped = selectHistory(msgs, HISTORY_CHAR_BUDGET - HISTORY_NEXT_TURN_RESERVE_CHARS).droppedCount
        if (targetDropped < 2) return
        if (currentSession.summaryDroppedCount >= targetDropped && currentSession.summaryText.isNotBlank()) return
        if (!summaryInFlight.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val previousSummary = currentSession.summaryText
                val previousDropped = currentSession.summaryDroppedCount
                // 增量递归摘要：若已有上一轮摘要，将 [旧摘要 + 本次新滑出的对话] 结合浓缩，防止信息丢失；
                // 若首次摘要，则取前 targetDropped 条逐条浓缩
                val prompt = if (previousSummary.isNotBlank() && previousDropped in 1 until targetDropped) {
                    val newlyDropped = msgs.subList(previousDropped, targetDropped)
                    val newTranscript = newlyDropped.joinToString("\n") { m ->
                        (if (m.role == "user") "用户" else "助手") + "：" + m.toChatText().take(if (m.role == "user") 120 else 80)
                    }.take(3000)
                    buildString {
                        appendLine("【已有较早对话的摘要】")
                        appendLine(previousSummary)
                        appendLine()
                        appendLine("【新滑出窗口的较早对话】")
                        appendLine(newTranscript)
                        appendLine()
                        append(
                            "任务：将【已有较早对话的摘要】与【新滑出窗口的较早对话】合并，浓缩为一段新的连贯摘要（不超过 300 字）。" +
                                "必须保留：讨论过的主题、提到的专有名词与关键数字（地名/药名/人名/金额/时间）、已达成的结论、用户表达的偏好。" +
                                "只输出摘要本身，不回答问题、不解释。",
                        )
                    }
                } else {
                    val droppedMsgs = msgs.take(targetDropped)
                    // 会话开头 2 条 + 最近被截掉的消息，按时间正序覆盖
                    val corpus = if (droppedMsgs.size <= 32) droppedMsgs else (droppedMsgs.take(2) + droppedMsgs.takeLast(30)).distinctBy { it.ts }
                    val transcript = corpus.joinToString("\n") { m ->
                        (if (m.role == "user") "用户" else "助手") + "：" + m.toChatText().take(if (m.role == "user") 120 else 80)
                    }.take(4000)
                    buildString {
                        appendLine("【较早对话】")
                        appendLine(transcript)
                        append(
                            "任务：把上面这段较早的对话浓缩成一段摘要（不超过 200 字），必须保留：讨论过的主题、" +
                                "提到的专有名词与关键数字（地名/药名/人名/金额/时间）、已达成的结论、用户表达的偏好。" +
                                "只输出摘要本身，不回答问题、不解释。",
                        )
                    }
                }

                val reply = AiClient(settings).chatPlain(
                    listOf(
                        OutMessage("system", "你是会话摘要器：只输出摘要本身，绝不回答问题、绝不解释。"),
                        OutMessage("user", prompt),
                    ),
                    thinking = false,
                ).getOrNull()?.trim() ?: return@launch
                if (reply.length in 20..800) {
                    sessions.updateSummary(sessionId, targetDropped, reply)
                }
            } finally {
                summaryInFlight.set(false)
            }
        }
    }

    /** 个人飞轮：点「收藏」把一条有价值的回答存为证据；已收藏时再点则取消收藏（删掉对应证据） */
    fun toggleSaveMemory(message: SessionMessage) {
        viewModelScope.launch {
            val title = evidenceTitle(message)
            // 收藏属于被答复的人：优先用消息自己的归属，旧消息回落到当前对话对象
            val fallback = voiceprintStore.activeRole.value
            val ownerId = message.ownerId?.takeIf { it.isNotBlank() } ?: fallback.id
            val ownerName = message.ownerName?.takeIf { it.isNotBlank() } ?: fallback.name
            val existing = memory.entries.value.firstOrNull {
                it.kind == MemoryStore.MemoryEntry.EVIDENCE && it.title == title && it.ownerId == ownerId
            }
            if (existing != null) {
                memory.remove(existing.ts)
            } else {
                memory.add(
                    kind = MemoryStore.MemoryEntry.EVIDENCE,
                    title = title,
                    detail = (message.steps.takeIf { it.isNotEmpty() }?.joinToString("；") ?: message.text),
                    source = "AI 回答（用户收藏）",
                    ownerId = ownerId,
                    ownerName = ownerName,
                )
            }
            _ui.update { it.copy(error = null) }
        }
    }

    /**
     * 记忆飞轮：攒够 3 句新用户消息就把会话交给 AI 总结成画像，越聊越懂用户；
     * 进度持久化在 Session 中，杀后台/重启不归零；总结成功才递增计数，失败不吞进度。
     */
    private val summarizeMutex = Mutex()

    private fun maybeSummarizeSession(sessionId: String, settings: AiSettings, force: Boolean = false) {
        if (settings.apiKey.isBlank()) return
        viewModelScope.launch {
            val session = sessions.get(sessionId) ?: return@launch
            val userCount = session.messages.count { it.role == "user" }
            val done = session.summarizedUserCount
            if (userCount == 0 || userCount <= done) return@launch
            if (!force && userCount - done < 3) return@launch
            summarizeMutex.withLock {
                val ok = runCatching { memory.updateProfileFromSession(session, settings) }.getOrDefault(false)
                if (ok) {
                    sessions.updateSummarizedUserCount(sessionId, userCount)
                }
            }
        }
    }

    /**
     * AI 输出的地图意图 → 地图卡：
     * route=解析起点（AI 给了起点名就按名解析，否则用当前位置）和终点坐标，规划路线；
     * place=按关键词搜附近 POI。地名解析都带上当前城市，避免"市图书馆"解析到外地。
     * 目的地是「家」类词时直接用设置的家庭地址（AI 偶尔不按提示词填完整地址，
     * 只传一个"家"字会被附近 POI 检索命中成别家店——跳高德就带错了地址）。
     * 出行方式按起终点直线距离自动选：超过 2 公里用驾车（"回家的路"跨城几百公里，
     * 之前的步行规划既不合理也容易失败）。失败静默返回 null，不影响回答本身。
     */
    private suspend fun buildMapCardFromIntent(
        context: Context,
        settings: AiSettings,
        intent: MapIntent,
    ): MapCardData? {
        if (settings.amapKey.isBlank()) return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val amap = AmapClient(settings.amapKey)
                val here = LocationContext.fresh(context)
                val city = here?.let { amap.regeocodeCity(it.lon, it.lat) }
                if (intent.type == "route" && intent.destination.isNotBlank()) {
                    val home = settings.homeAddress.trim()
                    val destinationText = if (AmapClient.isHomeDestination(intent.destination) && home.isNotBlank()) home else intent.destination
                    val from = if (intent.origin.isNotBlank()) {
                        amap.geocode(intent.origin, city)
                    } else {
                        here?.let { it.lon to it.lat }
                    } ?: return@withContext null
                    // 家在几百公里外时，以当前位置为中心的 POI 检索必然落空甚至误命中，直接地理编码
                    val to = if (destinationText == home) {
                        amap.geocode(destinationText)?.let {
                            AmapClient.ResolvedDest(it.first, it.second, AmapClient.cleanPlaceName(destinationText))
                        }
                    } else {
                        // POI 优先解析（坐标更贴近实际入口，名称取高德实际命中的），拿不到再地理编码
                        runCatching {
                            AmapClient.resolveDestination(amap, destinationText, from.first, from.second)
                        }.getOrNull()
                            ?: amap.geocode(destinationText, city)?.let {
                                AmapClient.ResolvedDest(it.first, it.second, AmapClient.cleanPlaceName(destinationText))
                            }
                    } ?: return@withContext null
                    val straightKm = FatigueEngine.haversine(from.second, from.first, to.lat, to.lon) / 1000.0
                    val routeMode = if (straightKm > 2.0) RouteMode.DRIVE else RouteMode.WALK
                    val plan = amap.routePlans(routeMode, from.first, from.second, to.lon, to.lat)
                        .firstOrNull() ?: return@withContext null
                    MapCardData(
                        kind = "route",
                        title = to.name,
                        mode = routeMode.name,
                        fromLat = from.second,
                        fromLon = from.first,
                        toLat = to.lat,
                        toLon = to.lon,
                        distanceM = plan.distanceM,
                        durationMin = plan.durationMin,
                        points = plan.points.map { listOf(it.first, it.second) },
                        steps = plan.steps,
                    )
                } else {
                    val keyword = AmapClient.cleanPlaceName(intent.keyword.ifBlank { intent.destination })
                    val p = here ?: return@withContext null
                    val pois = amap.poiSearch(keyword, p.lon, p.lat)
                    if (pois.isEmpty()) return@withContext null
                    MapCardData(
                        kind = "place",
                        title = keyword,
                        fromLat = p.lat,
                        fromLon = p.lon,
                        toLat = pois.first().lat,
                        toLon = pois.first().lon,
                        pois = pois.map { MapPoi(it.name, it.address, it.lat, it.lon, it.distanceM) },
                    )
                }
            }.getOrNull()
        }
    }

    /**
     * 兜底地点卡：问题明显在问「怎么去 / 在哪」但模型没调地图工具时，
     * 直接拿提取出的关键词搜一次 POI，把地点卡补上（失败静默，不打扰回答）。
     */
    private suspend fun buildFallbackPlaceCard(
        context: Context,
        settings: AiSettings,
        question: String,
    ): MapCardData? {
        val keyword = extractPlaceKeyword(question) ?: return null
        if (settings.amapKey.isBlank()) return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val place = LocationContext.fresh(context) ?: return@withContext null
                val pois = AmapClient(settings.amapKey).poiSearch(keyword, place.lon, place.lat)
                if (pois.isEmpty()) return@withContext null
                MapCardData(
                    kind = "place",
                    title = keyword,
                    fromLat = place.lat,
                    fromLon = place.lon,
                    toLat = pois.first().lat,
                    toLon = pois.first().lon,
                    pois = pois.map { MapPoi(it.name, it.address, it.lat, it.lon, it.distanceM) },
                )
            }.getOrNull()
        }
    }

    private fun extractPlaceKeyword(question: String): String? {
        val text = question.trim()
        val hasIntent = Regex("怎么走|怎么去|怎么到|怎么前往|如何去|如何到达|在哪|在哪儿|在哪里|多远|远不远|导航|带我去|路线").containsMatchIn(text)
        if (!hasIntent) return null
        var kw = text
            .replace(Regex("请问|麻烦|帮我|我想|我要|现在|附近|一下|查询|查下|看看|搜索|导航到|导航去|带我去"), "")
            .replace(Regex("怎么走|怎么去|怎么到|怎么前往|如何去|如何到达|在哪|在哪儿|在哪里|多远|远不远|路线"), "")
            .replace(Regex("[?？!！。,，、\\s]+"), "")
            .trim()
        kw = kw.removePrefix("去").removePrefix("到").removePrefix("前往").removePrefix("回")
        return kw.takeIf { it.length in 2..20 }
    }

    override fun onCleared() {
        // 页面销毁（退出模式/换页）时别把播报或录音留在后台
        holdTalk.cancel()
        callController.destroy()
        cancelLiveTts()
        super.onCleared()
    }

    /** 普通/大字模式触发 LOOK「看看前面」：静默抓拍并走标准识图问答流 */
    private suspend fun captureLookForChat(
        context: Context,
        sessionId: String,
        userAsk: String,
        settingsValue: AiSettings,
        rawSettings: AiSettings = settingsValue,
        turnId: Long = activeReplyTurnId,
        clearDraft: Boolean = true,
    ): Boolean {
        val clearDraftUi: (UiState) -> UiState = { s ->
            if (clearDraft) s.copy(sending = false, question = "", attachments = emptyList(), error = null)
            else s.copy(sending = false, error = null)
        }
        if (!CameraSnapshotHelper.hasCameraPermission(context)) {
            val msg = "需要相机权限才能帮你看，请点左下角拍照按钮授权一次。"
            val willSpeak = liveSpeakEnabled || rawSettings.autoSpeak
            if (willSpeak) _speech.value = Speech.STREAMING
            sessions.appendMessage(sessionId, SessionMessage(role = "assistant", text = msg, ts = System.currentTimeMillis()))
            _ui.update(clearDraftUi)
            if (willSpeak) TtsPlayer.speak(context, msg)
            return false
        }
        val snap = CameraSnapshotHelper.takeSnapshot(context)
        if (snap == null) {
            val msg = "没拍下来（相机没开起来），请再试一次。"
            val willSpeak = liveSpeakEnabled || rawSettings.autoSpeak
            if (willSpeak) _speech.value = Speech.STREAMING
            sessions.appendMessage(sessionId, SessionMessage(role = "assistant", text = msg, ts = System.currentTimeMillis()))
            _ui.update(clearDraftUi)
            if (willSpeak) TtsPlayer.speak(context, msg)
            return false
        }
        val out = ByteArrayOutputStream()
        snap.bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
        val path = saveSentImage(context, out.toByteArray())
        // 先把抓拍图关联到刚才的 user 消息（若末尾不是 user 则在回答前补一条），确保对话始终是「用户在前、助手在后」
        if (path != null) {
            val attached = sessions.attachImageToLastUser(sessionId, listOf(path))
            if (!attached) {
                sessions.appendMessage(
                    sessionId,
                    SessionMessage(
                        role = "user",
                        text = "📷 刚才拍的画面",
                        hadImage = true,
                        imagePaths = listOf(path),
                        ts = System.currentTimeMillis(),
                    ),
                )
            }
        }
        val prompt = "这是刚拍到的画面，用户问题是：「$userAsk」。请直接给出清晰答案，不用重复客套。"
        val payload = listOf(
            OutMessage("system", AiClient.SYSTEM_PROMPT),
            OutMessage(role = "user", text = prompt, images = listOf(snap.dataUrl)),
        )
        if (liveSpeakEnabled) EdgeTts.warmUp()
        _stream.value = StreamState()
        cancelLiveTts()
        _speech.value = Speech.NONE
        AiClient(settingsValue).chat(
            messages = payload,
            thinking = false,
            searchEnabled = false,
            requestTitle = false,
            onAnswer = { d ->
                _stream.update { cur -> val s = cur ?: StreamState(); s.copy(answer = s.answer + d) }
                if (liveSpeakEnabled && d.isNotBlank()) {
                    liveTtsOrCreate().feed(d)
                }
            },
        ).fold(
            onSuccess = { reply ->
                sessions.appendMessage(
                    sessionId,
                    SessionMessage(
                        role = "assistant",
                        text = reply.answer,
                        steps = reply.steps,
                        action = reply.action,
                        ts = System.currentTimeMillis(),
                    ),
                )
                _stream.value = null
                _ui.update(clearDraftUi)
                val live = takeLiveTts()
                live?.finish()
                if (live == null) _speech.value = Speech.NONE
                scheduleKidQuizAfterPlayback(
                    turnId = turnId,
                    context = context,
                    settingsValue = rawSettings,
                    live = live,
                    waitedFallback = live != null && liveSpeakEnabled,
                    allowSpeakQuiz = classicCallActive || rawSettings.autoSpeak,
                )
            },
            onFailure = { e ->
                cancelLiveTts()
                _speech.value = Speech.NONE
                _stream.value = null
                _ui.update { it.copy(sending = false, error = e.message ?: "识图请求失败") }
            },
        )
        return true
    }

    companion object {
        /** 相册一次最多选几张（发送时的真正上限由各供应商预设 maxImages 把控） */
        const val MAX_PICK_IMAGES = 4

        /** 免按通话同步 AI 纠错长度上限（放宽至 50 字以覆盖常见口语问句，配合 2.2 秒快速兜底） */
        const val CALL_SYNC_POLISH_MAX = 50

        /**
         * 历史窗口字符预算：从最新往旧连续装入，超出部分由滚动摘要压缩兜底。
         * 中文约 0.6~0.7 token/字符，48k 字符约合 3 万 token 出头——主流 128K 以上上下文的
         * 模型只占零头，短问答能带近百轮；请求体积封顶，长会话的费用和首字延迟才有上界
         */
        const val HISTORY_CHAR_BUDGET = 48_000

        /** 历史窗口保底条数：预算再紧也至少带最近一轮问答，否则指代类追问（「再把表格改改」）完全失去依托 */
        const val HISTORY_MIN_MESSAGES = 2

        /** 每条历史消息的固定开销当量（role/分隔等杂项） */
        const val HISTORY_MSG_OVERHEAD_CHARS = 16

        /** 每张随历史重发的图片按此字符当量计入预算（视觉 token 的粗略折算） */
        const val HISTORY_IMAGE_COST_CHARS = 8_000

        /** 摘要预排时给下一轮「新提问」预留的字符量（语音提问通常几十字，余量放大到一屏文本） */
        const val HISTORY_NEXT_TURN_RESERVE_CHARS = 4_000

        /** 天气类问题（强制注入专业气象数据） */
        val WEATHER_INTENT = Regex("天气|下雨|下雪|降雪|降雨|天晴|放晴|转晴|晴不晴|气温|温度|几度|冷不冷|热不热|穿什么|带伞|雨伞|刮风|风力|风速|湿度|降水")
        /** 位置类问题：只有这些才值得在发送前等一次新鲜定位；其余问题用缓存快照直接放行 */
        val PLACE_INTENT = Regex("附近|周边|在哪|在哪儿|在哪里|哪儿有|什么地方|多远|怎么走|怎么去|怎么到|导航|路线|带我去|定位|位置|这是哪")
        /** 拼一条消息的可朗读文本（回答 + 要点 + 建议），会话页与大字模式共用 */
        fun speakableText(message: SessionMessage): String = message.speechText ?: buildString {
            // v0.8.48：正文里的表格读成「列头…第1行…」、图表跳过（读代码没意义），其余文本原样
            append(RichBlocks.speakableText(message.text))
            message.steps.forEachIndexed { i, s -> append("。第${i + 1}条，$s") }
            message.action?.let { append("。建议：$it") }
        }

        /**
         * 从 Uri 构建附件：图片压缩为 base64 data URL；文本文件读前 60KB。
         * 失败不再静默返回 null，而是带原因回传，界面明示用户。
         */
        fun readAttachment(context: Context, uri: Uri): Pair<PendingAttachment, String?> {
            val resolver = context.contentResolver
            val name = queryName(resolver, uri) ?: "附件"
            val mime = resolver.getType(uri).orEmpty().lowercase()
            val lowerName = name.lowercase()
            // 微信/网盘分享来的 HEIC 常常既没有扩展名、MIME 还是 octet-stream，只按名字判断会掉进文本分支
            val sniffed = sniffImageFormat(resolver, uri)
            val looksImage = sniffed != null ||
                mime.startsWith("image/") ||
                listOf(".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif", ".bmp").any { lowerName.endsWith(it) }
            return if (looksImage) {
                val compressed = compressImageForSend(resolver, uri)
                if (compressed == null) {
                    val heifLike = sniffed == "heif" || mime.contains("heic") || mime.contains("heif") ||
                        lowerName.endsWith(".heic") || lowerName.endsWith(".heif")
                    Pair(
                        PendingAttachment(uri = uri, name = name, isImage = true),
                        if (heifLike) "这是 HEIC/HEIF 格式图片，当前手机系统解不出来（安卓 9 以下没有解码器），建议先用相册把它转成 JPG 再发"
                        else "这张图片读取失败（可能是不支持的格式），发送后 AI 可能看不到内容，建议换一张试试",
                    )
                } else {
                    Pair(
                        PendingAttachment(
                            uri = uri,
                            name = name,
                            isImage = true,
                            dataUrl = compressed.first,
                            localPath = saveSentImage(context, compressed.second),
                        ),
                        null,
                    )
                }
            } else if (lowerName.endsWith(".docx")) {
                val text = runCatching {
                    resolver.openInputStream(uri)?.use { extractDocxText(it) }
                }.getOrNull()
                if (text.isNullOrBlank()) {
                    Pair(PendingAttachment(uri = uri, name = name, isImage = false, textContent = null), "「$name」未提取到文本内容")
                } else {
                    val clipped = text.take(60 * 1024) + if (text.length > 60 * 1024) "\n（Word 文档内容过长，已截断）" else ""
                    Pair(PendingAttachment(uri = uri, name = name, isImage = false, textContent = clipped), null)
                }
            } else if (lowerName.endsWith(".pptx")) {
                val text = runCatching {
                    resolver.openInputStream(uri)?.use { extractPptxText(it) }
                }.getOrNull()
                if (text.isNullOrBlank()) {
                    Pair(PendingAttachment(uri = uri, name = name, isImage = false, textContent = null), "「$name」未提取到演示文稿文本")
                } else {
                    val clipped = text.take(60 * 1024) + if (text.length > 60 * 1024) "\n（PPT 文档内容过长，已截断）" else ""
                    Pair(PendingAttachment(uri = uri, name = name, isImage = false, textContent = clipped), null)
                }
            } else if (lowerName.endsWith(".pdf") || mime.contains("pdf")) {
                // PDF 处理：优先使用系统 PdfRenderer 渲染首页图片供视觉识别，同时尝试提取文本
                val rendered = renderPdfFirstPage(context, uri)
                if (rendered != null) {
                    Pair(
                        PendingAttachment(
                            uri = uri,
                            name = name,
                            isImage = true,
                            dataUrl = rendered.first,
                            localPath = saveSentImage(context, rendered.second),
                        ),
                        null,
                    )
                } else {
                    val text = runCatching {
                        resolver.openInputStream(uri)?.use { input ->
                            val bytes = input.readBytes()
                            val head = bytes.take(60 * 1024).toByteArray()
                            String(head, Charsets.UTF_8).takeIf { isMostlyPrintable(it) }
                        }
                    }.getOrNull()
                    if (text.isNullOrBlank()) {
                        Pair(PendingAttachment(uri = uri, name = name, isImage = false, textContent = null), "「$name」PDF 解析失败")
                    } else {
                        Pair(PendingAttachment(uri = uri, name = name, isImage = false, textContent = text), null)
                    }
                }
            } else {
                val text = runCatching {
                    resolver.openInputStream(uri)?.use { input ->
                        val bytes = input.readBytes()
                        val head = bytes.take(60 * 1024).toByteArray()
                        String(head, Charsets.UTF_8) + if (bytes.size > 60 * 1024) "\n（内容过长，已截断）" else ""
                    }
                }.getOrNull()
                val printable = text?.takeIf { it.isNotBlank() && isMostlyPrintable(it) }
                if (printable == null) {
                    Pair(
                        PendingAttachment(uri = uri, name = name, isImage = false, textContent = null),
                        "「$name」读不出文本内容（目前支持图片、PDF、Word、PPT 和文本文件），先带着附件试试",
                    )
                } else {
                    Pair(PendingAttachment(uri = uri, name = name, isImage = false, textContent = printable), null)
                }
            }
        }

        private fun extractDocxText(input: java.io.InputStream): String? = runCatching {
            val zis = java.util.zip.ZipInputStream(input)
            val sb = StringBuilder()
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == "word/document.xml") {
                    val xml = zis.reader(Charsets.UTF_8).readText()
                    val textRegex = Regex("<w:t[^>]*>(.*?)</w:t>")
                    textRegex.findAll(xml).forEach { m ->
                        sb.append(m.groupValues[1])
                    }
                }
                zis.closeEntry()
            }
            sb.toString().takeIf { it.isNotBlank() }
        }.getOrNull()

        private fun extractPptxText(input: java.io.InputStream): String? = runCatching {
            val zis = java.util.zip.ZipInputStream(input)
            val sb = StringBuilder()
            var slideIdx = 1
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name.startsWith("ppt/slides/slide") && entry.name.endsWith(".xml")) {
                    val xml = zis.reader(Charsets.UTF_8).readText()
                    val textRegex = Regex("<a:t[^>]*>(.*?)</a:t>")
                    val slideText = textRegex.findAll(xml).joinToString(" ") { it.groupValues[1] }
                    if (slideText.isNotBlank()) {
                        sb.appendLine("【第 ${slideIdx++} 页幻灯片】 $slideText")
                    }
                }
                zis.closeEntry()
            }
            sb.toString().takeIf { it.isNotBlank() }
        }.getOrNull()

        private fun renderPdfFirstPage(context: Context, uri: Uri): Pair<String, ByteArray>? = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val renderer = android.graphics.pdf.PdfRenderer(pfd)
                if (renderer.pageCount <= 0) {
                    renderer.close()
                    return@use null
                }
                val page = renderer.openPage(0)
                val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()
                renderer.close()
                val stream = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, stream)
                val bytes = stream.toByteArray()
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                Pair("data:image/jpeg;base64,$base64", bytes)
            }
        }.getOrNull()

        private fun isMostlyPrintable(text: String): Boolean {
            if (text.isEmpty()) return false
            val printable = text.count { it.code in 9 until 0xFFFD && it.code != 0xFEFF }
            return printable.toFloat() / text.length > 0.7f
        }

        private fun queryName(resolver: android.content.ContentResolver, uri: Uri): String? =
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }

        /** 读文件头判断真实图片格式：HEIC/HEIF 容器是 ftyp box，brand 区分照片与视频 */
        private fun sniffImageFormat(resolver: android.content.ContentResolver, uri: Uri): String? = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                val head = ByteArray(16)
                var filled = 0
                while (filled < head.size) {
                    val read = input.read(head, filled, head.size - filled)
                    if (read <= 0) break
                    filled += read
                }
                if (filled < 12) return@use null
                fun at(off: Int, text: String): Boolean {
                    if (filled < off + text.length) return false
                    for (i in text.indices) if (head[off + i] != text[i].code.toByte()) return false
                    return true
                }
                when {
                    head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> "jpeg"
                    at(0, "\u0089PNG") -> "png"
                    at(0, "GIF8") -> "gif"
                    at(0, "BM") -> "bmp"
                    at(0, "RIFF") && at(8, "WEBP") -> "webp"
                    at(4, "ftyp") -> {
                        val brand = String(head, 8, 4, Charsets.US_ASCII).lowercase()
                        // mif1/msf1 是 HEIF 容器通用 brand，heic/heix/hevc/heim/heis/avif 是具体编码
                        if (brand in setOf("heic", "heix", "hevc", "hevx", "heif", "heim", "heis", "mif1", "msf1", "avif", "avis")) "heif" else null
                    }
                    else -> null
                }
            }
        }.getOrNull()

        /**
         * 图片统一压缩：长边压到 1280 内转 JPEG（q75），返回 (data URL, JPEG 字节)——
         * 字节同时用于落盘（气泡缩略图/看大图/下一轮随历史重发）。
         */
        private fun compressImageForSend(
            resolver: android.content.ContentResolver,
            uri: Uri,
        ): Pair<String, ByteArray>? = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // 注意：inJustDecodeBounds=true 时 decodeStream 恒返回 null，只读 bounds；
            // 这里不能用返回值做判空，否则所有图片都会被误判为"读取失败"
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var bitmap: Bitmap? = null
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                var sample = 1
                while (bounds.outWidth / sample > 1280 || bounds.outHeight / sample > 1280) sample *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                bitmap = resolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                }
            }
            if (bitmap == null && android.os.Build.VERSION.SDK_INT >= 28) {
                // 兜底：ImageDecoder 对 HEIC/HEIF 与部分厂商私有 JPEG 变体更宽容。
                // BitmapFactory 连尺寸都读不出的格式恰恰最需要这条兜底，所以 bounds 失败不能提前返回
                bitmap = runCatching {
                    android.graphics.ImageDecoder.decodeBitmap(
                        android.graphics.ImageDecoder.createSource(resolver, uri),
                    ) { decoder, info, _ ->
                        val largest = maxOf(info.size.width, info.size.height)
                        if (largest > 1280) decoder.setTargetSampleSize((largest + 1279) / 1280)
                    }
                }.getOrNull()
            }
            val bmp = bitmap ?: return null
            val output = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 75, output)
            bmp.recycle()
            val bytes = output.toByteArray()
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64" to bytes
        }.getOrNull()

        /** 压缩图落盘（filesDir/sent_images）：气泡缩略图、点击看大图、下一轮随历史重发都读这份文件 */
        private fun saveSentImage(context: Context, bytes: ByteArray): String? = runCatching {
            val dir = File(context.filesDir, "sent_images").apply { mkdirs() }
            val file = File(dir, "img_${System.currentTimeMillis()}_${(0..999).random()}.jpg")
            file.writeBytes(bytes)
            file.absolutePath
        }.getOrNull()

        /** 历史轮次重发图片：把落盘的压缩图读回 base64 data URL；文件被清理/不存在返回 null */
        private fun imageFileToDataUrl(path: String): String? = runCatching {
            val file = File(path)
            if (!file.exists() || file.length() <= 0) return null
            "data:image/jpeg;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        }.getOrNull()
    }
}
