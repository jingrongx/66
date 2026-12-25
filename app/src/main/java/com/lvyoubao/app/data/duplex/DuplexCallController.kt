package com.lvyoubao.app.data.duplex

import android.content.Context
import com.lvyoubao.app.data.AiSettings
import com.lvyoubao.app.data.AppTools
import com.lvyoubao.app.data.DeviceTools
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.data.MapCardData
import com.lvyoubao.app.data.OutMessage
import com.lvyoubao.app.data.KidAnswerResult
import com.lvyoubao.app.data.KidQuizEngine
import com.lvyoubao.app.data.KidQuizUi
import com.lvyoubao.app.data.KidQuizTutor
import com.lvyoubao.app.data.kidSpeechDurationMs
import com.lvyoubao.app.ui.ChatViewModel
import com.lvyoubao.app.ui.common.NetKeep
import com.lvyoubao.app.ui.common.ScreenAwake
import com.lvyoubao.app.ui.common.SpeechInput
import com.lvyoubao.app.ui.common.TtsPlayer
import com.lvyoubao.app.ui.common.WakeHub
import com.lvyoubao.app.ui.common.DuplexTurnUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 全应用统一的「豆包端到端全双工通话」控制器（普通 / 大字 / 灵动三模式共用）。
 *
 * 将原本在 AskDuplexCall、LargeTextScreen、SparkModeScreen 复制了三遍的逻辑统一收口：
 * - 待机麦让路（WakeHub.stopStandby）+ 播报停音（TtsPlayer.stop）+ 保活防熄屏（ScreenAwake/NetKeep）；
 * - ASR 累计快照覆盖、Answer 增量/快照兼容拼合、turns 会话列表维护；
 * - ToolCall（AppTools + DeviceTools）+ 1.2 秒「我查一下哈」防冷场兜底；
 * - 急停机器人 / 结束词挂断 / 重复指纹去重落库；
 * - 可选 [autoCollapse]（灵动模式播完无人说话 6 秒回萌眼但不断连，开口再弹出）与本地快路抢断钩子。
 */
class DuplexCallController(
    context: Context,
    private val scope: CoroutineScope,
    private val onCommitTurn: (asr: String, answer: String, imagePaths: List<String>) -> Unit,
    private val onAttachMapCard: (MapCardData) -> Unit,
    private val onLocalAsrCommand: (suspend (String) -> String?)? = null,
    private val onHangUpCallback: (() -> Unit)? = null,
) {
    data class UiState(
        val active: Boolean = false,
        val uiVisible: Boolean = false,
        val duplexState: DoubaoDuplexClient.State = DoubaoDuplexClient.State.IDLE,
        val turns: List<DuplexTurnUi> = emptyList(),
        val hint: String? = null,
        val photos: List<ChatViewModel.PendingAttachment> = emptyList(),
        val startedAtMs: Long = 0L,
        val elapsedSec: Int = 0,
        val speakerphone: Boolean = true,
        /** 儿童学习闯关卡片：非空时孩子正在答题，此时聊天被锁住 */
        val kidQuiz: KidQuizUi? = null,
    )

    private val appContext = context.applicationContext
    private val client = DoubaoDuplexClient(appContext)
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    companion object {
        private const val ECHO_GUARD_WINDOW_MS = 8_000L

        /** 归一化对比文本：展开常见口语读法差异，并去掉空格与标点 */
        internal fun normalizeEchoText(text: String): String {
            val expanded = text.lowercase()
                .replace("°c", "摄氏度")
                .replace("℃", "摄氏度")
                .replace("%", "百分之")
            return buildString(expanded.length) {
                for (ch in expanded) {
                    if (ch.isLetterOrDigit() || ch.code in 0x4E00..0x9FFF) {
                        append(ch)
                    }
                }
            }
        }

        /**
         * 兜底识别「扬声器外放被自己麦克风回灌」的自述回声（硬件 AEC 缺失或偶发残余时保护）：
         * 要求清洗后长度 >= 8 字且与最近助手回复的 2-gram 重合率 >= 65%（含直接子串），
         * 确保正常短语打断（「嗯」「好的」「再见」）及正常追问绝对不会被误拦。
         */
        internal fun isLikelyEchoTranscript(asr: String, recentAssistant: String): Boolean {
            val a = normalizeEchoText(asr)
            val b = normalizeEchoText(recentAssistant)
            if (a.length < 8 || b.length < 8) return false
            if (b.contains(a)) return true
            val totalBigrams = a.length - 1
            var hits = 0
            for (i in 0 until totalBigrams) {
                if (b.contains(a.substring(i, i + 2))) hits++
            }
            return hits >= 6 && hits.toFloat() / totalBigrams.toFloat() >= 0.65f
        }
    }

    private val pendingMapCards = mutableListOf<MapCardData>()
    private val tracker = DuplexTurnsTracker(echoGuardWindowMs = ECHO_GUARD_WINDOW_MS)
    private var lastVoiceAt = 0L
    private var lastTurnKey = ""
    private var localHandledAsr = ""
    private var localHandledAt = 0L

    private var currentSettings: AiSettings = AiSettings()
    /** 本次通话锁定的对话对象：整通电话的历史/记忆都归这个角色（全双工没有逐轮声纹） */
    @Volatile var ownerSpeakerId: String = com.lvyoubao.app.data.speaker.SpeakerRoles.OWNER_ID
        private set
    @Volatile var ownerSpeakerName: String = com.lvyoubao.app.data.speaker.SpeakerRoles.OWNER_NAME
        private set
    private var autoCollapseEnabled = false
    private var collapseJob: Job? = null
    private var timerJob: Job? = null

    /** 儿童边聊边学：本地闯关状态机（设置关闭时为 null，零开销） */
    private var kidQuizEngine: KidQuizEngine? = null
    val kidQuiz: StateFlow<KidQuizUi?> get() = derivedKidQuiz
    private val derivedKidQuiz = MutableStateFlow<KidQuizUi?>(null)
    /** 念题/念反馈的自述回声窗口：这段时间内麦克风收到的「第一个」是自己说的，不算作答 */
    private var kidSpeechMuteUntilMs = 0L
    /** 最近一次本地话术播完的时间：看门狗据此判断播完事件是否已经先到 */
    private var kidSpeechDoneAt = 0L
    /** 播报结束（服务端回到听）就立刻解除静默；时长只是状态没回来时的兜底 */
    private var kidSpeechMuting = false
    /** 最近一次念给孩子的原文，用来挡住念题尾音被 ASR 收进来的长回声 */
    private var kidLastSpoken = ""
    private var kidDismissJob: Job? = null
    private var kidQuizStartJob: Job? = null
    /** 服务端播报看门狗：1.5 秒没进入 SPEAKING 就走本机 TTS，保证「说了必有声音」 */
    private var kidSpeakWatch: Job? = null
    /** 答题期的短 final 合并：服务端偶尔把「第一个」切成「第」+「一个」，先攒一下再判 */
    private var kidAsrMergeJob: Job? = null
    private val kidAsrBuffer = StringBuilder()

    init {
        scope.launch {
            client.state.collect { st ->
                _ui.update { it.copy(duplexState = st) }
                if (st == DoubaoDuplexClient.State.LISTENING) {
                    lastVoiceAt = System.currentTimeMillis()
                    // 念题/反馈的播报真正播完了（回到听），立刻放行孩子的作答。
                    // 注意：答对后 question 已清空、awaiting=false，旧代码只在 awaiting 时解除，
                    // 结果这层静默要等按时长估算的 10 秒才失效——下一句「第一个」直接被吞。
                    if (kidSpeechMuting) clearKidSpeechMute()
                }
            }
        }
        scope.launch {
            client.onEvent.collect { ev -> handleEvent(ev) }
        }
    }

    fun start(
        settings: AiSettings,
        persona: String,
        history: List<OutMessage>,
        deviceTools: Boolean,
        autoCollapse: Boolean = false,
        ownerSpeakerId: String = com.lvyoubao.app.data.speaker.SpeakerRoles.OWNER_ID,
        ownerSpeakerName: String = com.lvyoubao.app.data.speaker.SpeakerRoles.OWNER_NAME,
        onIdentifyAudioPcm16k: (suspend (ByteArray) -> Unit)? = null,
    ) {
        currentSettings = settings
        this.ownerSpeakerId = ownerSpeakerId
        this.ownerSpeakerName = ownerSpeakerName
        autoCollapseEnabled = autoCollapse
        kidQuizEngine = if (settings.kidLearningEnabled) {
            KidQuizTutor.engine(settings, settings.kidQuizEvery)
        } else null
        derivedKidQuiz.value = null
        WakeHub.stopStandby()
        WakeHub.cancelOneShot()
        TtsPlayer.stop()
        ScreenAwake.pin("豆包通话")
        NetKeep.acquire(appContext, "doubao-call")

        tracker.reset()
        lastTurnKey = ""
        localHandledAsr = ""
        localHandledAt = 0L
        pendingMapCards.clear()
        val now = System.currentTimeMillis()
        lastVoiceAt = now
        _ui.value = UiState(
            active = true,
            uiVisible = true,
            duplexState = client.state.value,
            turns = emptyList(),
            hint = null,
            photos = emptyList(),
            startedAtMs = now,
            elapsedSec = 0,
            speakerphone = settings.callSpeakerphone,
        )

        if (settings.duplexApiKey.isBlank()) {
            _ui.update { it.copy(hint = "未配置豆包实时语音 Key，请到设置 → 凭证中心 → 豆包 填写") }
            return
        }
        if (!SpeechInput.hasRecordPermission(appContext)) {
            _ui.update { it.copy(hint = "需要麦克风权限才能全双工通话") }
            return
        }

        val setup = DuplexCallSetup.build(
            appContext,
            persona = persona,
            history = history,
            settings = settings,
            deviceTools = deviceTools,
            ownerSpeakerId = ownerSpeakerId,
            ownerSpeakerName = ownerSpeakerName,
        )
        client.start(
            settings.duplexApiKey,
            settings.duplexVoice,
            systemPrompt = setup.instructions,
            callTools = setup.tools,
            historyContext = setup.dialogContext,
            dialect = setup.dialect,
            music = setup.music,
            speakerphone = settings.callSpeakerphone,
            onIdentifyAudioPcm16k = onIdentifyAudioPcm16k,
        )
        startClockAndAutoCollapse()
    }

    fun toggleSpeakerphone() {
        setSpeakerphone(!_ui.value.speakerphone)
    }

    fun setSpeakerphone(enabled: Boolean) {
        if (!_ui.value.active) return
        _ui.update { it.copy(speakerphone = enabled) }
        client.setSpeakerphone(enabled)
    }

    fun expandUi() {
        if (!_ui.value.active) return
        lastVoiceAt = System.currentTimeMillis()
        _ui.update { it.copy(uiVisible = true) }
    }

    fun collapseUi() {
        if (!_ui.value.active) return
        _ui.update { it.copy(uiVisible = false) }
    }

    fun bargeIn() {
        client.bargeIn()
    }

    fun addPickedPhotos(items: List<ChatViewModel.PendingAttachment>) {
        if (items.isEmpty()) return
        _ui.update { it.copy(photos = it.photos + items) }
    }

    fun removePhoto(index: Int) {
        _ui.update { st ->
            st.copy(photos = st.photos.filterIndexed { i, _ -> i != index })
        }
    }

    fun setHint(msg: String?) {
        _ui.update { it.copy(hint = msg) }
    }

    private fun clearKidSpeechMute() {
        kidSpeechMuting = false
        kidSpeechMuteUntilMs = 0L
    }

    /** 「第」「选一」「二」这类半句：真机 VAD 偶尔在字中间收句，攒一下再判 */
    private fun isShortQuizAsrFragment(text: String): Boolean {
        val s = text.trim()
        if (s.length > 2 || s.isEmpty()) return false
        return s.any { it == '第' || it == '选' || it in "一二两12aAbB甲乙" }
    }

    /** 一句最终识别稿 = 一次作答：回声、求助、判题、播报全部收口在这里 */
    private suspend fun dispatchKidAsr(text: String, nowMs: Long) {
        val engine = kidQuizEngine ?: return
        if (kidJudging || !engine.awaiting) return
        // 长尾回声（ASR 把整句题目都收进来了）不算作答
        if (kidLastSpoken.isNotBlank() && isLikelyEchoTranscript(text, kidLastSpoken)) {
            LogStore.log("kid-quiz", "吞掉念题回声：${text.take(30)}")
            return
        }
        LogStore.log("kid-quiz", "收到作答：${text.take(30)}（星星 ${engine.stars}）")
        kidDismissJob?.cancel()
        client.cancelResponse()
        val askHelp = currentSettings.kidHelpEnabled && engine.isHelpRequest(text)
        onKidAnswerInternal(text, engine, help = askHelp)
        tracker.onAsrFailed()
        syncTurns()
        localHandledAsr = text
        localHandledAt = nowMs
    }

    /**
     * 念题/念反馈统一出口：服务端豆包音色优先，1.5 秒没起来就切本机 TTS。
     *
     * 旧代码只发 speech_text 就不管了——网络抖一下、服务端正忙、连接自愈中，
     * 这一句就永远消失（用户听到的是「说完没播报」）。现在有看门狗兜底：
     * 本机 TTS 自带 Edge → 云端 → 系统多级降级，答错/答对/念题都必定出声。
     */
    private fun speakKidText(text: String) {
        if (text.isBlank()) return
        kidSpeakWatch?.cancel()
        val sentAt = System.currentTimeMillis()
        kidLastSpoken = text
        kidSpeechMuting = true
        kidSpeechMuteUntilMs = sentAt + kidSpeechDurationMs(text)
        client.speak(text)
        kidSpeakWatch = scope.launch {
            // 上一段还没收口时先等它结束，否则新话术的 response 起点会被旧周期吃掉
            if (client.state.value == DoubaoDuplexClient.State.SPEAKING) {
                withTimeoutOrNull(2_000L) {
                    client.state.first { it != DoubaoDuplexClient.State.SPEAKING }
                }
            }
            val reached = withTimeoutOrNull(1_500L) {
                client.state.first {
                    it == DoubaoDuplexClient.State.SPEAKING ||
                        it == DoubaoDuplexClient.State.ERROR ||
                        it == DoubaoDuplexClient.State.CLOSED
                }
            }
            if (reached == DoubaoDuplexClient.State.SPEAKING) {
                // 服务端接住了：等明确的播完事件；事件没来也不能把静默窗口锁死
                if (kidSpeechDoneAt < sentAt) {
                    withTimeoutOrNull(kidSpeechDurationMs(text) + 5_000L) {
                        client.onEvent.first { it is DoubaoDuplexClient.Event.LocalSpeechDone }
                    }
                }
                clearKidSpeechMute()
            } else {
                LogStore.log("kid-quiz", "服务端播报未启动（$reached），本机 TTS 兜底：${text.take(24)}")
                client.cancelResponse()
                TtsPlayer.speak(appContext, text)
                withTimeoutOrNull(kidSpeechDurationMs(text) + 10_000L) {
                    TtsPlayer.state.first {
                        it is TtsPlayer.State.Idle || it is TtsPlayer.State.Unavailable
                    }
                }
                clearKidSpeechMute()
            }
        }
    }

    /** 界面上点选答案按钮（适配不便说话的场景），与语音作答同一套判题 */
    fun answerKidQuiz(option: String) {
        val engine = kidQuizEngine ?: return
        if (!engine.awaiting || kidJudging) return
        kidDismissJob?.cancel()
        client.cancelResponse()
        scope.launch { onKidAnswerInternal(option, engine) }
    }

    /** 点卡片小喇叭：重读当前题目 */
    fun speakCurrentKidQuiz() {
        val spoken = kidQuizEngine?.currentQuestion?.spoken?.takeIf { it.isNotBlank() }
            ?: derivedKidQuiz.value?.prompt
            ?: return
        speakKidText(spoken)
    }

    /** 点卡片「求助」：老师讲解但本次不得分 */
    fun requestKidHelp() {
        val engine = kidQuizEngine ?: return
        if (!engine.awaiting || kidJudging || !currentSettings.kidHelpEnabled) return
        kidDismissJob?.cancel()
        client.cancelResponse()
        scope.launch { onKidAnswerInternal("", engine, help = true) }
    }

    /** 大模型判题中：挡住重复提交（语音/点按都不再收），避免一次回答被裁两遍 */
    private var kidJudging = false

    private suspend fun onKidAnswerInternal(text: String, engine: KidQuizEngine, help: Boolean = false) {
        if (kidJudging) return
        kidJudging = true
        // 先上思考态卡片，按钮禁用；AI 判题/讲解 1~3 秒里孩子不会以为卡住了
        engine.current()?.copy(thinking = true, feedback = if (help) "老师正在讲解…" else "老师想想…")?.let {
            derivedKidQuiz.value = it
            _ui.update { st -> st.copy(kidQuiz = it) }
        }
        val result: KidAnswerResult = if (help) engine.askHelp() else engine.submit(text)
        kidJudging = false
        derivedKidQuiz.value = result.ui
        _ui.update { it.copy(kidQuiz = result.ui) }
        kidDismissJob?.cancel()
        if (result.dismissAfterMs > 0) {
            kidDismissJob = scope.launch {
                delay(result.dismissAfterMs)
                // 只有还是这张完成态卡片时才撤，避免误撤下一道题
                if (derivedKidQuiz.value === result.ui) {
                    derivedKidQuiz.value = null
                    _ui.update { it.copy(kidQuiz = null) }
                }
            }
        }
        speakKidText(result.spoken)
        LogStore.log(
            "kid-quiz",
            if (help) "求助老师讲解（不得分），星星 ${engine.stars}"
            else "作答：${text.take(30)} → ${if (result.correct) "答对" else "答错"}，星星 ${engine.stars}",
        )
    }

    /** 一轮正常聊天完成后调用：到点才等上一轮真正播完（服务端回 LISTENING 且本地音轨排空）再弹卡念题 */
    private suspend fun maybeStartKidQuiz() {
        val engine = kidQuizEngine ?: return
        if (engine.awaiting || engine.pending) return
        // 还不到出题轮次：只需递增轮次计数（顺带预热下一题，如果下一轮到了的话），绝不卡等
        if (!engine.quizDue()) {
            engine.onChatTurn()
            if (engine.quizDue()) {
                scope.launch { engine.pregenerate() }
            }
            return
        }
        // 到点出题了：一边预生成题目（通常在回答播报结束前已完成），一边严格等回答彻底播完
        engine.pregenerate()
        if (!_ui.value.active || kidQuizEngine !== engine) return
        if (client.state.value != DoubaoDuplexClient.State.LISTENING) {
            val listening = withTimeoutOrNull(15_000L) {
                client.state.first { it == DoubaoDuplexClient.State.LISTENING }
            }
            if (listening == null) return
        }
        // 关键：服务端 response.done 时本地队列/AudioTrack 里往往还剩 1~5 秒音频，等排空才不会抢断上一句回答！
        val drained = client.awaitAudioPlaybackIdle(12_000L)
        if (!drained || !_ui.value.active || kidQuizEngine !== engine) return
        if (client.state.value != DoubaoDuplexClient.State.LISTENING || client.isUserSpeaking) {
            LogStore.log("kid-quiz", "用户已开始下一句，延后本次出题")
            return
        }
        val card = engine.onChatTurn() ?: return
        kidDismissJob?.cancel()
        derivedKidQuiz.value = card
        _ui.update { it.copy(kidQuiz = card) }
        val spoken = engine.currentQuestion?.spoken.orEmpty()
        speakKidText(spoken)
        LogStore.log("kid-quiz", "出题：${card.category} · ${card.prompt}")
        // 生成题目那几秒里孩子抢说的话：念完题（回到 LISTENING 且音轨排空）自动当答案判
        val stash = engine.takeStashedAnswer()
        if (!stash.isNullOrBlank() && !kidJudging) {
            val ready = withTimeoutOrNull(20_000L) {
                client.state.first { it == DoubaoDuplexClient.State.LISTENING }
            }
            if (ready != null && client.awaitAudioPlaybackIdle(8_000L) && kidQuizEngine === engine && engine.awaiting) {
                LogStore.log("kid-quiz", "全双工抢答自动判题：${stash.take(30)}")
                onKidAnswerInternal(stash, engine)
            }
        }
    }

    fun hangUp(resumeWake: Boolean = true) {
        if (!_ui.value.active) return
        collapseJob?.cancel()
        timerJob?.cancel()
        client.close()
        tracker.reset()
        NetKeep.release("doubao-call")
        ScreenAwake.unpin("豆包通话")
        kidDismissJob?.cancel()
        kidQuizStartJob?.cancel()
        kidSpeakWatch?.cancel()
        kidAsrMergeJob?.cancel()
        kidAsrBuffer.clear()
        kidJudging = false
        kidQuizEngine = null
        derivedKidQuiz.value = null
        kidLastSpoken = ""
        kidSpeechMuting = false
        kidSpeechMuteUntilMs = 0L
        kidSpeechDoneAt = 0L
        _ui.value = UiState(active = false, uiVisible = false)
        if (resumeWake) WakeHub.resumeStandby()
        onHangUpCallback?.invoke()
    }

    fun destroy() {
        hangUp(resumeWake = false)
        client.destroy()
    }

    private fun startClockAndAutoCollapse() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (_ui.value.active) {
                delay(1_000)
                val now = System.currentTimeMillis()
                val elapsed = ((now - _ui.value.startedAtMs) / 1000L).toInt().coerceAtLeast(0)
                _ui.update { it.copy(elapsedSec = elapsed) }
                // 自动挂断计时：两项都默认 0=关闭，只在用户显式设置后生效
                val maxSec = currentSettings.duplexMaxCallMin * 60
                if (maxSec > 0 && elapsed >= maxSec) {
                    LogStore.log(
                        "duplex",
                        "通话超时：已通话 ${elapsed} 秒（上限 ${currentSettings.duplexMaxCallMin} 分钟），自动挂断",
                    )
                    hangUp()
                    return@launch
                }
                val idleSec = currentSettings.duplexIdleHangupSec
                if (idleSec > 0) {
                    val silentSec = ((now - lastVoiceAt) / 1000L).toInt().coerceAtLeast(0)
                    if (silentSec >= idleSec) {
                        LogStore.log(
                            "duplex",
                            "静音超时：已 ${silentSec} 秒无声音交流（上限 ${idleSec} 秒），自动挂断",
                        )
                        hangUp()
                        return@launch
                    }
                }
            }
        }
        collapseJob?.cancel()
        if (autoCollapseEnabled) {
            collapseJob = scope.launch {
                while (_ui.value.active) {
                    delay(1_000)
                    val cur = _ui.value
                    val silentMs = System.currentTimeMillis() - lastVoiceAt
                    val listening = cur.duplexState == DoubaoDuplexClient.State.LISTENING ||
                        cur.duplexState == DoubaoDuplexClient.State.CONNECTED
                    val waitMs = if (cur.turns.isEmpty()) 10_000L else 6_000L
                    if (cur.uiVisible && listening && silentMs > waitMs) {
                        _ui.update { it.copy(uiVisible = false) }
                    }
                }
            }
        }
    }

    internal suspend fun handleEvent(ev: DoubaoDuplexClient.Event) {
        when (ev) {
            is DoubaoDuplexClient.Event.AsrStarted -> {
                kidQuizStartJob?.cancel()
                tracker.onAsrStarted()
                syncTurns()
            }
            is DoubaoDuplexClient.Event.AsrFailed -> {
                tracker.onAsrFailed()
                syncTurns()
            }
            is DoubaoDuplexClient.Event.Asr -> {
                val now = System.currentTimeMillis()
                lastVoiceAt = now
                // 儿童闯关必须先于回声抑制：否则念题的尾音会被判成自述回声，孩子的回答整句被吞掉。
                val quizEngine = kidQuizEngine
                if (ev.isFinal && ev.text.isNotBlank() && quizEngine != null && (quizEngine.awaiting || quizEngine.pending)) {
                    // 大模型判题期间又说了话：吞掉，不等这次回答裁决完就塞进第二句
                    if (kidJudging) {
                        client.cancelResponse()
                        tracker.onAsrFailed()
                        syncTurns()
                        return
                    }
                    // 出题生成中（pending）：抢说的话先缓存，题目念完后自动判，不当聊天漏给服务端
                    if (quizEngine.pending) {
                        quizEngine.stashAnswer(ev.text)
                        LogStore.log("kid-quiz", "全双工出题生成中，缓存抢答：${ev.text.take(30)}")
                        client.cancelResponse()
                        tracker.onAsrFailed()
                        syncTurns()
                        return
                    }
                    // 念题/念反馈窗口内：豆包自己的声音被麦克风收回来，既不算作答，
                    // 也绝不能漏给服务端当聊天（否则答错也能聊下去）。直接吞掉。
                    // 服务端已回到 LISTENING 说明播报真的结束了，此时哪怕估算时长没到也放行。
                    if (now < kidSpeechMuteUntilMs &&
                        client.state.value != DoubaoDuplexClient.State.LISTENING
                    ) {
                        LogStore.log("kid-quiz", "播报未收口，暂收作答：${ev.text.take(20)}（状态 ${client.state.value}）")
                        client.cancelResponse()
                        tracker.onAsrFailed()
                        syncTurns()
                        return
                    }
                    // 服务端偶尔把「第一个」切成两截 final（「第」+「一个」）：先攒 900ms 再判，
                    // 免得半句被当成答错、后半句又撞上 judge 锁被吞——用户听到的就是「说了没反应」。
                    if (isShortQuizAsrFragment(ev.text)) {
                        kidAsrBuffer.append(ev.text.trim())
                        kidAsrMergeJob?.cancel()
                        kidAsrMergeJob = scope.launch {
                            delay(900)
                            val merged = kidAsrBuffer.toString().ifBlank { ev.text.trim() }
                            kidAsrBuffer.clear()
                            if (merged.isNotBlank()) dispatchKidAsr(merged, System.currentTimeMillis())
                        }
                        client.cancelResponse()
                        tracker.onAsrFailed()
                        syncTurns()
                        return
                    }
                    dispatchKidAsr(ev.text, now)
                    return
                }
                if (tracker.onAsr(ev.text, isFinal = ev.isFinal, nowMs = now)) {
                    LogStore.log("duplex", "拦截自述回声 ASR：${ev.text.take(40)}")
                    if (ev.isFinal) AecManager.recordHardwareEchoLeak(client.isHardwareAecActive)
                    syncTurns()
                    client.cancelResponse()
                    return
                }
                syncTurns()
                if (autoCollapseEnabled && !_ui.value.uiVisible && ev.text.isNotBlank()) {
                    _ui.update { it.copy(uiVisible = true) }
                }
                val handler = onLocalAsrCommand
                if (handler != null && ev.isFinal && ev.text.isNotBlank()) {
                    val said = ev.text
                    scope.launch {
                        val confirm = runCatching { handler(said) }.getOrNull()
                        if (confirm != null) {
                            client.cancelResponse()
                            client.speak(confirm)
                            tracker.onLocalConfirmAnswer(confirm, System.currentTimeMillis())
                            syncTurns()
                            localHandledAsr = said
                            localHandledAt = System.currentTimeMillis()
                            onCommitTurn(said, confirm, emptyList())
                        }
                    }
                }
            }
            is DoubaoDuplexClient.Event.Answer -> {
                val now = System.currentTimeMillis()
                lastVoiceAt = now
                tracker.onAnswer(ev.text, isFinal = ev.isFinal, nowMs = now)
                syncTurns()
            }
            is DoubaoDuplexClient.Event.ToolCall -> {
                lastVoiceAt = System.currentTimeMillis()
                val ackJob = scope.launch {
                    delay(1_200)
                    client.speak("我查一下哈")
                }
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            when (ev.name) {
                                AppTools.POI, AppTools.WEATHER, AppTools.ROUTE ->
                                    AppTools.execute(appContext, currentSettings, ev.name, ev.arguments) {
                                        pendingMapCards.add(it)
                                    }
                                else -> DeviceTools.execute(
                                    appContext, currentSettings, ev.name, ev.arguments,
                                    ownerSpeakerId = ownerSpeakerId,
                                    ownerSpeakerName = ownerSpeakerName,
                                )
                            }
                        }.getOrElse { "工具执行失败：${it.message ?: "未知原因"}。请如实告知用户。" }
                    }
                    ackJob.cancel()
                    client.sendToolResult(ev.callId, result)
                }
            }
            is DoubaoDuplexClient.Event.StopRequested -> {
                scope.launch {
                    DeviceTools.stopRobot(appContext, currentSettings)
                    if (onLocalAsrCommand != null) client.speak("好的，已停下")
                }
            }
            is DoubaoDuplexClient.Event.HangupRequested -> {
                TtsPlayer.stop()
                hangUp()
            }
            is DoubaoDuplexClient.Event.TurnDone -> {
                val now = System.currentTimeMillis()
                lastVoiceAt = now
                if (tracker.onTurnDone(ev.asr, ev.answer, nowMs = now)) {
                    LogStore.log("duplex", "丢弃回声轮次落库：${ev.asr.take(40)}")
                    AecManager.recordHardwareEchoLeak(client.isHardwareAecActive)
                    pendingMapCards.clear()
                    syncTurns()
                    return
                }
                if (ev.asr.isNotBlank()) AecManager.recordCleanHumanSpeech()
                syncTurns()
                if (ev.answer.isNotBlank()) {
                    val handledLocally = ev.asr.isNotBlank() &&
                        ev.asr == localHandledAsr &&
                        now - localHandledAt < 15_000L
                    if (!handledLocally) {
                        val key = ev.asr.filterNot { it.isWhitespace() } + "|" + ev.answer.filterNot { it.isWhitespace() }
                        if (key != lastTurnKey) {
                            lastTurnKey = key
                            val paths = _ui.value.photos.mapNotNull { it.localPath }
                            onCommitTurn(ev.asr, ev.answer, paths)
                            _ui.update { it.copy(photos = emptyList()) }
                            if (!ev.interrupted) {
                                kidQuizStartJob?.cancel()
                                kidQuizStartJob = scope.launch { maybeStartKidQuiz() }
                            }
                        }
                    }
                }
                pendingMapCards.lastOrNull()?.let { onAttachMapCard(it) }
                pendingMapCards.clear()
            }
            is DoubaoDuplexClient.Event.LocalSpeechDone -> {
                // 念题/反馈真的播完了：立刻解除静默，孩子紧接着说「第一个」不会再被当回声
                kidSpeechDoneAt = System.currentTimeMillis()
                if (kidSpeechMuting) clearKidSpeechMute()
            }
            is DoubaoDuplexClient.Event.SessionReady -> {
                tracker.reset()
                lastTurnKey = ""
                localHandledAsr = ""
                localHandledAt = 0L
                pendingMapCards.clear()
                _ui.update { it.copy(hint = null, turns = emptyList(), photos = emptyList()) }
            }
            is DoubaoDuplexClient.Event.Error -> {
                val msg = when (ev.code) {
                    "CONFIG" -> "未配置豆包实时语音 Key，请到设置 → 凭证中心 → 豆包 填写"
                    else -> "通话出错：${ev.message}"
                }
                _ui.update { it.copy(hint = msg) }
            }
            else -> Unit
        }
    }

    private fun syncTurns() {
        val snapshot = tracker.turns
        _ui.update { it.copy(turns = snapshot) }
    }
}
