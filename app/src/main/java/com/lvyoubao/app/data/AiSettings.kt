package com.lvyoubao.app.data

import kotlinx.serialization.Serializable

@Serializable
data class AiSettings(
    val presetId: String = ProviderPresets.first().id,
    val baseUrl: String = ProviderPresets.first().baseUrl,
    val apiKey: String = "",
    val model: String = ProviderPresets.first().defaultModel,
    val thinking: Boolean = false,
    val searchEnabled: Boolean = true,
    val safetyCheckEnabled: Boolean = true, // 内容安全风控：开启 DeepSeek 官方安全审核，默认开启
    val answerStyle: String = "concise", // 回答风格：concise 简洁（默认）/ medium 中等 / detailed 详尽；提问里明确要详细时仍会给详细
    val themeMode: String = "system",
    val amapKey: String = "",
    val asrKey: String = "",
    val mapMirrorUrl: String = "",    // 离线地图镜像前缀（如自托管 OSS/NAS），下载优先走镜像、失败回退官方源
    val deviceName: String = "",      // 设备名（地图同步用）：中文随机名+型号，首次生成后持久化；不入扫码同步
    val dialectMode: Boolean = false, // 方言口音识别：赣语抚州话等本地说法（TeleSpeech-ASR 免费模型）
    val asrAutoSendSeconds: Int = -1, // 语音识别后自动发送：-1 关（默认）/0 立即/1/3/5 秒；点输入框、再次按住说话或手动编辑即取消
    val largeTextMode: Boolean = false, // 大字模式：打开则启动直接进大字模式，关闭则进普通模式
    val largeTextFontScale: Float = 1.0f, // 大字模式字号系数：设置页可调 0.85~3.0（最高 300%），通过 fontScale 整体缩放该模式 sp 文字
    val sparkMode: Boolean = false, // 灵动模式：专为手表/小屏打造，极简可爱双眼，唤醒即对话，按需视觉识别
    val sparkFontScale: Float = 1.0f, // 灵动模式字号系数：同上（0.85~3.0），小屏用户可再放大
    val sparkScreenOffSec: Int = 30, // 灵动模式空闲息屏：待机多少秒后熄屏（唤醒词自动亮屏）；0 = 常亮
    val homeAddress: String = "",     // 常用地址（家）：问「回家的路」直接导航回家，不用每次问地址
    val autoSpeak: Boolean = false,   // 顶部开关：新回答自动朗读
    val keepAliveEnabled: Boolean = false, // 后台常驻：前台服务保活，不被系统回收（灵动模式/随身设备场景）
    val bootStartEnabled: Boolean = false, // 开机自启：开机完成后自动拉起应用/常驻服务（设为桌面时系统本来就会拉起）
    val robotEnabled: Boolean = false, // 机器人控制：语音指挥机器人动作（需机器人已装 xrobotctl 控制中枢）
    val robotHost: String = "",        // 机器人中枢地址：机器人局域网 IP（机器人本机可用 127.0.0.1），端口缺省 8899
    val proactiveReminders: Boolean = true, // 主动提醒：电量低/充满时小源自主说一句（只在空闲时说，不打断对话）
    val voiceBargeIn: Int = 1,        // 语音打断灵敏度（连续对话）：0 关(半双工)/1 标准/2 灵敏；回声压不住的设备调关
    // 屏幕方向：auto 跟随系统（优必选机器人默认锁横屏）/ landscape / portrait
    val screenOrientation: String = DeviceProfile.defaultOrientation,
    // 语音播报复用长连接：首句更快出声；万一某台设备出现没声音，关掉就退回每句重连
    val ttsReuseSocket: Boolean = true,
    val wakeWordEnabled: Boolean = true, // 唤醒词监听：三种模式待机时喊「小源小源」直接唤醒（灵动=云端词表+端侧KWS双通道，普通/大字=端侧KWS零配额）
    val wakeAction: String = "chat",    // 唤醒后的动作：chat=单次语音（说完自动发） / call=直接进豆包全双工通话
    val savedProviders: Map<String, ProviderCredentials> = emptyMap(), // 每个供应商各自记住的接口配置，切换时恢复自己的，互不带Key
    val duplexApiKey: String = "",     // 豆包端到端实时语音（Seeduplex 全双工）专用 Key：火山「实时语音」产品，走 X-Api-Key，非文本大模型 Key
    val duplexVoice: String = "zh_female_vv_jupiter_bigtts", // 全双工通话音色 ID（默认 Vivi 2.0）
    val duplexDialect: String = "",    // 全双工通话方言（explicit_dialect）：空=普通话；dongbei/sichuan/shaanxi/yue/beijing/henan/tianjin/shanghai，仅 4 个精品音色支持
    val duplexMusic: Boolean = false,  // 全双工通话唱歌能力（enable_music）：说「唱一首…」会检索曲库开唱
    val duplexMaxCallMin: Int = 0,     // 全双工通话最长时长：到点自动挂断（分钟，0=关闭 默认）
    val duplexIdleHangupSec: Int = 0,  // 全双工静音超时：双方多久没声音就自动挂断（秒，0=关闭 默认）

    // ===== 以下为设置页设计稿新增字段（批次 A）=====
    val reasoningEffort: String = "high", // 思考强度（DeepSeek 专属）：low / high / max
    val savedAddresses: List<SavedAddress> = emptyList(), // 常用地址（任意个）：问「回XX」按 label 匹配
    // 语音消息（主界面按住说话）：三段各自独立选模型，空字符串=跟随全局/默认
    val voiceAsrModel: String = "",
    val voiceLlmModel: String = "",
    val voiceTtsModel: String = "",
    val asrAutoSendEnabled: Boolean = false, // 松手自动发送独立开关（关时 asrAutoSendSeconds 无效）
    // 实时通话（全屏）：引擎 doubao 全双工 / classic 经典串行
    val callEngine: String = "doubao",
    // 实时通话默认声音输出：true 免提外放（默认） / false 听筒（通话界面中也可随时切换）
    val callSpeakerphone: Boolean = true,
    // 经典串行链路三段独立选模型，空字符串=跟随全局/默认
    val callAsrModel: String = "",
    val callLlmModel: String = "",
    val callTtsModel: String = "",

    // ===== 时间与时区（三种模式统一口径）=====
    val timeAutoSync: Boolean = true, // 自动网络校时：开机/回前台/问时按需补校；关掉则只用系统钟
    // 报时区制：auto=与北京同钟面只报一个，不同则北京+当地都报；beijing=只报北京；local=只报设备当地；both=永远两个都报
    val timeZoneMode: String = "auto",
    val timeSyncIntervalMin: Int = 10, // 校时空闲间隔（分钟）：问时间时距上次校时超过就异步补校

    // ===== 边聊边学（全年龄段）=====
    val kidLearningEnabled: Boolean = false, // 通话中每聊几轮插一道题，答对才继续聊
    val kidQuizEvery: Int = 3, // 每隔几轮普通聊天出一道题：2 / 3 / 5
    val kidAgeStage: String = "preschool", // 难度档：preschool/lower/higher/middle/high/college/pro
    val kidSubjects: Set<String> = setOf("语文", "数学", "英语"), // 出题学科范围（可多选）
    val kidCustomTopic: String = "", // 额外主题，可留空
    val kidHelpEnabled: Boolean = true, // 允许说「我不知道」或点求助按钮，由 AI 讲解但本次不得分

    // ===== 应用内更新下载线路 =====
    // gitee=默认国内直连 / github=GitHub 加速代理 / auto=Gitee 优先失败换 GitHub
    val updateSource: String = "gitee",

    // ===== 端侧声纹识别（用户身份识别） =====
    val speakerIdEnabled: Boolean = false,

    // ===== 回声消除（AEC）模式 =====
    // auto=智能混合（推荐：原生优先硬件通信AEC，失效或卓易通免提自动切SpeexDSP软件AEC）/
    // hardware=仅硬件通信AEC / software=强制SpeexDSP软件AEC(保媒体高音质外放) / off=关闭AEC(半双工)
    val aecMode: String = "auto",

    // ===== HTTP 网页配置访问口令 =====
    // 空字符串=每次开启网页服务随机生成 8 位口令；4~32 位非空=固定口令（网页上可直接修改，重启仍有效）
    val webConfigPassword: String = "",

    // ===== 群体情境层 + 推荐多样性 =====
    // 同行结构：solo 独自 / couple 两人伴侣 / family_kids 亲子带娃 / family_elder 陪长辈 / friends 朋友结伴
    val companionMode: String = "solo",
    // 体力档位：relaxed 轻松慢逛 / normal 常规步行 / active 暴走拉练
    val fitnessLevel: String = "normal",
    // 探索意愿（推荐多样性）：classic 稳妥经典 / balanced 均衡 / discover 小众探新
    val explorationLevel: String = "balanced",

    // ===== 公共信息飞轮（默认关闭，需用户明示授权） =====
    // 开启后仅在用户主动提交时做本地脱敏入池，不会自动外传
    val flywheelEnabled: Boolean = false,

    // ===== Wi-Fi 对讲机（无中心 Mesh 自中继） =====
    val walkieNodeId: String = "",
    val walkieName: String = "",
    val walkieNumber: Int = 1,
    val walkieGroupId: String = "",
    val walkieGroupToken: String = "",
    val walkieRelayEnabled: Boolean = true,
    val walkieShareLocation: Boolean = true, // 在心跳包中共享本机真实 GPS 给同组队友（用于雷达测距与方位）
    val walkieRelayServerUrl: String = "",   // 可选互联网公网中转地址（如 http://ip:49830；空=仅局域网与 BLE）
    val walkieCameraRotation: Int = 0,       // 视频通话手动额外旋转角度（0/90/180/270）
    val walkieCameraMirror: Boolean = false, // 视频通话手动额外水平镜像开关
) {
    /** 经典串行通话是否走免按模式（需硅基流动 ASR Key，且通话 ASR 模型未选纯系统离线识别） */
    fun isCallHandsFreeSupported(): Boolean =
        callAsrModel != "system_asr" &&
            (asrKey.isNotBlank() || (callAsrModel == "deepseek_asr" && apiKey.isNotBlank()))

    /** 按住说话有效方言模式（优先遵循 voiceAsrModel，留空则沿用全局 dialectMode） */
    fun effectiveVoiceDialect(): Boolean = when (voiceAsrModel) {
        "telespeech" -> true
        "sensevoice", "system_asr" -> false
        else -> dialectMode
    }

    /** 经典串行通话有效方言模式（优先遵循 callAsrModel，留空则沿用全局 dialectMode） */
    fun effectiveCallDialect(): Boolean = when (callAsrModel) {
        "telespeech" -> true
        "sensevoice", "system_asr" -> false
        else -> dialectMode
    }

    /**
     * 按场景选择的独立 LLM 模型解析实际请求配置（供按住说话 voiceLlmModel 与经典串行 callLlmModel 共用）。
     * - 选定当前主服务商模型时直接切换 model；
     * - 选定其他服务商模型且凭证中心已保存对应 Key 时自动切换服务商端点与密钥；
     * - 使用自定义聚合网关（presetId="custom"）时直接透传模型代号；
     * - 目标服务商未填 Key 时安全回落当前主配置，避免无声 401 报错。
     */
    fun resolveLlmSettings(overrideModelId: String): AiSettings {
        val id = overrideModelId.trim()
        if (id.isEmpty()) return this
        val (targetPreset, targetModel) = when (id) {
            "deepseek-flash" -> "deepseek" to "deepseek-flash"
            "deepseek-v4-pro" -> "deepseek" to "deepseek-v4-pro"
            "doubao-1.5-pro" -> "doubao" to (savedProviders["doubao"]?.model?.ifBlank { "doubao-1.5-pro-32k" } ?: "doubao-1.5-pro-32k")
            "glm-5.3-flash" -> "zhipu" to "glm-5.3-flash"
            "kimi-k2.6" -> "moonshot" to "kimi-k2.6"
            "qwen3-vl-plus" -> "qwen" to "qwen3-vl-plus"
            "custom-model" -> "custom" to (savedProviders["custom"]?.model?.ifBlank { model } ?: model)
            else -> presetId to id
        }
        if (targetPreset == presetId) {
            return if (targetModel.isNotBlank()) copy(model = targetModel) else this
        }
        val cred = savedProviders[targetPreset]
        if (cred != null && (cred.apiKey.isNotBlank() || (targetPreset == "custom" && cred.baseUrl.isNotBlank()))) {
            val resolvedBase = cred.baseUrl.ifBlank { presetById(targetPreset).baseUrl }
            val resolvedModel = if (id == "custom-model") cred.model.ifBlank { targetModel } else targetModel
            return copy(
                presetId = targetPreset,
                baseUrl = resolvedBase,
                apiKey = cred.apiKey,
                model = resolvedModel.ifBlank { model },
            )
        }
        if (presetId == "custom" && targetModel.isNotBlank()) {
            return copy(model = targetModel)
        }
        return this
    }
}
