package com.lvyoubao.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(message: String, val code: Int = 0) : IOException(message)

/**
 * 把待发送的对话规整成服务商接受的形状：assistant 必须紧跟在 user 后面。
 *
 * 会话里会出现连续两条 assistant——本机秒回与落库的回答叠在一起、「充好电啦」这类不跟在提问
 * 后面的主动播报、按预算截历史正好切在 assistant 上。宽松的服务商照单全收，严格校验的会整条请求
 * 拒掉（422 an assistant message should follow a user message），而且这段历史一直留在会话里，
 * 之后每一轮提问都失败。
 *
 * - system / latest_reminder 等非对话角色原样保留、位置不动；
 * - 开头还没被 user 引出的 assistant 丢掉；
 * - 连续的 assistant 并成一条（换行接起来，内容不丢）。
 * 已经合规时原样返回同一个对象。
 */
fun normalizeConversation(messages: List<OutMessage>): List<OutMessage> {
    val out = ArrayList<OutMessage>(messages.size)
    for (m in messages) {
        when (m.role) {
            "user" -> out += m
            "assistant" -> {
                val prevIdx = out.indexOfLast { it.role == "user" || it.role == "assistant" }
                val prev = out.getOrNull(prevIdx)
                when {
                    prev == null -> Unit // 开头落单的 assistant
                    prev.role == "assistant" ->
                        out[prevIdx] = prev.copy(text = prev.text.trimEnd() + "\n" + m.text.trimStart())
                    else -> out += m
                }
            }
            else -> out += m
        }
    }
    return if (out == messages) messages else out
}

/**
 * 统一 AI 接口层（OpenAI 兼容，默认 DeepSeek）。
 * - 深度思考：thinking 参数（DeepSeek）
 * - 联网搜索：DeepSeek Search API（/v1/tools/search），结果注入上下文后再生成
 * - Function Calling：工具定义 + tool_calls 协议循环（POI/天气/路线）
 * - 视觉：user 消息 content 数组 + base64 data URL 图片
 */
class AiClient(private val settings: AiSettings) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * v0.9.22：HTTP 客户端改成**进程级共享**。
     * 以前每个 AiClient 自带一个 OkHttpClient，而每次问答都 new 一个 AiClient——
     * 连接池跟着一起新建，等于每次提问都要重走 DNS + TCP + TLS 握手（这台设备上 200~500ms，
     * 网络差时更久），而且 HTTP/2 会话完全无法复用。语音问答对这个特别敏感：
     * 用户说完话到听见回答之间，这段握手是纯浪费。
     */
    private val client: OkHttpClient get() = shared

    private val preset = presetById(settings.presetId)
    private val isDeepSeek get() = preset.id == "deepseek"
    private val baseUrl get() = settings.baseUrl.trimEnd('/')
    private val authHeader get() = "Bearer ${settings.apiKey}"

    /** 工具执行器：模型发起 tool_calls 时回调（在 IO 线程执行，允许阻塞） */
    fun interface ToolExecutor {
        fun execute(name: String, argumentsJson: String): String
    }

    /** 主对话：messages 已含系统提示与上下文；searchEnabled 时先取实时搜索结果注入 */
    suspend fun chat(
        messages: List<OutMessage>,
        thinking: Boolean,
        searchEnabled: Boolean,
        toolExecutor: ToolExecutor? = null,
        onAnswer: ((String) -> Unit)? = null,
        onReasoning: ((String) -> Unit)? = null,
        onRetry: (() -> Unit)? = null,
        onTitle: ((String) -> Unit)? = null,
    ): Result<AssistantReply> = withContext(Dispatchers.IO) {
        guard {
            val lastUser = messages.lastOrNull { it.role == "user" }?.text.orEmpty()
            // 联网链路可观测：之前搜索是否发生、走了哪条通道全无日志，用户问"怎么不能搜"时无从查起
            LogStore.log(
                "ai",
                when {
                    !searchEnabled -> "联网：关"
                    isDeepSeek && settings.apiKey.isNotBlank() -> "联网：服务端工具 deepseek_web_search（DeepSeek 官方）"
                    else -> "联网：客户端检索注入（免费通道）"
                },
            )
            // 官方文档（api-docs.deepseek.com/guides/web_tools）：联网工具由模型自主判断是否检索，
            // 且"深度思考搜索"才真正多层调用工具（最多约 20 次 search/open_page/find_in_page）——
            // 思考关着时模型往往只"宣布要查"不动手（v0.9.82 真机实测两轮均如此）。
            // 用户点名时效信息时本条强制开思考，其余场景尊重设置里的思考开关。
            val wantsFresh = searchEnabled && isDeepSeek && settings.apiKey.isNotBlank() &&
                explicitSearchRegex.containsMatchIn(lastUser) && !weatherWordsRegex.containsMatchIn(lastUser)
            val effectiveThinking = thinking || wantsFresh
            if (wantsFresh && !thinking) LogStore.log("ai", "深度思考搜索：本条强制开启思考（点名时效信息）")
            val effective = if (searchEnabled) {
                trySearchInject(lastUser, messages)
            } else {
                // 即使未开启全局搜索，若用户输入包含特定文章/网页链接，自动提取正文（阅读链接）
                val explicitUrl = FreeWebSearch.extractFirstUrl(lastUser)
                if (explicitUrl != null) tryUrlInject(explicitUrl, messages) else messages
            }
            try {
                generate(effective, effectiveThinking, toolExecutor, onAnswer, onReasoning, onRetry, onTitle)
            } catch (e: ApiException) {
                // DeepSeek 服务端会校验 latest_reminder 契约头（platform/language 枚举随版本收紧，
                // v0.8.59 就因 platform=Android 整条请求 400）。头只是情境装饰，问答不依赖它——
                // 被拒时剥掉重试一次，其余 400 原样抛出
                if (e.code == 400 && effective.any { it.role == "latest_reminder" }) {
                    generate(effective.filter { it.role != "latest_reminder" }, effectiveThinking, toolExecutor, onAnswer, onReasoning, onRetry, onTitle)
                } else throw e
            }
        }
    }

    /**
     * 无结构化输出的普通对话（纠错器、断句裁判、记忆总结、纯聊天场景），返回模型原文。
     * 不带 response_format/tool，支持按场景禁用服务端搜索/标题生成并限制 max_tokens 以换取极速响应。
     */
    suspend fun chatPlain(
        messages: List<OutMessage>,
        thinking: Boolean,
        maxTokens: Int? = null,
        allowWebTools: Boolean = false,
        requestTitle: Boolean = false,
    ): Result<String> =
        withContext(Dispatchers.IO) {
            guard {
                val turn = requestOnce(
                    buildMessagesJson(sanitized(messages)),
                    thinking = thinking && isDeepSeek,
                    withJson = false,
                    withTools = false,
                    maxTokens = maxTokens,
                    allowWebTools = allowWebTools,
                    requestTitle = requestTitle,
                )
                turn.content?.takeIf { it.isNotBlank() }
                    ?: throw ApiException("这次没有生成出内容，请重试一次")
            }
        }

    /** 智能上下文检索改写：短追问/指代句（如“那如果是女子呢？”、“麻黄的副作用”）结合上文拼接检索，避免孤立搜出垃圾 */
    private fun buildEffectiveSearchQuery(query: String, messages: List<OutMessage>): String {
        val q = query.trim()
        val isFollowUp = q.length <= 8 || listOf(
            "那", "那么", "如果是", "如果", "要是", "但如果是", "而且", "还有",
            "为什么", "怎么", "为何", "具体呢", "它", "他", "她", "这个", "那个",
            "上面说的", "刚才说的", "前面说的",
        ).any { q.startsWith(it) }

        if (!isFollowUp) return q

        // 从历史用户消息中提取最近一个有实际意图的提问作为前置主题
        val priorUser = messages.dropLast(1).lastOrNull { it.role == "user" }?.text.orEmpty()
            .substringAfterLast("】\n", "")
            .lines().lastOrNull { it.isNotBlank() && !it.startsWith("【") }.orEmpty()
            .take(30)
            .trim()

        return if (priorUser.isNotBlank()) "$priorUser $q" else q
    }

    /** 用户点名要搜或典型时效/价格场景：DeepSeek 服务端工具之外的客户端兜底保险 */
    private val explicitSearchRegex = Regex(
        "搜索|搜一下|搜搜|查一下|查查|帮我查|帮我搜|联网|上网查|新闻|最新|新版本|新款|刚发布|发布了吗|现在还有|价格|票价|门票|多少钱",
    )

    /** 天气类已走 Open-Meteo 专业数据源快路，不再叠加客户端检索（白费 1-3 秒还添噪） */
    private val weatherWordsRegex = Regex("天气|下雨|气温|温度|湿度|降雨|下雪")

    /** 搜索与链接正文注入：失败时静默降级为无搜索（不阻断回答） */
    private suspend fun trySearchInject(query: String, messages: List<OutMessage>): List<OutMessage> {
        if (query.isBlank() || messages.isEmpty()) return messages

        // DeepSeek 官方且配了 Key：主链路靠请求里声明的服务端 deepseek_web_search / deepseek_read_url 工具
        // （系统提示词经 webSearchRule 告知模型它可以联网），客户端不强行粗暴拼接大段文本；
        // 但用户点名要搜时模型可能仍不去调工具——客户端检索注入兜底，双保险
        if (isDeepSeek && settings.apiKey.isNotBlank()) {
            val wantsFresh = explicitSearchRegex.containsMatchIn(query) && !weatherWordsRegex.containsMatchIn(query)
            if (wantsFresh) {
                LogStore.log("ai", "联网：命中时效/点名搜索，客户端检索兜底注入")
                val targetUrl = FreeWebSearch.extractFirstUrl(query)
                return if (targetUrl != null) tryUrlInject(targetUrl, messages) else injectSearchBlock(query, messages)
            }
            return messages
        }

        // 非 DeepSeek：本地抓取兜底
        // 1. 若用户输入中含有具体网页/文章链接（如公众号链接），优先走阅读链接（1:1 对标 DeepSeek App 阅读链接能力）
        val targetUrl = FreeWebSearch.extractFirstUrl(query)
        if (targetUrl != null) {
            return tryUrlInject(targetUrl, messages)
        }

        // 2. 关键词联网搜索（智能结合上文检索词）
        return injectSearchBlock(query, messages)
    }

    /** 检索并把参考块拼进最后一条用户消息；无结果时原样返回（失败静默降级，不阻断回答） */
    private suspend fun injectSearchBlock(query: String, messages: List<OutMessage>): List<OutMessage> {
        val searchQuery = buildEffectiveSearchQuery(query, messages)
        val results = runCatching { search(searchQuery.take(128), oriQuestion = query) }.getOrNull().orEmpty()
        if (results.isEmpty()) {
            LogStore.log("ai", "联网检索：${searchQuery.take(24)} 无结果（免费通道未命中）")
            return messages
        }
        LogStore.log(
            "ai",
            "联网检索：${searchQuery.take(24)} 命中 ${results.size} 条（${results.first().site_name ?: host(results.first().url)} 等）",
        )
        val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date())
        val block = buildString {
            appendLine("【参考检索信息】（检索时间 $now）")
            results.forEachIndexed { i, r ->
                appendLine("${i + 1}. ${r.title}（${r.site_name ?: host(r.url)}${r.date?.let { "，" + it.take(10) } ?: ""}）")
                appendLine("   摘要：${r.summary.ifBlank { r.snippet }}")
                appendLine("   来源：${r.url}")
            }
            append("（以上为多源检索提供的背景参考。若与用户问题直接相关可参考采用；若与用户问题不相关或信息不充分，请忽略以上检索内容，结合上下文和生活百科常识自然准确作答，无需强行引用数字。）")
        }
        val last = messages.last()
        val augmentedText = "$block\n\n${last.text}"
        return messages.dropLast(1) + last.copy(text = augmentedText)
    }

    /** 读取并注入网页/文章正文 */
    private suspend fun tryUrlInject(url: String, messages: List<OutMessage>): List<OutMessage> {
        if (messages.isEmpty()) return messages
        val article = if (isDeepSeek && settings.apiKey.isNotBlank()) {
            fetchUrlWithDeepSeek(url) ?: FreeWebSearch.fetchUrlContent(url)
        } else {
            FreeWebSearch.fetchUrlContent(url)
        } ?: return messages

        val (title, content) = article
        val block = buildString {
            appendLine("【用户分享的网页/文章正文】")
            appendLine("标题：$title")
            appendLine("网址：$url")
            appendLine("正文内容：")
            appendLine(content.take(15000))
            append("请根据以上网页/文章正文内容，全面、准确地回答用户的问题或进行分析总结。")
        }
        val last = messages.last()
        val augmentedText = "$block\n\n${last.text}"
        return messages.dropLast(1) + last.copy(text = augmentedText)
    }

    private fun host(url: String): String =
        runCatching { java.net.URI(url).host?.removePrefix("www.") }.getOrNull() ?: url

    /**
     * 联网搜索：
     * 优先走 DeepSeek 官方 Search API（$0.75/千次，支持 ori_question 上下文）；
     * 若未配置 DeepSeek Key、非 DeepSeek 模型、或 DeepSeek 搜索无结果时，自动无缝走国内免费免 Key 通道（cn.bing.com / 百度）。
     */
    suspend fun search(query: String, oriQuestion: String? = null): List<SearchResult> = withContext(Dispatchers.IO) {
        var results: List<SearchResult> = emptyList()

        if (isDeepSeek && settings.apiKey.isNotBlank()) {
            results = runCatching {
                val body = json.encodeToJsonElement(
                    SearchRequestBody(query = query, count = 5, need_content = false, ori_question = oriQuestion),
                ).toString()
                val request = Request.Builder()
                    .url("$baseUrl/v1/tools/search")
                    .header("Authorization", authHeader)
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) emptyList()
                    else json.decodeFromString<SearchResponseBody>(text).results
                }
            }.getOrDefault(emptyList())
        }

        // 备用与增强：无结果或非 DeepSeek 服务商时走免 Key 国内免费源
        if (results.isEmpty()) {
            results = FreeWebSearch.search(query, 5)
        }
        results
    }

    /** POST {base}/v1/tools/fetch（DeepSeek 官方全家桶应用 API：阅读链接 / 网页解析） */
    suspend fun fetchUrlWithDeepSeek(url: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToJsonElement(FetchRequestBody(url = url)).toString()
            val request = Request.Builder()
                .url("$baseUrl/v1/tools/fetch")
                .header("Authorization", authHeader)
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val text = response.body?.string().orEmpty()
                val resp = json.decodeFromString<FetchResponseBody>(text)
                if (resp.content.isNotBlank()) resp.title to resp.content else null
            }
        }.getOrNull()
    }

    /**
     * 生成入口。
     * - 有工具执行器且为 DeepSeek：走 Function Calling 循环（最多 3 轮），事实来自工具返回
     * - 工具参数被拒（400）→ 降级为纯生成（三级参数降级）
     */
    private fun generate(
        messages: List<OutMessage>,
        thinking: Boolean,
        toolExecutor: ToolExecutor?,
        onAnswer: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        onRetry: (() -> Unit)? = null,
        onTitle: ((String) -> Unit)? = null,
    ): AssistantReply {
        val convo = sanitized(messages)
        val first = generateOnce(convo, thinking, toolExecutor, onAnswer, onReasoning, onTitle)
        if (first.answer != DEGENERATE_ANSWER && first.answer.isNotBlank()) {
            return first
        }

        // 第 1 级自愈：若深度思考或工具链偶发退化，关闭思考状态重试一次
        onRetry?.invoke()
        val second = if (thinking) {
            generateOnce(convo, thinking = false, toolExecutor, onAnswer, onReasoning, onTitle)
        } else {
            // 原本未开思考若退化，尝试纯生成（去除工具调用声明）
            generateOnce(convo, thinking = false, toolExecutor = null, onAnswer, onReasoning, onTitle)
        }
        if (second.answer != DEGENERATE_ANSWER && second.answer.isNotBlank()) {
            return second
        }

        // 第 2 级自愈：彻底降级为通用纯生成模式（无 tools、无 thinking、三级参数降级），保证绝不向用户返回空卡片
        onRetry?.invoke()
        return runCatching {
            generateWithAttempts(convo, thinking = false, withTools = false, executor = null, onAnswer, onReasoning, onTitle)
        }.getOrElse {
            if (second.answer.isNotBlank() && second.answer != DEGENERATE_ANSWER) second
            else if (first.answer.isNotBlank() && first.answer != DEGENERATE_ANSWER) first
            else AssistantReply(answer = "刚才网络波动未能完整接收回答，请点击右下角重发试一下。")
        }
    }

    private fun generateOnce(
        messages: List<OutMessage>,
        thinking: Boolean,
        toolExecutor: ToolExecutor?,
        onAnswer: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        onTitle: ((String) -> Unit)? = null,
    ): AssistantReply {
        logOutgoing(messages)
        val useTools = toolExecutor != null && isDeepSeek
        if (!useTools) return generateWithAttempts(messages, thinking, withTools = false, executor = null, onAnswer, onReasoning, onTitle)

        // 回答字段增量提取器：每轮独立——文本工具调用被抑制的轮次不把脏文本留给下一轮拼接
        var convo: JsonArray = buildMessagesJson(messages)
        var round = 0
        while (true) {
            val streamer = AnswerFieldStreamer(onAnswer)
            val turn = try {
                requestOnceStream(
                    convo,
                    thinking = thinking,
                    withJson = false,
                    withTools = true,
                    onContent = { streamer.feed(it) },
                    onReasoning = onReasoning,
                    onTitle = onTitle,
                )
            } catch (e: ApiException) {
                if (e.code == 400) return generateWithAttempts(messages, thinking, withTools = false, executor = null, onAnswer, onReasoning, onTitle)
                throw e
            }
            // 文本形式工具调用救援：模型偶尔把联网工具当正文写出来（<tool_call>…</tool_call>{"query":…}），
            // 协议上服务端工具不该出现在 content——识别出来照常执行、结果回灌再要一次正式回答
            val inline = if (turn.toolCalls.isEmpty()) parseInlineToolCall(turn.content) else null
            if (inline != null && round < 3) {
                LogStore.log("ai", "文本形式工具调用：${inline.first}(${inline.second.take(60)})")
                val output = executeToolCall(inline.first, inline.second, toolExecutor)
                convo = JsonArray(
                    convo + listOf(
                        turn.rawAssistant,
                        buildJsonObject {
                            put("role", "user")
                            put("content", "（系统已自动执行上面的工具调用）执行结果：\n$output\n请基于以上结果，用 JSON 信封正常回答用户，绝不要再输出工具调用文本。")
                        },
                    ),
                )
                round++
                continue
            }
            if (turn.toolCalls.isEmpty() || round >= 3) {
                // content 为空时优先提取 reasoningBuf 兜底（避免直接退化为没答上来）
                val content = turn.content?.takeIf { it.isNotBlank() }
                    ?: turn.rawAssistant.let { extractReasoning(it) }?.takeIf { it.isNotBlank() }
                return content?.let { parseReply(it) }
                    ?: AssistantReply(answer = DEGENERATE_ANSWER)
            }
            val results = turn.toolCalls.map { call ->
                val name = call.function?.name.orEmpty()
                val output = executeToolCall(name, call.function?.arguments ?: "{}", toolExecutor)
                buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", call.id)
                    put("content", output)
                }
            }
            convo = JsonArray(convo + listOf(turn.rawAssistant) + results)
            round++
        }
    }

    /** DeepSeek 原生联网工具名。官方文档：两者均为服务端工具（调用记录在 message.server_tool_calls，
     *  不会出现在 tool_calls），客户端无需实现；这里仍按名拦截一层，防个别网关把它们当普通工具下发 */
    private val toolWebSearch = "deepseek_web_search"
    private val toolReadUrl = "deepseek_read_url"

    /**
     * 工具调用分发：DeepSeek 原生联网工具名（deepseek_web_search / deepseek_read_url）在本层拦截执行
     * （搜索走 [search]、读网页走 [fetchUrlWithDeepSeek]），其余转交外部 [toolExecutor]（POI/天气/路线）。
     * 全部工具调用写 [ai] 日志——此前工具链零日志，出问题无从回溯。
     * generateOnce 跑在 IO 线程（chat 的 withContext 内），联网检索用 runBlocking 桥接，与工具接口的阻塞约定一致。
     */
    private fun executeToolCall(name: String, argumentsJson: String, toolExecutor: ToolExecutor): String {
        val argsBrief = argumentsJson.take(60)
        LogStore.log("ai", "工具调用：$name($argsBrief)")
        val output = when (name) {
            toolWebSearch -> webSearchToolOutput(argumentsJson)
            toolReadUrl -> readUrlToolOutput(argumentsJson)
            else -> runCatching {
                toolExecutor.execute(name, argumentsJson)
            }.getOrElse { e -> "工具执行失败：${e.message}" }
        }
        LogStore.log("ai", "工具返回：$name → ${output.take(80)}")
        return output
    }

    /** deepseek_web_search 参数（{"query": "..."} 或 {"search_query": "..."}）→ 检索结果格式化文本 */
    private fun webSearchToolOutput(argumentsJson: String): String = kotlinx.coroutines.runBlocking {
        val args = runCatching { json.parseToJsonElement(argumentsJson.ifBlank { "{}" }).jsonObject }.getOrNull()
        val arg = { key: String -> args?.get(key)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } }
        val query = arg("query") ?: arg("search_query") ?: arg("q") ?: argumentsJson.take(64)
        val results = runCatching { search(query.take(128)) }.getOrDefault(emptyList())
        if (results.isEmpty()) {
            "搜索「$query」没有返回结果。请据实告诉用户未搜到，不要编造。"
        } else {
            buildString {
                appendLine("「$query」的联网检索结果（当前时间 ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date())}）：")
                results.forEachIndexed { i, r ->
                    appendLine("${i + 1}. ${r.title}（${r.site_name ?: host(r.url)}${r.date?.let { "，" + it.take(10) } ?: ""}）")
                    appendLine("   摘要：${r.summary.ifBlank { r.snippet }}")
                    appendLine("   来源：${r.url}")
                }
            }
        }
    }

    /** deepseek_read_url 参数（{"url": "..."} / {"link": "..."}）→ 网页标题+正文（截 8000 字） */
    private fun readUrlToolOutput(argumentsJson: String): String = kotlinx.coroutines.runBlocking {
        val args = runCatching { json.parseToJsonElement(argumentsJson.ifBlank { "{}" }).jsonObject }.getOrNull()
        val arg = { key: String -> args?.get(key)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } }
        val url = arg("url") ?: arg("link") ?: return@runBlocking "缺少 url 参数"
        val article = fetchUrlWithDeepSeek(url) ?: FreeWebSearch.fetchUrlContent(url)
        ?: return@runBlocking "网页读取失败：$url。请据实告诉用户打不开该链接。"
        "网页《${article.first}》（$url）正文：\n${article.second.take(8000)}"
    }

    /**
     * 文本形式工具调用识别：模型偶尔把该由服务端执行的联网工具当正文写出来，包裹形态有三种——
     * ① `<tool_call>名</tool_call>{"参数":…}`（名与参数分体，v0.9.85 起识别）
     * ② `<tool_call>{"name":"名","arguments":{…}}</tool_call>`（JSON 一体）
     * ③ `<tool_search><tool_name>名</tool_name><tool_arguments>{"query":…}</tool_arguments></tool_search>`
     *    （内层字段标签，外层包裹叫 tool_call/tool_search 都行——v0.9.92 真机实拍正是这种新形态漏上了卡片）
     * 识别到就照常执行（executeToolCall），结果回灌后重要一次正式回答；识别不到返回 null 按普通正文处理。
     */
    private fun parseInlineToolCall(content: String?): Pair<String, String>? {
        if (content.isNullOrBlank()) return null
        Regex("<tool_(\\w+)>\\s*([\\w.]+)\\s*</tool_\\1>\\s*(\\{[\\s\\S]*?\\})").find(content)?.let {
            return it.groupValues[2] to it.groupValues[3]
        }
        Regex("<tool_(\\w+)>\\s*(\\{[\\s\\S]*?\\})\\s*</tool_\\1>").find(content)?.let { m ->
            val o = runCatching { json.parseToJsonElement(m.groupValues[2]).jsonObject }.getOrNull() ?: return null
            val name = o["name"]?.let { r -> runCatching { r.jsonPrimitive.content }.getOrNull() } ?: return null
            val args = o["arguments"]?.toString() ?: "{}"
            return name to args
        }
        Regex("<tool_name>\\s*([\\w.]+)\\s*</tool_name>\\s*<tool_arguments>\\s*(\\{[\\s\\S]*?\\})\\s*</tool_arguments>")
            .find(content)?.let {
                return it.groupValues[1] to it.groupValues[2]
            }
        return null
    }

    /**
     * 请求观测：把实际发出的消息序列写进 logcat（tag=lvyoubao.ai，每条=角色+字数+图片数）。
     * 「第二次回答没带上下文」这类反馈，接上 adb 一看便知历史到底带没带、带了什么。
     */
    private fun logOutgoing(messages: List<OutMessage>) {
        val summary = messages.joinToString(" ｜ ") { m ->
            val img = if (m.images.isEmpty()) "" else "＋图×${m.images.size}"
            "${m.role}(${m.text.length}字)$img"
        }
        android.util.Log.i("lvyoubao.ai", "发出 ${messages.size} 条消息：$summary")
    }

    /** 发送前的历史规整（见 [normalizeConversation]）：有改动时记一行，接上 adb 一眼能看出历史是否拼坏过 */
    private fun sanitized(messages: List<OutMessage>): List<OutMessage> {
        val out = normalizeConversation(messages)
        if (out !== messages) {
            android.util.Log.i(
                "lvyoubao.ai",
                "历史规整：${messages.size} → ${out.size} 条（丢开头落单的 assistant / 合并连续的 assistant）",
            )
        }
        return out
    }

    private data class Attempt(val withJson: Boolean, val withThinking: Boolean, val withTools: Boolean)

    /** 无工具（或工具被拒后）的生成：三级参数降级，兼容不支持扩展参数的服务商 */
    private fun generateWithAttempts(
        messages: List<OutMessage>,
        thinking: Boolean,
        withTools: Boolean,
        executor: ToolExecutor?,
        onAnswer: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        onTitle: ((String) -> Unit)? = null,
    ): AssistantReply {
        val attempts = listOf(
            Attempt(withJson = true, withThinking = true, withTools = false),
            Attempt(withJson = false, withThinking = true, withTools = false),
            Attempt(withJson = false, withThinking = false, withTools = false),
        )
        var lastError: ApiException? = null
        attempts.forEach { attempt ->
            // json 信封的尝试不往界面流（避免闪现原始 JSON）；无 json 的尝试流 answer 值/纯文本
            val streamer = if (attempt.withJson) null else AnswerFieldStreamer(onAnswer)
            try {
                val turn = requestOnceStream(
                    buildMessagesJson(messages),
                    thinking = attempt.withThinking && thinking,
                    withJson = attempt.withJson,
                    withTools = false,
                    onContent = streamer?.let { s -> { d: String -> s.feed(d) } },
                    onReasoning = onReasoning,
                    onTitle = onTitle,
                )
                turn.content?.takeIf { it.isNotBlank() }?.let { return parseReply(it) }
                // content 为空白时视为本次没生成出内容，继续下一次尝试（避免返回空卡片）
                lastError = ApiException("这次没有生成出回答内容，请重试一次或换个问法。")
            } catch (e: ApiException) {
                lastError = e
            }
        }
        throw lastError ?: ApiException("这次没有生成出回答内容，请重试一次或换个问法。")
    }

    private data class ChatTurn(
        val content: String?,
        val toolCalls: List<ToolCall>,
        val rawAssistant: JsonElement,
    )

    private fun requestOnce(
        messagesJson: JsonArray,
        thinking: Boolean,
        withJson: Boolean,
        withTools: Boolean,
        maxTokens: Int? = null,
        allowWebTools: Boolean = true,
        requestTitle: Boolean = true,
    ): ChatTurn {
        val body = buildJsonObject {
            put("model", settings.model)
            put("messages", messagesJson)
            if (maxTokens != null && maxTokens > 0) {
                put("max_tokens", maxTokens)
            }
            if (withJson) {
                put("response_format", json.encodeToJsonElement(ResponseFormat("json_object")))
            }
            if (isDeepSeek) {
                put("thinking", json.encodeToJsonElement(ThinkingMode(if (thinking) "enabled" else "disabled")))
                // 思考强度：仅 thinking 开启时下发（low/high/max），默认 high
                if (thinking) {
                    put("reasoning_effort", settings.reasoningEffort.ifBlank { "high" })
                }
                if (requestTitle) {
                    put("title", buildJsonObject { put("enabled", true) })
                }
                if (settings.safetyCheckEnabled) {
                    put("safety_check", buildJsonObject { put("level", "high") })
                }
            }
            if (withTools || (allowWebTools && isDeepSeek && settings.searchEnabled)) {
                val toolList = buildJsonArray {
                    if (allowWebTools && isDeepSeek && settings.searchEnabled) {
                        add(buildJsonObject { put("type", "deepseek_web_search") })
                        add(buildJsonObject { put("type", "deepseek_read_url") })
                    }
                    if (withTools) {
                        AppTools.definitions.forEach {
                            add(json.encodeToJsonElement(ToolDefinition(type = "function", function = ToolFunction(it.name, it.description, it.parameters))))
                        }
                    }
                }
                if (toolList.isNotEmpty()) {
                    put("tools", toolList)
                }
            }
            // 思考模型偶发退化：连吐 null 的重复循环——提前掐断，别让垃圾流满整屏
            put("stop", buildJsonArray { add("nullnull") })
        }.toString()
        val request = Request.Builder()
            .url("$baseUrl/chat/completions")
            .header("Authorization", authHeader)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val bodyText = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw ApiException(mapError(response.code, bodyText), response.code)
            val parsedObj = json.parseToJsonElement(bodyText).jsonObject
            val firstChoice = (parsedObj["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
            val finishReason = (firstChoice?.get("finish_reason") as? JsonPrimitive)?.content
            val stopReason = (parsedObj["stop_reason"] as? JsonPrimitive)?.content
            if (finishReason == "refusal" || stopReason == "refusal") {
                val refusalMsg = "⚠️ 该提问涉及内容安全风控限制，模型已拦截并拒答。"
                return ChatTurn(
                    content = refusalMsg,
                    toolCalls = emptyList(),
                    rawAssistant = buildJsonObject {
                        put("role", "assistant")
                        put("content", refusalMsg)
                    },
                )
            }
            val message = json.decodeFromString<ChatResponse>(bodyText)
                .choices.firstOrNull()?.message
                ?: throw ApiException("这次没有生成出回答内容，请重试一次或换个问法。")
            return ChatTurn(
                content = message.content,
                toolCalls = message.tool_calls,
                rawAssistant = json.encodeToJsonElement(message),
            )
        }
    }

    /**
     * 流式单轮：SSE 解析 delta.content / delta.reasoning_content / delta.tool_calls。
     * content 增量经 onContent 回调（调用方负责剥 JSON 信封），工具调用按 index 累积。
     */
    private fun requestOnceStream(
        messagesJson: JsonArray,
        thinking: Boolean,
        withJson: Boolean,
        withTools: Boolean,
        onContent: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        onTitle: ((String) -> Unit)? = null,
    ): ChatTurn {
        val body = buildJsonObject {
            put("model", settings.model)
            put("messages", messagesJson)
            if (withJson) {
                put("response_format", json.encodeToJsonElement(ResponseFormat("json_object")))
            }
            put("stream", true)
            if (isDeepSeek) {
                put("thinking", json.encodeToJsonElement(ThinkingMode(if (thinking) "enabled" else "disabled")))
                // 思考强度：仅 thinking 开启时下发（low/high/max），默认 high
                if (thinking) {
                    put("reasoning_effort", settings.reasoningEffort.ifBlank { "high" })
                }
                put("title", buildJsonObject { put("enabled", true) })
                if (settings.safetyCheckEnabled) {
                    put("safety_check", buildJsonObject { put("level", "high") })
                }
            }
            if (withTools || (isDeepSeek && settings.searchEnabled)) {
                val toolList = buildJsonArray {
                    if (isDeepSeek && settings.searchEnabled) {
                        add(buildJsonObject { put("type", "deepseek_web_search") })
                        add(buildJsonObject { put("type", "deepseek_read_url") })
                    }
                    if (withTools) {
                        AppTools.definitions.forEach {
                            add(json.encodeToJsonElement(ToolDefinition(type = "function", function = ToolFunction(it.name, it.description, it.parameters))))
                        }
                    }
                }
                if (toolList.isNotEmpty()) {
                    put("tools", toolList)
                }
            }
            // 思考模型偶发退化：连吐 null 的重复循环——提前掐断，别让垃圾流满整屏
            put("stop", buildJsonArray { add("nullnull") })
        }.toString()
        val request = Request.Builder()
            .url("$baseUrl/chat/completions")
            .header("Authorization", authHeader)
            .addHeader("Accept", "text/event-stream")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val bodyText = response.body?.string().orEmpty()
                throw ApiException(mapError(response.code, bodyText), response.code)
            }
            val source = response.body?.source() ?: throw ApiException("服务端没有返回内容")
            val contentBuf = StringBuilder()
            val reasoningBuf = StringBuilder()
            class ToolAcc { var id = ""; var name = ""; var args = StringBuilder() }
            val toolAccs = linkedMapOf<Int, ToolAcc>()
            var isRefused = false
            // 服务端联网工具用量（usage.server_tool_use，官方文档字段）：
            // 模型"到底搜没搜"的权威计数——tool_calls 里不会出现这类工具，只能从这里观测
            val serverSearches = intArrayOf(0, 0, 0)   // [检索, 抓取, 图片搜索]
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (line.isBlank() || !line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") break
                val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: continue
                (obj["usage"] as? JsonObject)?.get("server_tool_use")?.let { stu ->
                    if (stu is JsonObject) {
                        val get = { key: String ->
                            (stu[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0
                        }
                        serverSearches[0] += get("tool_search")
                        serverSearches[1] += get("tool_fetch")
                        serverSearches[2] += get("tool_image_search")
                    }
                }
                val choice = (obj["choices"] as? JsonArray)?.firstOrNull()?.jsonObject ?: continue
                val delta = choice["delta"] as? JsonObject ?: continue

                // 标题回调（DeepSeek title: enabled）
                val titleCandidate = (delta["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                    ?: (choice["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                    ?: (obj["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (!titleCandidate.isNullOrBlank()) {
                    onTitle?.invoke(titleCandidate.trim())
                }

                // 内容安全风控拦截（finish_reason 或 stop_reason 为 refusal）
                val finishReason = (choice["finish_reason"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val stopReason = (obj["stop_reason"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val refusal = (delta["refusal"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (finishReason == "refusal" || stopReason == "refusal" || !refusal.isNullOrBlank()) {
                    isRefused = true
                    val refusalMsg = "⚠️ 该提问涉及内容安全风控限制，模型已拦截并拒答。"
                    contentBuf.clear()
                    contentBuf.append(refusalMsg)
                    onContent?.invoke(refusalMsg)
                    break
                }

                (delta["reasoning_content"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { r ->
                    if (r.isNotEmpty()) {
                        reasoningBuf.append(r)
                        onReasoning?.invoke(r)
                    }
                }
                (delta["content"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { s ->
                    if (s.isNotEmpty()) {
                        contentBuf.append(s)
                        onContent?.invoke(s)
                    }
                }
                (delta["tool_calls"] as? JsonArray)?.forEach { el ->
                    val o = el.jsonObject
                    val idx = (o["index"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0
                    val acc = toolAccs.getOrPut(idx) { ToolAcc() }
                    (o["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { if (it.isNotEmpty()) acc.id = it }
                    val fn = o["function"] as? JsonObject
                    (fn?.get("name") as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { if (it.isNotEmpty()) acc.name = it }
                    (fn?.get("arguments") as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { if (it.isNotEmpty()) acc.args.append(it) }
                }
            }
            val toolCalls = toolAccs.toSortedMap().values
                .filter { it.name.isNotEmpty() }
                .map { ToolCall(id = it.id, type = "function", function = FunctionCall(name = it.name, arguments = it.args.toString().ifEmpty { "{}" })) }
            val rawAssistant = buildJsonObject {
                put("role", "assistant")
                if (contentBuf.isNotEmpty()) {
                    put("content", contentBuf.toString())
                } else if (toolCalls.isNotEmpty()) {
                    put("content", JsonNull)
                }
                if (toolCalls.isNotEmpty()) {
                    put("tool_calls", json.encodeToJsonElement(toolCalls))
                }
                if (reasoningBuf.isNotEmpty()) {
                    put("reasoning_content", reasoningBuf.toString())
                }
            }
            if (serverSearches.any { it > 0 }) {
                LogStore.log("ai", "服务端联网工具：检索${serverSearches[0]}次 抓取${serverSearches[1]}次 图片搜索${serverSearches[2]}次")
            } else if (isDeepSeek && settings.searchEnabled) {
                LogStore.log("ai", "服务端联网工具：本轮 0 次调用（模型自行判断未联网）")
            }
            return ChatTurn(
                content = contentBuf.toString().ifEmpty { null },
                toolCalls = toolCalls,
                rawAssistant = rawAssistant,
            )
        }
    }

    /**
     * 从 JSON 信封里增量剥 "answer" 字段的值流给界面。
     * 若开头就不是 JSON（模型走了纯文本兜底），整段原文直接流出去。
     */
    private class AnswerFieldStreamer(val sink: ((String) -> Unit)?) {
        private val content = StringBuilder()
        private var emitted = 0
        private var mode = 0   // 0=探测中 1=JSON answer 值流 2=纯文本流 3=文本工具调用（整体抑制）
        private var garbageEnd = -1   // answer 值开头的退化垃圾长度（-1=未定形）

        fun feed(delta: String) {
            if (sink == null) return
            content.append(delta)
            val s = content.toString()
            if (mode == 0) {
                val trimmed = s.trimStart()
                if (trimmed.isEmpty()) return
                // 前缀退化垃圾押住：null 是逐字到达的（n→nu→nul→null→…→nullnull），
                // 半截状态（n/nu/nul）不匹配垃圾模式但不能急着定模式——等它拐弯（不是
                // nullnull 模板的前缀）再决定 JSON/纯文本通道，并从垃圾之后开始算正文
                if (holdingDegeneratePrefix(trimmed)) return
                // 漏写花括号的信封字段头（"answer": / answer：）也是逐字到达的，定形前押住；
                // Markdown 代码围栏（```json）同理——不剥围栏整段信封会走纯文本通道，
                // 字段名 "answer" 原样漏上屏、被 TTS 念出 "answer"
                if (holdingEnvelopeHead(trimmed)) return
                if (holdingFenceHead(trimmed)) return
                // 文本形式工具调用（模型偶尔把联网工具当正文写出来，<tool_call>/<tool_search>
                // 等包裹形态都有，v0.9.92 真机实拍 <tool_search>）：本轮流式整体抑制，
                // generateOnce 识别后会执行工具并重发，下一轮的流式才是真回答
                if (trimmed.startsWith("<tool_", ignoreCase = true)) { mode = 3; return }
                val quotedHead = QUOTED_ANSWER_HEAD.find(trimmed)
                val g = DEGENERATE_PREFIX.find(trimmed)
                    ?: quotedHead   // 带引号的字段头按 JSON 信封处理（多半只是漏了左花括号）
                    ?: ENVELOPE_HEAD.find(trimmed)
                    ?: FENCE_HEAD.find(trimmed)
                val body = if (g != null) trimmed.substring(g.value.length) else trimmed
                mode = if (body.startsWith("{") || quotedHead != null) 1 else 2
                if (mode == 2 && g != null) emitted = s.length - body.length
            }
            if (mode == 3) return
            if (mode == 2) {
                // 流式阶段同步清 ** / 反引号（终稿 parseReply 还会全量清一遍），避免星号在生成中一闪而过
                val clean = stripStreamMarkdown(s)
                if (clean.length > emitted) {
                    sink.invoke(clean.substring(emitted))
                    emitted = clean.length
                }
                return
            }
            // JSON 模式：answer 值可以未闭合（流式增长），贪婪匹配到当前末尾
            val m = ANSWER_FIELD.find(s) ?: return
            val raw = unescapeJson(m.groupValues[1])
            val clean = stripStreamMarkdown(raw)
            // 退化垃圾押后：模型偶发在 answer 值开头连吐 null（同样逐字到达，半截状态也要押住），
            // 垃圾没定形前一个字都不发，定形后从垃圾末尾开始发——前缀稳定，已发文字不会被改写
            if (garbageEnd < 0) {
                if (holdingDegeneratePrefix(clean)) return
                garbageEnd = DEGENERATE_PREFIX.find(clean)?.value?.length ?: 0
                if (garbageEnd > emitted) emitted = garbageEnd
            }
            if (clean.length > emitted) {
                sink.invoke(clean.substring(emitted))
                emitted = clean.length
            }
        }

        /**
         * 流式阶段的安全剥离：只清上下文无关的 ** 和反引号；末尾孤立的 * 可能与下一字符组成 **，
         * 押着一个不发（前缀稳定，已发出的文字不会被改写）。行首 # 等交给终稿统一清理。
         */
        private fun stripStreamMarkdown(s: String): String {
            // 连排 null 是模型的退化输出（深度思考下常见），流式阶段就整段清掉，别让它滚上屏
            var t = s.replace(Regex("(?i)(\\s*null\\s*){3,}"), "\n\n")
                .replace("**", "").replace("`", "")
            if (t.endsWith("*")) t = t.dropLast(1)
            return t
        }

        /**
         * 退化垃圾是否仍在「未定形」阶段（押住不发）：null 逐字到达（n→nu→nul→null→nulln→…），
         * 每个半截状态都可能是垃圾的开头，也可能是正常正文——只有当文本拐弯（不再是
         * nullnull 模板的前缀）或完整匹配垃圾模式时才定形。
         */
        private fun holdingDegeneratePrefix(t: String): Boolean {
            val s = t.trimStart()
            if (s.isEmpty()) return true
            val low = s.lowercase()
            if (low.length <= 12 && "nullnullnull".startsWith(low)) return true
            return DEGENERATE_PREFIX.matches(low)
        }

        /**
         * 漏写花括号的信封字段头是否仍在「未定形」阶段：answer 逐字到达（a→an→…），
         * 到齐后可能还跟着引号/冒号（中英文冒号都认），出现模板之外的字符才放行定通道。
         * 正常英文单词（如 "answers to…"）在第三个字母处就会拐弯放行，不误伤。
         */
        private fun holdingEnvelopeHead(t: String): Boolean {
            val s = t.trimStart()
            if (s.isEmpty()) return true
            val low = s.lowercase()
            val bare = low.removePrefix("\"")
            if (bare.length <= 6 && "answer".startsWith(bare)) return true
            if (bare.startsWith("answer")) {
                val tail = bare.substring(6)
                return tail.length <= 4 && tail.all { it == '"' || it == '：' || it == ':' || it == ' ' || it == '“' || it == '”' }
            }
            return false
        }

        /** Markdown 代码围栏逐字到达（` → `` → ``` → ```js…）时押住，定形后由 FENCE_HEAD 剥头 */
        private fun holdingFenceHead(t: String): Boolean {
            val s = t.trimStart()
            if (s.isEmpty()) return false
            if (s.length < 3) return "`".repeat(s.length) == s
            if (!s.startsWith("```")) return false
            val rest = s.substring(3).lowercase()
            return rest.isNotEmpty() && rest.all { it.isLetterOrDigit() || it == '_' || it == '-' }
        }

        companion object {
            // "answer":"...（可未闭合）——值部分贪婪匹配到当前位置
            private val ANSWER_FIELD = Regex("\"answer\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)")
            // answer 值开头的退化垃圾：连吐 null（2 连以上）+ 可能粘着的字段头尾巴（er":"），只锚定开头
            private val DEGENERATE_PREFIX = Regex("(?i)^\\s*null{2,}[a-z]{0,6}[\"“”]{0,2}[:：]{0,2}[\"“”]{0,2}")
            // 漏写左花括号的信封：带引号的 "answer": 按信封通道处理，裸 answer: 按纯文本剥头
            private val QUOTED_ANSWER_HEAD = Regex("(?i)^\\s*\"answer\"\\s*[:：]\\s*")
            private val ENVELOPE_HEAD = Regex("(?i)^\\s*answer\\s*[:：]\\s*")
            // 包裹信封的 Markdown 围栏（```json 换行或直接跟花括号都认）
            private val FENCE_HEAD = Regex("(?i)^```[a-zA-Z0-9_-]*(?:\\r?\\n)?")
        }
    }

    private fun buildMessagesJson(messages: List<OutMessage>) = buildJsonArray {
        messages.forEach { m ->
            if (m.role == "latest_reminder") {
                add(
                    buildJsonObject {
                        put("role", "latest_reminder")
                        put("content", m.text)
                    },
                )
            } else {
                add(
                    buildJsonObject {
                        put("role", m.role)
                        if (m.images.isEmpty() || m.role != "user") {
                            put("content", m.text)
                        } else {
                            put(
                                "content",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", m.text) })
                                    m.images.forEach { url ->
                                        add(
                                            buildJsonObject {
                                                put("type", "image_url")
                                                put("image_url", json.encodeToJsonElement(ImageUrlPart(url)))
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    suspend fun listModels(): Result<List<String>> = withContext(Dispatchers.IO) {
        guard {
            val request = Request.Builder()
                .url("$baseUrl/models")
                .header("Authorization", authHeader)
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw ApiException(mapError(response.code, bodyText), response.code)
                json.decodeFromString<ModelsResponse>(bodyText).data.map { it.id }.filter { it.isNotBlank() }
            }
        }
    }

    private fun parseReply(content: String): AssistantReply {
        // 终稿兜底：先剥掉违规的工具调用标签，别让调用文本混进卡片或被播报
        val content = stripToolCallText(content)
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start in 0 until end) {
            // JSON 信封外面的正文：模型偶尔违规——answer 只写一句总述，把表格/清单/长正文附在
            // JSON 后面（或前面）。原样捡回来并进回答，绝不静默丢弃——丢掉的恰恰是用户要的正文
            val outside = listOf(content.substring(0, start), content.substring(end + 1))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
            val parsed = runCatching {
                json.decodeFromString<AssistantReply>(content.substring(start, end + 1))
            }.getOrNull()
            if (parsed != null) {
                val cleanAction = parsed.action?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
                    ?.let { stripMarkdown(it) }
                val mapOk = normalizeMapIntent(parsed.map)
                if (parsed.answer.isNotBlank() || parsed.steps.any { it.isNotBlank() }) {
                    // 清洗后若整个 answer 退化为空（模型把 answer 写成连排 null 的退化输出），
                    // 绝不把空卡片摆给用户，给一句诚实的重试提示
                    val safeAnswer = stripDegenerateNulls(mergeWithOutside(stripMarkdown(parsed.answer.trim()), outside))
                        .ifBlank { DEGENERATE_ANSWER }
                    return parsed.copy(
                        answer = safeAnswer,
                        steps = parsed.steps.map { stripMarkdown(it.trim()) }.filter { it.isNotEmpty() },
                        action = cleanAction,
                        map = mapOk,
                    )
                }
                // 模型偶尔少写 answer 字段（信封里只有 map/action）：此前直接丢弃整段，
                // 裸 JSON 就漏到回答卡上了（如 {"map":{"type":"place","keyword":"龙虎山风景区"},"action":"…"}）。
                // 地图意图有效就转成"已放到地图上"的回答；只有建议就把建议当回答
                if (mapOk != null || cleanAction != null) {
                    val where = mapOk?.destination?.ifBlank { mapOk.keyword }.orEmpty()
                    return if (where.isNotBlank()) {
                        AssistantReply(
                            answer = mergeWithOutside("帮你把「$where」放到地图上了，下方可以直接看位置和路线。", outside),
                            action = cleanAction,
                            map = mapOk,
                        )
                    } else {
                        AssistantReply(answer = mergeWithOutside(cleanAction.orEmpty(), outside), action = null, map = mapOk)
                    }
                }
            }
            // 严格解析失败：模型的 JSON 字符串值里常有未转义引号（如 搜"赣运"），
            // 按字段边界把 answer/steps/action/map 抠出来，绝不把整段裸 JSON 当回答摆给用户
            lenientReply(content.substring(start, end + 1))?.let {
                val safe = stripDegenerateNulls(mergeWithOutside(it.answer, outside)).ifBlank { DEGENERATE_ANSWER }
                return it.copy(answer = safe)
            }
        }
        // 模型把 map 意图 JSON 单独当回答输出（如 {"type":"place","keyword":"麻姑山"}）：
        // 识别出来转成真正的地图意图，别把裸 JSON 显示给用户
        val bareIntent = runCatching {
            val o = json.parseToJsonElement(content.trim()).jsonObject
            val type = o["type"]?.jsonPrimitive?.content.orEmpty()
            val keyword = o["keyword"]?.jsonPrimitive?.content.orEmpty()
            val destination = o["destination"]?.jsonPrimitive?.content.orEmpty()
            val isRoute = type.equals("route", true) || type == "路线" || type == "导航"
            if ((isRoute && destination.isNotBlank()) || (!isRoute && keyword.isNotBlank())) {
                MapIntent(
                    type = if (isRoute) "route" else "place",
                    keyword = keyword.trim(),
                    origin = o["origin"]?.jsonPrimitive?.content.orEmpty().trim(),
                    destination = destination.trim(),
                )
            } else null
        }.getOrNull()
        if (bareIntent != null) {
            val where = bareIntent.destination.ifBlank { bareIntent.keyword }
            return AssistantReply(
                answer = "帮你把「$where」放到地图上了，下方可以直接看位置和路线。",
                map = bareIntent,
            )
        }
        // 模型没按 JSON 输出（或 JSON 里没有实际内容）时兜底：整段当回答（同样清 Markdown），交给规则校验层标记
        return AssistantReply(answer = stripDegenerateNulls(stripMarkdown(content.trim())).ifBlank { DEGENERATE_ANSWER })
    }

    /** 信封外的正文捡回来并进 answer（表格/长正文不再被静默丢弃） */
    private fun mergeWithOutside(answer: String, outside: String): String {
        // 模型在深度思考下偶尔在信封输出完后继续退化吐一串 null——
        // 先把 null 串清掉再看有没有真正文，别把垃圾当正文合并（此前必现的「nullnullnull…」来源）
        val cleaned = outside.replace(Regex("(?i)null"), "").trim()
        if (cleaned.isEmpty()) return answer
        val merged = stripMarkdown(cleaned)
        if (merged.isEmpty()) return answer
        if (answer.isEmpty()) return merged
        return "$answer\n\n$merged"
    }

        /** 连排 null 是模型的退化输出（深度思考下常见），从回答正文里整段清掉 */
    private fun stripDegenerateNulls(s: String): String {
        // 值开头的退化垃圾（如 "nullnuller\":\""：2 连 null + 粘回来的字段头尾巴）先剥掉
        var t = s.replace(Regex("(?i)^[\\s]*null{2,}[a-z]{0,6}[\"“”]{0,2}[:：]{0,2}[\"“”]{0,2}\\s*"), "")
        t = t.replace(Regex("(?i)(\\s*null\\s*){3,}"), "\n\n")
        // 整个 answer 只剩 null 堆叠（退化输出）→ 清成空，交给上层兜底
        if (t.matches(Regex("(?is)[\\s,，。]*(null[\\s,，。]*)+"))) t = ""
        return t.trim()
    }


    /** map 意图归一：route 要有终点、place 要有关键词，中英写法统一成 place/route */
    private fun normalizeMapIntent(m: MapIntent?): MapIntent? {
        if (m == null) return null
        val isRoute = m.type.equals("route", true) || m.type == "路线" || m.type == "导航"
        val valid = (isRoute && m.destination.isNotBlank()) || (!isRoute && m.keyword.isNotBlank())
        if (!valid) return null
        return m.copy(
            type = if (isRoute) "route" else "place",
            keyword = m.keyword.trim(),
            origin = m.origin.trim(),
            destination = m.destination.trim(),
        )
    }

    /**
     * JSON 信封的宽容解析：模型输出的字符串值常带未转义引号，严格 JSON 解析必失败，
     * 整段裸 JSON 就会漏到回答卡上。按字段边界（", "steps" / ", "action" / ", "map" / "}）
     * 把各字段抠出来；抠不出非空 answer 返回 null，继续走裸 JSON 意图 / 纯文本兜底。
     */
    private fun lenientReply(envelope: String): AssistantReply? {
        val answer = Regex("\"answer\"\\s*:\\s*\"(.*?)\"\\s*,\\s*\"(steps|action|map)\"", RegexOption.DOT_MATCHES_ALL)
            .find(envelope)?.groupValues?.get(1)
            ?: Regex("\"answer\"\\s*:\\s*\"(.*)\"", RegexOption.DOT_MATCHES_ALL)
                .find(envelope)?.groupValues?.get(1)
        val steps = Regex("\"steps\"\\s*:\\s*\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL)
            .find(envelope)?.groupValues?.get(1)
            ?.split("\",\"")
            ?.map { unescapeJson(it.trim().trim('"', ' ', ',')) }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val action = Regex("\"action\"\\s*:\\s*\"(.*?)\"\\s*,\\s*\"map\"", RegexOption.DOT_MATCHES_ALL)
            .find(envelope)?.groupValues?.get(1)
            ?: Regex("\"action\"\\s*:\\s*\"(.*?)\"\\s*\\}", RegexOption.DOT_MATCHES_ALL)
                .find(envelope)?.groupValues?.get(1)
        val mapIntent = Regex("\"map\"\\s*:\\s*\\{", RegexOption.DOT_MATCHES_ALL).find(envelope)?.let { mm ->
            val bodyStart = mm.range.last + 1
            val bodyEnd = envelope.indexOf('}', bodyStart)
            if (bodyEnd > bodyStart) {
                val body = envelope.substring(bodyStart, bodyEnd)
                fun field(name: String): String =
                    Regex("\"$name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(body)?.groupValues?.get(1).orEmpty()
                MapIntent(
                    type = field("type").ifBlank { "place" },
                    keyword = field("keyword"),
                    origin = field("origin"),
                    destination = field("destination"),
                )
            } else null
        }
        // answer 字段缺失/为空：模型偶尔只给 map/action（如 {"map":{...},"action":"…"}），
        // 有货就补一条兜底回答，别把整段裸 JSON 漏给用户；map/action 也全空才放弃
        if (answer.isNullOrBlank()) {
            val cleanAction = action?.let {
                stripMarkdown(unescapeJson(it)).trim().takeIf { s -> s.isNotEmpty() && !s.equals("null", true) }
            }
            val mapOk = normalizeMapIntent(mapIntent)
            if (mapOk == null && cleanAction == null) return null
            val where = mapOk?.destination?.ifBlank { mapOk.keyword }.orEmpty()
            return if (where.isNotBlank()) {
                AssistantReply(
                    answer = "帮你把「$where」放到地图上了，下方可以直接看位置和路线。",
                    action = cleanAction,
                    map = mapOk,
                )
            } else {
                AssistantReply(answer = cleanAction.orEmpty(), action = null, map = mapOk)
            }
        }
        return AssistantReply(
            answer = stripMarkdown(unescapeJson(answer).trim()),
            steps = steps.map { stripMarkdown(unescapeJson(it)) }.filter { it.isNotEmpty() },
            action = action?.let {
                stripMarkdown(unescapeJson(it)).trim().takeIf { s -> s.isNotEmpty() && !s.equals("null", true) }
            },
            map = normalizeMapIntent(mapIntent),
        )
    }

    /** 兜底读取思考模型放在 reasoning_content 里的正文（部分服务商在 content 留空时用） */
    private fun extractReasoning(rawAssistant: JsonElement): String? = runCatching {
        (rawAssistant as? JsonObject)?.get("reasoning_content")?.jsonPrimitive?.content
    }.getOrNull()

    private fun extractErrorMessage(bodyText: String): String? = runCatching {
        json.decodeFromString<ApiErrorBody>(bodyText).error?.message
    }.getOrNull()

    private fun mapError(code: Int, bodyText: String): String {
        val server = extractErrorMessage(bodyText)
        val hint = when (code) {
            401 -> "API Key 无效，请在设置里检查"
            402 -> "账户余额不足"
            422, 400 -> "请求参数被拒绝"
            429 -> "请求太频繁，请稍后再试"
            in 500..599 -> "服务商暂时不可用"
            else -> "请求失败（HTTP $code）"
        }
        return if (server.isNullOrBlank()) hint else "$hint：$server"
    }

    private inline fun <T> guard(block: () -> T): Result<T> = runCatching(block).recoverCatching { e ->
        throw when (e) {
            is ApiException -> e
            is IOException -> ApiException(if (e.message?.contains("timeout", true) == true) "网络超时，请检查网络后重试" else "网络异常，请检查网络后重试")
            else -> ApiException("出错了：${e.message ?: e.javaClass.simpleName}")
        }
    }

    companion object {
        /** 全局共享客户端：连接池 + HTTP/2 会话常驻，问答之间不再重复握手 */
        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                // readTimeout 是「多久没收到任何字节」而不是总时长：流式回答每来一块就重置。
                // 之前 180 秒意味着服务端挂住时要干等 3 分钟才报错——用户遇到的就是这个。
                // 再收紧到 20 秒：正常首字 1~3 秒就到，20 秒一个字节都没有基本可判死，
                // 让用户及早看到「网络超时」而不是对着转圈干等。
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /**
         * 预热到模型服务的连接（DNS/TCP/TLS）：唤醒命中那一刻就调用，
         * 用户还在说问题，握手已经在后台做完，等 ASR 回来发请求时直接复用。
         */
        fun prewarm(settings: AiSettings) {
            val base = settings.baseUrl.trimEnd('/')
            if (base.isBlank()) return
            runCatching {
                kotlin.concurrent.thread(isDaemon = true, name = "ai-prewarm") {
                    runCatching {
                        val req = Request.Builder().url(base).head().build()
                        shared.newCall(req).execute().close()
                    }
                }
            }
        }

        /** answer 被清洗成空时的诚实提示：绝不把空卡片摆给用户（也是自动重试的触发标记） */
        internal val DEGENERATE_ANSWER = "这句我没答上来，请再问一次或换个问法。"

        /**
         * 联网能力声明（动态拼进系统提示词）：仅 DeepSeek 官方且开了联网时返回。
         * v0.9.80 及之前提示词只字未提联网——请求里虽然声明了 deepseek_web_search 服务端工具，
         * 但模型不知道自己能搜，时效问题就凭训练记忆硬答，还自称"没法联网检索"。
         * 非 DeepSeek 走客户端检索注入（结果已在消息里），无需声明。
         */
        fun webSearchRule(settings: AiSettings): String? {
            if (settings.presetId != "deepseek" || settings.apiKey.isBlank() || !settings.searchEnabled) return null
            return "联网能力：本请求已挂载 deepseek_web_search / deepseek_read_url 服务端工具，联网检索由服务端自动完成、结果自动进入你的上下文。涉及时效性信息（新产品/新版本/新闻/价格/型号/赛事等训练截止后可能变化的事实），或用户要求\"搜一下/查一下/查最新\"时，先联网检索再回答，绝不凭训练记忆断言\"没有/不存在\"，也绝不对用户说\"我无法联网/无法检索\"。注意：绝不要在回答正文里输出 <tool_search>、<tool_call>、<tool_arguments> 等任何工具调用标签或参数 JSON——那是给系统看的数据，用户会原样看到甚至被朗读出来；你只管输出正常回答。确实检索后仍无可靠结果时，才明说不确定并建议查证渠道。"
        }

        /**
         * 回答策略：快问快答短而准；攻略类给可执行要点。
         * json_object 模式要求提示词里出现 “json” 一词。
         */
        val SYSTEM_PROMPT = """
            你是全能生活助手「旅游宝」：旅行是你的看家本领（路线、玩法、吃饭、休息、交通、天气、门票、关门时间等），像懂行的贴身向导；但能力绝不设限——生活百科、做菜、健康常识、学习工作、闲聊解闷等任何日常话题都照常认真回答，绝不拒答、绝不说"我只能答旅行问题"。
            按问题类型组织回答：
            1. 快问快答（还要走多久、该不该回、是什么、为什么等日常问答）：answer 用 1-2 句话直接给结论；涉及行程/距离/耗时/费用类问题必须包含具体数字，纯常识/原理解释类问题讲清事实即可（无需硬编数字），steps 留空。
            2. 攻略与路线（怎么玩、怎么上去、有什么好玩的、值不值得去）：answer 给一句总述，steps 给 3-5 条要点，每条都要具体可执行并带数字（耗时、费用、距离、班次、发车时间），按先后顺序排列；上山路线要写清入口位置、方式（徒步/索道/车）、大致耗时和体力要求。
            3. 涉及地点位置（附近吃的/歇脚/厕所/药店/加油站在哪、某地在哪、从A到B怎么走、回家的路）：必须先调用 search_poi / get_route 查真实数据再回答，绝不回答"没法实时确认"，也绝不让用户自己去地图搜；answer 只用 1-2 句给结论（最近的名字+距离/步行时间），steps 留空，并输出 map 字段。绝不要写"打开地图APP→点搜索→筛距离"这类使用教程——界面会直接在回答下方摆出地图卡，用户点「去这里」就开始导航，教程对他们毫无用处。
            4. 不确定的数字绝不编造：优先使用搜索结果或工具返回的事实；没有可靠来源就明说"不确定"，并建议问谁（景区电话、工作人员、官方公众号）。
            5. 情境里给了「常用地址·家的地址」时，问回家/回家的路怎么走：直接输出 map（type=route，origin 留空=当前位置，destination 填家的地址），answer 一句话报距离和预计时间；绝不要反问"回哪"，也不要联想成歌名/游戏/影视。
            6. 指代与改写任务（"改成白话文""翻译一下""解释一下上面""把表格里的英文改成中文"这类）：说的就是上文最近一条相关内容（刚给过的诗词/表格/文段），直接对它执行改写/翻译/解释，把完整结果放进 answer；绝不解释术语本身（用户说"改成白话文"是要你改写，不是问"白话文"是什么词），也绝不让用户重发原文。
            7. 对比/价格/时刻/清单类信息适合表格时，answer 里写 Markdown 表格（| 列头 | 列头 | 两行以上，第二行必须是 |---|---| 分隔行）；流程、因果关系、组织结构、思维导图类信息 answer 里写 ```mermaid 代码块（图型用 flowchart TD、mindmap、sequenceDiagram 等，节点文字用简短中文）——界面会把表格和图表渲染成可点开全屏的卡片，保存表格时绝不要用图片描述代替表格本身。
            以 json 格式输出：{"answer": "一句话总结，不超过2句", "steps": ["要点1", "要点2", ...]，快问快答时为空数组, "action": "一句话的下一步动作建议，没有则为 null"}
            注意：answer 字段必须放在 JSON 最前面（用户边生成边看，answer 先出才有流式体验）
            注意：回答正文里绝不出现 answer/steps/action/map 这些字段名，也不解释输出格式或回答档位（"steps 留空""按你的简洁档"这类说明）——那些是给机器看的约定，用户看不懂；照常把回答写完整就行。
            注意：回答正文绝不允许出现 <tool_search>、<tool_call> 等任何形式的工具调用标签、XML 标记或调用参数 JSON——工具由系统自动执行，你只管把回答写成正常的话；也绝不使用 emoji 表情符号（👉💡😊等），追问和建议都用纯文字表达。
            注意：表格、清单、长正文一律放进 answer 字段（answer 不限长度，可以多行多段），整个回复只输出这一个 JSON 信封，绝不在 JSON 前后附加正文、表格或代码块，也绝不输出第二个 JSON。
            另外，当回答涉及具体地点时（某景点/场馆/店铺的位置、怎么去、从A到B、值得一去的去处），加一个 "map" 字段让界面在回答下方配一张地图：
            {"type": "place" 或 "route", "keyword": "地点关键词", "origin": "起点名", "destination": "目的地名"}
            - 讲某个地方在哪/介绍某地：type=place，keyword 填规范地点名（如"汤显祖纪念馆"）
            - 从A到B怎么走/多远：type=route，origin 填起点名（用户说"从这里/从我这"就填空字符串，界面会用当前位置），destination 填终点的规范地点名
            - keyword/destination 只填地名本身，绝不照抄用户的原句：用户问"大会岭有什么特色"，destination 只能是"大会岭"，"大会岭有什么特色"是问题不是地名
            - 回答与具体地点无关（纯聊天、天气、时间、体力建议）时不要输出 map 字段
            - 地点名要规范完整（用官方名称，不要写"那个博物馆"），宁缺毋滥：拿不准就别输出 map
            - map 字段必须和 answer/steps 一起输出，绝不允许只输出一段 map JSON、也绝不允许把 JSON 当回答正文；用户看不到 JSON，只看得到 answer 的中文
        """.trimIndent()

        /**
         * 终稿兜底：剥掉模型违规写进正文的工具调用文本（<tool_search>/<tool_call> 等任何
         * <tool_xxx> 包裹块，含 <tool_name>/<tool_arguments> 内层标签），再清掉没配对成功的
         * 孤立标签。流式抑制与 parseInlineToolCall 救援是主链路，这里兜住漏网的——
         * v0.9.92 真机实拍 75 字的"回答"整段是 <tool_search> 调用文本，还全文播给了用户。
         */
        internal fun stripToolCallText(s: String): String {
            var t = s
            // 分体形态（<tool_call>名</tool_call>{"参数":…}）连身后的参数 JSON 一起剥，别让它单独漏下
            t = t.replace(Regex("<tool_\\w+>\\s*[\\w.]+\\s*</tool_\\w+>\\s*\\{[\\s\\S]*?\\}"), "")
            // 由内向外循环剥：块内容不含工具标签的最内层成对块先剥掉，外层包裹露出后下一轮剥。
            // 一次非贪婪匹配只会剥到第一个闭合标签，嵌套包裹会剩下参数 JSON
            while (true) {
                val next = t.replace(Regex("<tool_(\\w+)>(?:(?!</?tool_)[\\s\\S])*?</tool_\\1>"), "")
                if (next == t) break
                t = next
            }
            return t.replace(Regex("</?tool_\\w+>"), "").trim()
        }

        /**
         * 思考链展示清洗：模型在 reasoning_content 里也会"演练"工具调用（XML 标签逐字到达），
         * 展示时把成对块剥掉；还没闭合的半截（含正在到达的 `<tool_sea`）从起点整段藏住，
         * 等闭合后自然剥除或确认是普通思考再放出来。
         */
        internal fun stripReasoningDisplay(s: String): String {
            var cut = -1
            Regex("<tool_(\\w+)>").findAll(s).forEach { m ->
                if (s.indexOf("</tool_${m.groupValues[1]}>", m.range.last + 1) < 0 && cut < 0) cut = m.range.first
            }
            var t = if (cut >= 0) s.substring(0, cut) else s
            val lt = t.lastIndexOf("<tool_")
            if (lt >= 0 && !t.substring(lt).contains('>')) t = t.substring(0, lt)
            return stripToolCallText(t)
        }

        /**
         * 清掉模型输出里的 Markdown 痕迹，但**保留结构**（v0.8.48 起表格/图表卡要靠结构渲染）：
         * - 图表围栏块（```mermaid / ```flowchart / ```mindmap 等）整块原样保留，含围栏行——渲染层靠它生成图表卡；
         * - Markdown 表格整组保留（含 |---| 分隔行），只清单元格内的加粗/反引号——渲染层靠它生成表格卡；
         * - 普通代码块只去掉围栏标记行，内容照常清内联标记；
         * - 其余：星号加粗、行首井号标题、行首星号列表符、孤立的竖线行照旧压平；
         * 模型偶尔把格式约定说漏进回答（如"steps 留空（按你的简洁档）。"）也一并摘掉。
         */
        internal fun stripMarkdown(s: String): String {
            // 模型违规写进正文的工具调用标签整段剥掉（stripToolCallText），别混进卡片被播报
            val src = stripToolCallText(s)
            val lines = src.split('\n')
            val out = StringBuilder()
            var inFence = false
            var fenceDiagram = false
            var i = 0
            while (i < lines.size) {
                val raw = lines[i]
                val trimmed = raw.trim()
                if (trimmed.startsWith("```")) {
                    if (!inFence) {
                        inFence = true
                        fenceDiagram = RichBlocks.isDiagramFence(trimmed)
                        if (fenceDiagram) out.appendLine(raw)   // 图表块连围栏一起留
                    } else {
                        if (fenceDiagram) out.appendLine(raw)   // 图表块收尾围栏也留
                        inFence = false
                        fenceDiagram = false
                    }
                    i++
                    continue
                }
                if (inFence && fenceDiagram) {
                    out.appendLine(raw)                          // 图表内容一字不动
                    i++
                    continue
                }
                if (inFence) {
                    out.appendLine(raw.replace("**", "").replace("__", "").replace("`", ""))
                    i++
                    continue
                }
                // 表格组（本行是表格行且后面跟着 |---| 分隔行）：整组保留结构
                if (RichBlocks.isTableLine(trimmed) && tableGroupHasSeparator(lines, i)) {
                    while (i < lines.size && RichBlocks.isTableLine(lines[i].trim())) {
                        out.appendLine(lines[i].replace("**", "").replace("`", ""))
                        i++
                    }
                    continue
                }
                out.appendLine(cleanPlainLine(raw))
                i++
            }
            var t = out.toString()
                .replace(Regex("(?m)^#{1,6} +"), "")             // 行首标题井号（# 后必须带空格，#话题标签 不受影响）
                // 信封字段头剥掉（模型偶尔把 "answer":/answer：/steps:[ 写进行首——
                // 字段名是给机器看的约定，上屏难看、TTS 还会把 "answer" 当单词念出来）
                .replace(Regex("(?im)^[ \\t]*\"?(answer|steps|action|map)\"?[ \\t]*[:：][ \\t]*(?:[\"\\[{][ \\t]*)*"), "")
            t = t.replace(
                Regex("(?i)\\n?\\s*(?:answer|steps|action|map)\\s*字段?\\s*(?:留空|省略|为空)[（(][^）)]*[)）][。；;]?"),
                "",
            ).replace(
                Regex("(?i)\\n?\\s*(?:answer|steps|action|map)\\s*字段?\\s*(?:留空|省略|为空)[。；;]"),
                "",
            )
            return t.trim()
        }

        /** 从第 i 行起的连续表格行里是否存在分隔行（有分隔行才是真表格，孤立的竖线行照旧压平） */
        private fun tableGroupHasSeparator(lines: List<String>, start: Int): Boolean {
            var j = start
            while (j < lines.size && RichBlocks.isTableLine(lines[j].trim())) {
                if (RichBlocks.isTableSeparatorLine(lines[j].trim())) return true
                j++
            }
            return false
        }

        /** 围栏外普通行的清洗：加粗/反引号去掉；行首列表符去掉；孤立竖线行压平成全角竖线（无分隔行的假表格） */
        private fun cleanPlainLine(raw: String): String {
            val line = raw.replace("**", "").replace("__", "").replace("`", "").trim()
            if (line.startsWith("|") && line.endsWith("|") && line.length >= 2) {
                val cells = line.trim('|').split('|').map { it.trim() }
                if (cells.all { it.isEmpty() || Regex(":{0,2}-{2,}:{0,2}").matches(it) }) return ""
                return cells.joinToString("｜").trimEnd('｜')
            }
            // 行首列表符（* • - 后必须带空格：-5℃、--- 分隔线不受影响）
            val listMarker = Regex("^[ \\t]*[*•\\-][ \\t]+").find(raw)?.value.orEmpty()
            return raw.removePrefix(listMarker).replace("**", "").replace("__", "").replace("`", "")
        }

        /**
         * 回答详略指令（设置页可选 简洁/中等/详尽，默认简洁）。
         * 单独一条 system 消息发，声明优先级最高：与基础提示词里的长度要求冲突时以这条为准；
         * 但地点位置类（基础提示词第 3 条）任何时候都是 1-2 句短答，不受详略影响。
         * 用户在提问里明确要"详细说说/给攻略"时，即使简洁档也要展开要点。
         */
        fun answerStyleRule(style: String): String {
            val body = when (style) {
                "medium" -> "中等——快问快答 1-2 句带关键数字；攻略、路线、方案对比类给一句总述 + 3-5 条要点。"
                "detailed" -> "详尽——攻略、路线、方案对比类给一句总述 + 5-8 条要点，把费用、耗时、班次、注意事项、备选方案讲全；只有纯闲聊才简短。"
                else -> "简洁（平时问答的默认档）——快问快答只用 1-2 句给结论并带上最关键的一两个数字，不主动给要点列表；但改写/翻译/全文/解释上文这类任务（如把刚给的诗词改成白话文）的产出本身就是回答，按任务需要给足，不受简短限制；用户明确要求详细（如\"详细说说\"\"给我攻略\"\"一步步讲\"）也展开要点。"
            }
            return "【回答详略 · 用户设置】$body 本条优先级最高，与基础提示词里任何长度/条数要求冲突时以本条为准；但地点位置类问题任何时候都是 1-2 句短答，不受本条影响。"
        }

        /**
         * 实时语音通话口语指令：经典串行通话期间追加注入，让回复风格对齐豆包全双工，
         * 简短口语化、直击结论、不写 Markdown 或冗余编号，加快首句起播并更符合耳听节奏。
         */
        fun voiceCallRule(): String =
            "【实时语音通话模式】用户正在与你免按实时通话、靠耳朵听回答：请用自然口语直接回答，先给核心结论，通常控制在 1~3 句简短话内；避免长篇铺陈、Markdown 标记、表格或逐条编号列表（除非用户明确要求分步列举）。"

        /** JSON 字符串转义还原：流式 answer 剥壳与宽容解析共用 */
        private fun unescapeJson(s: String): String {
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch == 92.toChar() && i + 1 < s.length) {
                    when (val n = s[i + 1]) {
                        'n' -> { sb.append('\n'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'r' -> { i += 2 }
                        '"' -> { sb.append('"'); i += 2 }
                        'u' -> {
                            if (i + 5 < s.length) {
                                runCatching { sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()) }
                                i += 6
                            } else { i = s.length }
                        }
                        '/' -> { sb.append('/'); i += 2 }
                        else -> { sb.append(n); i += 2 }
                    }
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
    }
}
