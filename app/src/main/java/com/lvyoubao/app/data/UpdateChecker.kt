package com.lvyoubao.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 应用内更新：优先 Gitee Releases，失败才回退 GitHub Releases。
 *
 * 线路策略：
 *  1) 首选 Gitee：https://gitee.com/api/v5/repos/xujingrong/66-releases/releases/latest
 *     —— 国内直连，APK 附件也在 Gitee，下载不再绕 GitHub 代理；
 *  2) 回退 GitHub：API（api.github.com）+ atom/expanded_assets 兜底，
 *     并按 [fastFirst] 并发探测加速线路的首包延迟，快的排前面。
 *
 * 下载策略：Gitee 资产直连（CDN 约 2MB/s、20 秒下完，但不认 Range，重试会从头下，
 * 不会再套 GitHub 代理换源）；GitHub 资产才走多线路探测 + 断点续传。
 */
class UpdateChecker(
    private val repo: String = "jingrongx/66",
    private val giteeRepo: String = "xujingrong/66-releases",
) {

    companion object {
        const val SOURCE_GITEE = "gitee"
        const val SOURCE_GITHUB = "github"
        const val SOURCE_AUTO = "auto"
        val SOURCES = listOf(SOURCE_GITEE, SOURCE_GITHUB, SOURCE_AUTO)

        private const val GITEE_WEB_HOST = "https://gitee.com"

        private val GITEE_APK_HREF = Regex(
            """href=["']((?:https?://[^"']+)?/[^"']*?/releases/download/([^/"']+)/([^"'/?#]+\.apk)[^"']*)["']""",
            RegexOption.IGNORE_CASE,
        )
        private val GITEE_TEXTAREA_CONTENT = Regex(
            """<textarea[^>]*class=["'][^"']*\bcontent\b[^"']*["'][^>]*>(.*?)</textarea>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val HTML_TITLE = Regex(
            """<title>(.*?)</title>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val HTML_NUM_ENTITY = Regex("""&#(x?[0-9a-fA-F]+);""")

        /** 常见 HTML 命名与数字实体解码，还原 Gitee Release 页面内嵌的原始 Markdown 更新说明 */
        internal fun decodeHtmlEntities(raw: String): String {
            if (!raw.contains('&')) return raw
            val replacedNum = HTML_NUM_ENTITY.replace(raw) { m ->
                val spec = m.groupValues[1]
                val code = if (spec.startsWith("x", ignoreCase = true)) {
                    spec.substring(1).toIntOrNull(16)
                } else {
                    spec.toIntOrNull(10)
                }
                if (code != null && Character.isValidCodePoint(code)) {
                    String(Character.toChars(code))
                } else {
                    m.value
                }
            }
            return replacedNum
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
        }

        /**
         * 从 Gitee Releases 网页版 HTML 提取最新版本 tag、APK 下载链接与更新说明。
         * Gitee Open API v5 匿名请求在共享出口下极易触发 403 Rate Limit Exceeded，
         * 网页版 `/releases/latest` 直接 302 到最新发行版且不受 API 匿名配额限制。
         */
        internal fun parseGiteeReleaseHtml(html: String, giteeHost: String = GITEE_WEB_HOST): ReleaseInfo? {
            val match = GITEE_APK_HREF.find(html) ?: return null
            val rawHref = decodeHtmlEntities(match.groupValues[1]).trim()
            val tag = runCatching {
                java.net.URLDecoder.decode(match.groupValues[2], "UTF-8")
            }.getOrDefault(match.groupValues[2]).trim()
            val fileName = runCatching {
                java.net.URLDecoder.decode(match.groupValues[3], "UTF-8")
            }.getOrDefault(match.groupValues[3]).trim()
            if (tag.isBlank() || fileName.isBlank() || rawHref.isBlank()) return null

            val fullUrl = when {
                rawHref.startsWith("http://", ignoreCase = true) ||
                    rawHref.startsWith("https://", ignoreCase = true) -> rawHref
                rawHref.startsWith("/") -> giteeHost.trimEnd('/') + rawHref
                else -> "${giteeHost.trimEnd('/')}/$rawHref"
            }

            val body = GITEE_TEXTAREA_CONTENT.find(html)?.groupValues?.get(1)
                ?.let { decodeHtmlEntities(it).replace("\r\n", "\n").trim() }
                ?.takeIf { it.isNotBlank() }

            val title = HTML_TITLE.find(html)?.groupValues?.get(1)
                ?.let { decodeHtmlEntities(it).substringBefore(" · ").trim() }
                ?.takeIf { it.isNotBlank() }

            return ReleaseInfo(
                tag_name = tag,
                name = title,
                body = body,
                assets = listOf(ReleaseAsset(name = fileName, size = 0L, browser_download_url = fullUrl)),
            )
        }
    }

    private class HttpCodeException(val code: Int) : IOException("HTTP $code")

    /** 用户在更新页选的线路；每次检查/下载前由 AutoUpdater 从设置刷新 */
    @Volatile
    var source: String = SOURCE_GITEE

    private val json = Json { ignoreUnknownKeys = true }
    private val giteeApi = "https://gitee.com/api/v5/repos/$giteeRepo"

    // 线路表按 2026-11 实测（对真实 APK 的 256KB Range 探测）筛选：ghfast/gh-proxy ~60-80KB/s 可用，
    // ghproxy.net 慢但通，llkk/ghproxy.cc/ghfile.top 已死，直连国内基本不通垫底
    private val proxies = listOf(
        "https://ghfast.top",
        "https://gh-proxy.com",
        "https://ghproxy.net",
        "",
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 探测专用：短超时，只为了量「哪条线路先应答」 */
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    /**
     * 国内优先走最快的线路：并发探测目标地址在各候选线路上的应答延迟，
     * 成功的按延迟升序排前面，失败的按原顺序垫底；探测异常不影响兜底顺序。
     */
    private suspend fun fastFirst(target: String, headers: Map<String, String> = emptyMap(), range: Boolean = false): List<String> =
        coroutineScope {
            proxies.map { proxy ->
                async {
                    val url = if (proxy.isEmpty()) target else "$proxy/$target"
                    val started = System.currentTimeMillis()
                    var ok = false
                    try {
                        val rb = Request.Builder().url(url).header("User-Agent", "lvyoubao-app")
                        headers.forEach { (k, v) -> rb.header(k, v) }
                        if (range) rb.header("Range", "bytes=0-0")
                        probeClient.newCall(rb.get().build()).execute().use { resp ->
                            ok = resp.isSuccessful
                        }
                    } catch (_: IOException) {
                        ok = false
                    }
                    Probe(proxy, ok, System.currentTimeMillis() - started)
                }
            }.awaitAll().let { results ->
                results.filter { it.ok }.sortedBy { it.ms }.map { it.proxy } +
                    results.filter { !it.ok }.map { it.proxy }
            }
        }

    private data class Probe(val proxy: String, val ok: Boolean, val ms: Long)

    suspend fun latestRelease(): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        guard {
            when (source) {
                SOURCE_GITEE -> checkViaGitee()
                SOURCE_GITHUB -> runCatching { checkViaApi() }.getOrNull() ?: checkViaAtom()
                else -> {
                    // 自动：Gitee 优先，失败才走 GitHub 多线路探测
                    val viaGitee = runCatching { checkViaGitee() }.getOrNull()
                    if (viaGitee != null) return@withContext Result.success(viaGitee)
                    val viaApi = runCatching { checkViaApi() }.getOrNull()
                    if (viaApi != null) return@withContext Result.success(viaApi)
                    checkViaAtom()
                }
            }
        }
    }

    /**
     * 首选源：Gitee Releases。
     * 1) 优先抓取网页端 `/releases/latest`（必要时回落 `/releases`），绕开匿名 `/api/v5` 的 403 限流；
     *    同时轻量化 `HEAD` 探测 APK 大小；
     * 2) 网页改版或解析不到时兜底走 `/api/v5/repos/.../releases/latest`。
     */
    private fun checkViaGitee(): ReleaseInfo {
        var lastError: IOException? = null
        for (webPath in listOf("/releases/latest", "/releases")) {
            try {
                val html = fetchText("https://gitee.com/$giteeRepo$webPath")
                val parsed = parseGiteeReleaseHtml(html)
                if (parsed != null && parsed.apkAsset != null) {
                    val apk = parsed.apkAsset!!
                    val size = probeContentLength(apk.browser_download_url)
                    return if (size > 0L) {
                        parsed.copy(assets = listOf(apk.copy(size = size)))
                    } else {
                        parsed
                    }
                }
            } catch (e: IOException) {
                lastError = e
            }
        }
        return try {
            val text = fetchText("$giteeApi/releases/latest")
            val info = json.decodeFromString<ReleaseInfo>(text)
            if (info.tag_name.isBlank() || info.apkAsset == null) {
                throw IOException("Gitee 最新版本没有 APK 附件")
            }
            info
        } catch (e: IOException) {
            throw lastError ?: e
        }
    }

    /** 轻量探测下载附件实际字节数，仅用于界面展示与校验；失败时返回 0L 不阻塞检查流程 */
    private fun probeContentLength(url: String): Long = try {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "lvyoubao-app")
            .head()
            .build()
        probeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return 0L
            resp.header("Content-Length")?.toLongOrNull() ?: 0L
        }
    } catch (_: IOException) {
        0L
    }

    private suspend fun checkViaApi(): ReleaseInfo {
        var sawReal404 = false
        // 探测 api 目标本身：哪条线路真能应答 API（镜像多数不转发 api.github.com，探测失败自动垫底）
        val ordered = fastFirst(
            "https://api.github.com/repos/$repo/releases/latest",
            headers = mapOf("Accept" to "application/vnd.github+json"),
        )
        for (proxy in ordered) {
            val target = "https://api.github.com/repos/$repo/releases/latest"
            val url = if (proxy.isEmpty()) target else "$proxy/$target"
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "lvyoubao-app")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.isSuccessful) return json.decodeFromString<ReleaseInfo>(text)
                    if (response.code == 404 && proxy.isEmpty()) {
                        // 直连线路的 404 才是 GitHub 的真实回答
                        sawReal404 = true
                    }
                }
            } catch (e: IOException) {
                // 换下一条线路
            }
        }
        throw ApiException(
            if (sawReal404) "找不到更新信息：请确认仓库已公开且发布过 Release"
            else "连接不上更新服务（代理与直连均失败），请检查网络",
        )
    }

    /** 兜底：atom feed 拿最新 tag，再从 expanded_assets 抓 APK 下载链接 */
    private suspend fun checkViaAtom(): ReleaseInfo {
        var lastError: Exception? = null
        val ordered = fastFirst("https://github.com/$repo/releases.atom")
        for (proxy in ordered) {
            try {
                val feedUrl = "https://github.com/$repo/releases.atom"
                val feed = fetchText(if (proxy.isEmpty()) feedUrl else "$proxy/$feedUrl")
                val firstEntry = Regex("<entry>.*?</entry>", RegexOption.DOT_MATCHES_ALL)
                    .find(feed)?.value
                    ?: throw ApiException("更新源里还没有任何版本")
                val tag = Regex("releases/tag/([^\"]+)")
                    .find(firstEntry)?.groupValues?.get(1)
                    ?: throw ApiException("更新源解析失败")
                // 资产解析：优先按 tag 走 API（部分镜像可转发 api.github.com），失败再试 expanded_assets
                val info = runCatching { fetchReleaseByTag(tag, ordered) }.getOrNull()
                    ?: runCatching { fetchAssetsFromExpandedPage(tag, ordered) }.getOrNull()
                val notes = Regex("<content[^>]*>(.*?)</content>", RegexOption.DOT_MATCHES_ALL)
                    .find(firstEntry)?.groupValues?.get(1)
                    ?.let { html ->
                        html.replace(Regex("<[^>]+>"), "\n")
                            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                            .replace("&quot;", "\"").replace("&#39;", "'")
                            .lines().map { it.trim() }.filter { it.isNotBlank() }.joinToString("\n")
                    }
                return ReleaseInfo(
                    tag_name = tag,
                    name = Regex("<title[^>]*>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                        .find(firstEntry)?.groupValues?.get(1)?.trim(),
                    body = notes,
                    assets = info?.assets ?: emptyList(),
                )
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: ApiException("无法连接更新服务")
    }

    private suspend fun fetchReleaseByTag(tag: String, ordered: List<String>): ReleaseInfo {
        var lastError: Exception? = null
        for (proxy in ordered) {
            try {
                val target = "https://api.github.com/repos/$repo/releases/tags/$tag"
                val url = if (proxy.isEmpty()) target else "$proxy/$target"
                val text = fetchText(url)
                return json.decodeFromString<ReleaseInfo>(text)
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("无法获取版本详情")
    }

    private suspend fun fetchAssetsFromExpandedPage(tag: String, ordered: List<String>): ReleaseInfo {
        var lastError: Exception? = null
        for (proxy in ordered) {
            try {
                val assetsUrl = "https://github.com/$repo/expanded_assets/$tag"
                val html = fetchText(if (proxy.isEmpty()) assetsUrl else "$proxy/$assetsUrl")
                val apkHref = Regex("href=\"(/?[^\"]*?/releases/download/[^\"]*?\\.apk)\"")
                    .find(html)?.groupValues?.get(1) ?: throw IOException("没有 APK 附件")
                val absolute = if (apkHref.startsWith("http")) apkHref else "https://github.com$apkHref"
                return ReleaseInfo(
                    tag_name = tag,
                    assets = listOf(ReleaseAsset(name = absolute.substringAfterLast('/'), browser_download_url = absolute)),
                )
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("无法获取附件列表")
    }

    private fun fetchText(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "lvyoubao-app")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpCodeException(response.code)
            return response.body?.string() ?: throw IOException("空响应")
        }
    }

    suspend fun downloadApk(
        asset: ReleaseAsset,
        destDir: File,
        onProgress: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        guard {
            destDir.mkdirs()
            val dest = File(destDir, asset.name)
            val part = File(destDir, asset.name + ".part")
            // 断点续传：.part 保留已下字节；每次失败后都按磁盘真实长度重算断点，
            // 避免「下到一半失败 → 下一条线路从 0 重来」把已下的几十 MB 全废掉（v0.9.112 修复）
            var resumedFrom = if (part.exists() && part.length() > 0) part.length() else 0L
            val giteeDirect = runCatching {
                java.net.URI(asset.browser_download_url).host.equals("gitee.com", ignoreCase = true)
            }.getOrDefault(false)
            // 线路按用户选择：gitee=直连 / github=加速代理 / auto=看资产来源自动判
            val ordered = when {
                source == SOURCE_GITEE -> listOf("")
                source == SOURCE_GITHUB -> fastFirst(asset.browser_download_url, range = true)
                    .filter { it.isNotEmpty() }.ifEmpty { listOf("") }
                giteeDirect -> listOf("")
                else -> fastFirst(asset.browser_download_url, range = true)
            }
            val attempts = if (ordered.size == 1 && ordered[0].isEmpty()) List(3) { "" }
                else (ordered + ordered).distinct()
            var lastError: IOException? = null
            for (proxy in attempts) {
                val url = if (proxy.isEmpty()) asset.browser_download_url else "$proxy/${asset.browser_download_url}"
                try {
                    val rb = Request.Builder()
                        .url(url)
                        .header("User-Agent", "lvyoubao-app")
                    if (resumedFrom > 0) rb.header("Range", "bytes=$resumedFrom-")
                    downloadClient.newCall(rb.get().build()).execute().use { response ->
                        // 200 = 这条线路不支持续传，丢弃断点从头下
                        if (response.code == 200 && resumedFrom > 0) {
                            resumedFrom = 0
                            part.delete()
                        }
                        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                        val body = response.body ?: throw IOException("空响应体")
                        val appending = response.code == 206 && resumedFrom > 0
                        val total = body.contentLength() + if (appending) resumedFrom else 0
                        var done = if (appending) resumedFrom else 0L
                        var lastPct = -1
                        body.byteStream().use { input ->
                            java.io.FileOutputStream(part, appending).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    done += read
                                    if (total > 0) {
                                        val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            onProgress(pct)
                                        }
                                    }
                                }
                            }
                        }
                        // 完整性校验：优先校验 Release 声明大小，无声明时按 CDN 返回 Content-Length 校验
                        val expectedBytes = if (asset.size > 0) asset.size else total
                        if (expectedBytes > 0 && part.length() != expectedBytes) {
                            throw IOException("下载不完整（${part.length()}/$expectedBytes 字节）")
                        }
                        // 下完了：part 转正
                        dest.delete()
                        if (!part.renameTo(dest)) throw IOException("APK 保存失败")
                        resumedFrom = 0
                        return@withContext Result.success(dest)
                    }
                } catch (e: IOException) {
                    lastError = e
                    // 关键：按磁盘上真实字节数更新断点，下次从已下到的位置继续，不再从头重来
                    resumedFrom = if (part.exists()) part.length() else 0L
                }
            }
            throw ApiException(
                "下载失败（所有尝试均失败），稍后重试" +
                    (lastError?.message?.let { "：$it" } ?: ""),
            )
        }
    }

    private inline fun <T> guard(block: () -> T): Result<T> = runCatching(block).recoverCatching { e ->
        throw when (e) {
            is ApiException -> e
            is HttpCodeException -> when {
                e.code == 403 || e.code == 429 -> ApiException(
                    "更新源访问受限（HTTP ${e.code}），可切换「自动切换」或「GitHub 加速」线路重试",
                    e.code,
                )
                e.code == 404 -> ApiException("未找到对应版本的更新信息（HTTP 404）", e.code)
                e.code >= 500 -> ApiException("更新服务器暂时繁忙（HTTP ${e.code}），请稍后重试", e.code)
                else -> ApiException("更新服务异常（HTTP ${e.code}），请稍后重试", e.code)
            }
            is IOException -> ApiException(if (e.message?.contains("timeout", true) == true) "网络超时，请检查网络后重试" else "网络异常，请检查网络后重试")
            else -> ApiException("出错了：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
