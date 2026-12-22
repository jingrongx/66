package com.lvyoubao.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.compose.ui.unit.Density
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.ui.ask.AskScreen
import com.lvyoubao.app.ui.common.WakeHub
import com.lvyoubao.app.ui.largetext.LargeTextScreen
import com.lvyoubao.app.ui.map.MapScreen
import com.lvyoubao.app.ui.walkie.WalkieTalkieScreen
import com.lvyoubao.app.ui.memory.MemoryScreen
import com.lvyoubao.app.ui.notes.NotesScreen
import com.lvyoubao.app.ui.observation.ObservationScreen
import com.lvyoubao.app.ui.observation.ObservationViewModel
import com.lvyoubao.app.ui.settings.SettingsScreen
import com.lvyoubao.app.ui.theme.LvyoubaoTheme
import com.lvyoubao.app.ui.update.UpdateScreen
import com.lvyoubao.app.ui.update.UpdateViewModel

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 空闲息屏 / 唤醒亮屏的总开关在设置里，这里只负责把手交给 ScreenAwake。
        // 息屏后靠录音链路维持待机，人喊唤醒词时用唤醒锁把屏幕点亮；
        // 27+ 再声明「可在锁屏上显示」+「可点亮屏幕」，免得亮屏后停在锁屏界面。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        com.lvyoubao.app.ui.common.ScreenAwake.bind(this)
        // 默认调节媒体流（与微软 TTS 一致）；全双工通话期间随音频路由切到通话流，确保音量键直接生效
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        enableEdgeToEdge()
        setContent {
            val callAudioActive by com.lvyoubao.app.data.duplex.DuplexAudioEngine.isCallAudioActive
                .collectAsState()
            val ttsVoiceCallStream by com.lvyoubao.app.ui.common.TtsPlayer.useVoiceCallStream
                .collectAsState()
            LaunchedEffect(callAudioActive, ttsVoiceCallStream) {
                volumeControlStream = if (callAudioActive || ttsVoiceCallStream) {
                    android.media.AudioManager.STREAM_VOICE_CALL
                } else {
                    android.media.AudioManager.STREAM_MUSIC
                }
            }
            val app = LocalContext.current.applicationContext as TravelApp
            // 先等 DataStore 首帧真实配置就绪再挂业务屏，防止首帧拿默认值先进 AskScreen 起麦、
            // 100ms 后又被真实模式替换导致连续两次启停待机唤醒抢麦
            val loadedSettings by app.settingsRepository.settings
                .collectAsState(initial = null)
            val appSettings = loadedSettings ?: return@setContent

            // 屏幕方向：机器人（优必选 Visbot）默认锁横屏，手机上默认跟随系统；
            // 设置页可以改成跟随系统 / 锁定横屏 / 锁定竖屏。
            LaunchedEffect(appSettings.screenOrientation) {
                val target = when (appSettings.screenOrientation) {
                    "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                if (requestedOrientation != target) requestedOrientation = target
            }
            // 语音播报是否复用长连接（出问题能在设置里一键退回）
            LaunchedEffect(appSettings.ttsReuseSocket) {
                com.lvyoubao.app.ui.common.EdgeTts.reuseSocket = appSettings.ttsReuseSocket
            }
            // 回声消除模式变更实时同步给全局策略中枢
            LaunchedEffect(appSettings.aecMode) {
                com.lvyoubao.app.data.duplex.AecManager.setMode(appSettings.aecMode)
            }
            // 把语音识别 Key 同时作为云端朗读兜底的 Key（同一硅基流动账号）：
            // Edge 朗读中途失败时换云端接力，剩余段落不再陪葬
            LaunchedEffect(appSettings.asrKey) {
                com.lvyoubao.app.ui.common.TtsPlayer.setCloudKey(appSettings.asrKey)
                com.lvyoubao.app.data.LogStore.log(
                    "tts",
                    if (appSettings.asrKey.isBlank()) "云端朗读兜底 Key：未配置（CosyVoice 兜底会跳过）"
                    else "云端朗读兜底 Key：已配置（长度 ${appSettings.asrKey.length}）",
                )
            }
            // 设置页选的 TTS 引擎注入播放器：以前 voiceTtsModel/callTtsModel 只写不读，
            // 四个选项都是一个晓晓声。现在切换后立即生效（DataStore Flow 推送）。
            // DeepSeek TTS 用主对话 Key（官方 /v1/tools/tts 端点，与硅基流动的 cloudKey 分开）。
            LaunchedEffect(appSettings.voiceTtsModel, appSettings.callTtsModel, appSettings.apiKey) {
                // DeepSeek TTS 走官方固定端点，复用主对话 Key（不匹配时官方会 401，
                // 引擎链自动降级到 Edge，不会没声音）；用户切服务商时这里也会更新。
                com.lvyoubao.app.ui.common.TtsPlayer.setEngineConfig(
                    voice = appSettings.voiceTtsModel,
                    call = appSettings.callTtsModel,
                    deepSeekApiKey = appSettings.apiKey,
                )
            }
            // 后台常驻开关应用：开着就拉起前台服务，关了就停（设置页开关切换时也会实时启停）
            LaunchedEffect(appSettings.keepAliveEnabled) {
                if (appSettings.keepAliveEnabled) {
                    com.lvyoubao.app.KeepAliveService.start(this@MainActivity)
                } else {
                    com.lvyoubao.app.KeepAliveService.stop(this@MainActivity)
                }
            }
            // 灵动模式：空闲息屏 + 唤醒亮屏。
            // 只有灵动模式接管屏幕（普通/大字模式保持系统原本的息屏行为）。
            // 这里顺带把系统屏幕超时对齐到设定值——机器人出厂常设成「永不熄屏」，
            // 不改系统设置的话，应用这边撤了「保持亮屏」屏幕也不会灭。
            LaunchedEffect(appSettings.sparkMode, appSettings.sparkScreenOffSec) {
                val spark = appSettings.sparkMode
                com.lvyoubao.app.ui.common.ScreenAwake.setEnabled(spark)
                if (spark) {
                    val sec = appSettings.sparkScreenOffSec
                    com.lvyoubao.app.ui.common.ScreenAwake.setIdleTimeout(sec * 1000L)
                    if (sec > 0) {
                        com.lvyoubao.app.ui.common.ScreenAwake.applySystemTimeout(
                            this@MainActivity,
                            sec,
                        )
                    }
                    com.lvyoubao.app.data.LogStore.log(
                        "screen",
                        com.lvyoubao.app.ui.common.ScreenAwake.describe(this@MainActivity),
                    )
                }
            }
            val density = LocalDensity.current
            // 锁定系统字体缩放（关怀模式/大字体把 fontScale 放大后，固定字号的设计布局会被二次
            // 放大挤爆：按钮文字换行、标题溢出、底栏挤成一团）。放大字号由应用自己的「大字模式」
            // 负责并按设计排版；dp 尺寸仍随系统"显示大小"整体等比缩放，无障碍不受影响。
            // 大字/灵动模式各自的「字号」设置（设置页可调）通过 fontScale 整体缩放该模式全部 sp 文字，
            // dp 骨架不动，布局不乱；普通模式恒 1。
            val modeFontScale = when {
                appSettings.sparkMode -> appSettings.sparkFontScale
                appSettings.largeTextMode -> appSettings.largeTextFontScale
                else -> 1f
            }
            CompositionLocalProvider(
                LocalDensity provides Density(density = density.density, fontScale = modeFontScale),
            ) {
                // 更新检查：普通模式由 AppRoot 自带提示；大字/灵动模式走这里统一弹层
                val updateVm: UpdateViewModel = viewModel(
                    factory = remember { viewModelFactory { initializer { UpdateViewModel(app) } } },
                )
                val updateState by updateVm.ui.collectAsState()
                var showUpdateScreen by remember { mutableStateOf(false) }
                LaunchedEffect(appSettings.sparkMode, appSettings.largeTextMode) {
                    // 模式变化时重查一次（AutoUpdater 自带节流）；普通模式的提示由 AppRoot 自己负责
                    if (appSettings.sparkMode || appSettings.largeTextMode) updateVm.autoCheck()
                }
                val newVersion = updateState.release?.tag_name

                LvyoubaoTheme(themeMode = appSettings.themeMode) {
                    // Surface 统一提供主题背景色和内容色（LocalContentColor）：
                    // 否则未显式指定颜色的标题/图标会用默认黑色，深色主题下不可读
                    Surface(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            when {
                                appSettings.sparkMode -> {
                                    com.lvyoubao.app.ui.spark.SparkModeScreen(
                                        app = app,
                                        // 退出 = 退出应用（对齐大字模式）；模式切换只认设置页开关
                                        onExitApp = { finishAffinity() },
                                        newVersion = newVersion,
                                        onUpdateClick = { showUpdateScreen = true },
                                    )
                                }
                                appSettings.largeTextMode -> {
                                    // 大字模式是启动默认模式：设置里开着就直接进大字模式，关了就是普通模式；
                                    // 退出（按钮/返回键）= 退出应用，不再从这里切回普通模式
                                    LargeTextScreen(
                                        app = app,
                                        onExitApp = { finishAffinity() },
                                        newVersion = newVersion,
                                        onUpdateClick = { showUpdateScreen = true },
                                    )
                                }
                                else -> {
                                    AppRoot(app)
                                }
                            }
                            // 更新页全屏覆盖层（大字/灵动模式点横幅进入；普通模式走 AppRoot 自己的入口）
                            if (showUpdateScreen) {
                                Surface(
                                    modifier = Modifier.fillMaxSize(),
                                    color = MaterialTheme.colorScheme.surface,
                                ) {
                                    UpdateScreen(onClose = { showUpdateScreen = false }, vm = updateVm)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        onAppInstanceStarted(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        // 屏幕被点亮（按键/唤醒锁/回到前台）后重新计时：
        // 刚亮就保持亮着，同时从这一刻起算空闲——没人管它，N 秒后照常熄屏
        com.lvyoubao.app.ui.common.ScreenAwake.idle()
        // 鸿蒙/安卓后台切回前台时，自愈 Wi-Fi 对讲机的 AudioTrack 与 UDP/TCP 连接
        (applicationContext as? TravelApp)?.walkieEngine?.onAppResumed()
    }

    override fun onStop() {
        super.onStop()
        onAppInstanceStopped()
    }

    override fun onDestroy() {
        com.lvyoubao.app.ui.common.ScreenAwake.unbind(this)
        super.onDestroy()
    }

    companion object {
        private const val BG_MIC_CHECK_DELAY_MS = 350L

        /**
         * 待机麦克风门控是**进程级**的，不再挂在某个 Activity 实例上：
         * 只有「App 退到后台且屏幕亮着」才让出麦克风，前台或息屏都保持待机唤醒。
         *
         * 之前用实例字段 activityStarted + 实例自己的 receiver/runnable：BootReceiver 在
         * BOOT_COMPLETED 又用 NEW_TASK 起了一个 MainActivity（与系统按 HOME 拉起的实例并存），
         * 旧实例只 stop 未 destroy，它残留的延迟回调仍按自己的 activityStarted=false 误判
         * 「退到后台」，把新实例刚起的待机 KWS 停掉；之后每次亮屏，旧实例还注册着的
         * screenReceiver 又会接住广播再杀一次，_standbyAllowed 再也回不到 true，唤醒彻底失效。
         */
        private var startedInstances = 0
        private var gateContext: Context? = null
        private var screenReceiverRegistered = false
        private val gateHandler = Handler(Looper.getMainLooper())
        private val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                // 亮屏/息屏/解锁都会改变「后台是否让麦」的结论，统一延迟后再判
                scheduleBgMicCheck()
            }
        }
        private val bgMicCheckRunnable = Runnable { evaluateStandbyAllowed() }

        private fun scheduleBgMicCheck() {
            gateHandler.removeCallbacks(bgMicCheckRunnable)
            // 延迟 350ms 再判：按电源键息屏瞬间 isInteractive 可能尚未翻成 false，防止误杀息屏待机唤醒
            gateHandler.postDelayed(bgMicCheckRunnable, BG_MIC_CHECK_DELAY_MS)
        }

        private fun evaluateStandbyAllowed() {
            val pm = gateContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val screenOn = pm?.isInteractive ?: true
            // 前台（还有实例处于 started）或息屏：保持待机唤醒；只有「后台 + 亮屏」才让麦
            if (startedInstances > 0 || !screenOn) {
                WakeHub.setStandbyAllowed(true)
            } else {
                val wasAllowed = WakeHub.standbyAllowed.value
                WakeHub.setStandbyAllowed(false)
                if (wasAllowed) LogStore.log("wake", "应用退至后台且屏幕亮着，主动让出待机麦克风")
            }
        }

        private fun onAppInstanceStarted(context: Context) {
            gateContext = context.applicationContext
            startedInstances++
            gateHandler.removeCallbacks(bgMicCheckRunnable)
            if (!screenReceiverRegistered) {
                // 进程级单例接收器（application context 注册，进程存活期间常驻）：
                // 必须覆盖息屏（SCREEN_OFF），后台待机才能在息屏时恢复唤醒、亮屏时让麦
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gateContext?.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    gateContext?.registerReceiver(screenReceiver, filter)
                }
                screenReceiverRegistered = true
            }
            WakeHub.setStandbyAllowed(true)
        }

        private fun onAppInstanceStopped() {
            startedInstances = (startedInstances - 1).coerceAtLeast(0)
            scheduleBgMicCheck()
        }
    }
}

@Composable
private fun AppRoot(app: TravelApp) {
    var showSettings by remember { mutableStateOf(false) }
    var showUpdate by remember { mutableStateOf(false) }
    var showObservation by remember { mutableStateOf(false) }
    var showMemory by remember { mutableStateOf(false) }
    var showMap by remember { mutableStateOf(false) }
    var showNotes by remember { mutableStateOf(false) }
    var showWalkie by remember { mutableStateOf(false) }

    val updateVm: UpdateViewModel = viewModel(
        factory = remember { viewModelFactory { initializer { UpdateViewModel(app) } } },
    )
    val updateState by updateVm.ui.collectAsState()

    // 启动静默检查更新：发现新版本才在主页出提示，失败不打扰
    LaunchedEffect(Unit) { updateVm.autoCheck() }

    AnimatedContent(
        targetState = showSettings to (showUpdate to (showObservation to (showMemory to (showMap to (showNotes to showWalkie))))),
        transitionSpec = { fadeIn().togetherWith(fadeOut()) },
        label = "root",
    ) { (settings, updateStack) ->
        val (update, obsStack) = updateStack
        val (observation, memStack) = obsStack
        val (memory, mapStack) = memStack
        val (map, notesWalkie) = mapStack
        val (notes, walkie) = notesWalkie
        when {
            update -> UpdateScreen(onClose = { showUpdate = false }, vm = updateVm)
            observation -> ObservationScreen(onClose = { showObservation = false }, app = app)
            memory -> MemoryScreen(onClose = { showMemory = false }, app = app)
            map -> MapScreen(onClose = { showMap = false }, app = app)
            notes -> NotesScreen(onClose = { showNotes = false }, app = app)
            walkie -> WalkieTalkieScreen(onClose = { showWalkie = false }, app = app)
            settings -> SettingsScreen(
                onClose = { showSettings = false },
                onOpenUpdate = { showUpdate = true },
                app = app,
            )
            else -> AskScreen(
                onOpenSettings = { showSettings = true },
                onOpenMemory = { showMemory = true },
                app = app,
                updateAvailable = updateState.release != null,
                onUpdateClick = { showUpdate = true },
                onOpenObservation = { showObservation = true },
                onOpenMap = { showMap = true },
                onOpenNotes = { showNotes = true },
                onOpenWalkie = { showWalkie = true },
            )
        }
    }
}
