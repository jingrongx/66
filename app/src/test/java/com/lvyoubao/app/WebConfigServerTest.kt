package com.lvyoubao.app

import com.lvyoubao.app.data.AiSettings
import com.lvyoubao.app.data.ProviderCredentials
import com.lvyoubao.app.data.ProviderPresets
import com.lvyoubao.app.data.SavedAddress
import com.lvyoubao.app.data.WebApiResult
import com.lvyoubao.app.data.WebConfigCodec
import com.lvyoubao.app.data.WebConfigDeviceInfo
import com.lvyoubao.app.data.WebConfigFields
import com.lvyoubao.app.data.WebConfigPresetInfo
import com.lvyoubao.app.data.WebConfigServer
import com.lvyoubao.app.data.WebConfigSnapshot
import com.lvyoubao.app.data.WebMemoryInfo
import com.lvyoubao.app.data.WebMessageInfo
import com.lvyoubao.app.data.WebRelationInfo
import com.lvyoubao.app.data.WebSessionDetail
import com.lvyoubao.app.data.WebSessionInfo
import com.lvyoubao.app.data.WebVoiceprintInfo
import com.lvyoubao.app.data.WebVoiceprintStatus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * 局域网 HTTP 网页配置服务器端到端测试：使用真实 ServerSocket 与 OkHttpClient 验证鉴权、读写与清空语义。
 */
class WebConfigServerTest {

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    @Test
    fun `网页配置服务器鉴权、全量读写、局部更新与清空字段完整生效`() {
        var store = AiSettings(
            amapKey = "amap-old",
            apiKey = "ds-key",
            aecMode = "auto",
            savedAddresses = listOf(SavedAddress("家", "北京市海淀区")),
        )
        var resetCalled = false

        val device = WebConfigDeviceInfo(
            deviceModel = "TestPhone",
            androidRelease = "Android 14",
            lanIp = "127.0.0.1",
            isZhuoyi = false,
            isLandscapeRobot = false,
            hwAecDeclared = true,
            hwAecUnreliable = false,
            speexNativeReady = false,
            aecSummary = "ok",
            voiceprintCount = 1,
        )
        fun makeSnapshot() = WebConfigSnapshot(
            ok = true,
            settings = WebConfigFields.fromSettings(store),
            device = device,
            presets = ProviderPresets.map {
                WebConfigPresetInfo(it.id, it.label, it.baseUrl, it.defaultModel, it.supportsThinkingToggle, it.apiKeyUrl)
            },
        )

        val srv = WebConfigServer(
            preferredPort = 0,
            htmlProvider = { "<html><body>LVYOUBAO_WEB_CONFIG</body></html>" },
            loadSnapshot = { makeSnapshot() },
            saveConfig = { patch, _ ->
                store = WebConfigCodec.applyPatch(store, patch)
                makeSnapshot()
            },
            testAmap = { key -> WebApiResult(key == "valid-amap", if (key == "valid-amap") "ok" else "bad") },
            resetAecHealth = {
                resetCalled = true
                device
            },
            loadLogs = { listOf("log-1", "log-2") },
            ipResolver = { "127.0.0.1" },
        )

        val ep = srv.start()
        assertNotNull(ep)
        ep!!
        try {
            val base = "http://127.0.0.1:${ep.port}"

            // 1. 无口令访问 /api/config 返回 401
            client.newCall(Request.Builder().url("$base/api/config").get().build()).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // 2. 错误口令 /api/auth 返回 401
            client.newCall(
                Request.Builder()
                    .url("$base/api/auth")
                    .post("""{"token":"wrong"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // 3. 正确口令 /api/auth 成功并种 Cookie
            val setCookie: String?
            client.newCall(
                Request.Builder()
                    .url("$base/api/auth")
                    .post("""{"token":"${ep.token}"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                setCookie = resp.header("Set-Cookie")
                assertNotNull(setCookie)
            }

            // 4. 带 Cookie 读取 HTML 与 /api/config
            client.newCall(Request.Builder().url("$base/?t=${ep.token}").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body?.string().orEmpty().contains("LVYOUBAO_WEB_CONFIG"))
            }
            client.newCall(
                Request.Builder()
                    .url("$base/api/config")
                    .header("Cookie", setCookie!!.substringBefore(';'))
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body?.string().orEmpty()
                assertTrue(body.contains("amap-old"))
                assertTrue(body.contains("北京市海淀区"))
            }

            // 5. 局部 POST 只改 aecMode，不误伤已有 amapKey / apiKey / 地址
            client.newCall(
                Request.Builder()
                    .url("$base/api/config")
                    .header("X-Config-Token", ep.token)
                    .post("""{"aecMode":"software"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals("software", store.aecMode)
            assertEquals("amap-old", store.amapKey)
            assertEquals("ds-key", store.apiKey)
            assertEquals(1, store.savedAddresses.size)

            // 6. 显式清空字段（如清空高德 Key、清空地址列表、设置高德与多服务商凭证）
            val clearPayload = buildJsonObject {
                put("amapKey", "")
                put("savedAddresses", WebConfigCodec.json.parseToJsonElement("[]"))
                put("kidCustomTopic", "恐龙百科")
            }
            client.newCall(
                Request.Builder()
                    .url("$base/api/config")
                    .header("X-Config-Token", ep.token)
                    .post(clearPayload.toString().toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals("", store.amapKey)
            assertTrue(store.savedAddresses.isEmpty())
            assertEquals("", store.homeAddress)
            assertEquals("恐龙百科", store.kidCustomTopic)

            // 7. 测试高德、重置 AEC 状态与日志接口
            client.newCall(
                Request.Builder()
                    .url("$base/api/test-amap")
                    .header("X-Config-Token", ep.token)
                    .post("""{"amapKey":"valid-amap"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body?.string().orEmpty().contains(""""ok":true"""))
            }

            client.newCall(
                Request.Builder()
                    .url("$base/api/aec-reset")
                    .header("X-Config-Token", ep.token)
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resetCalled)
            }

            client.newCall(
                Request.Builder()
                    .url("$base/api/logs")
                    .header("X-Config-Token", ep.token)
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body?.string().orEmpty().contains("log-2"))
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun `网页端对话记忆与声纹管理接口鉴权与返回正确`() {
        var deletedSessions = emptyList<String>()
        var deletedTs = emptyList<Long>()
        var deletedMemTs = emptyList<Long>()
        val summary = "这是一份总结"
        val srv = WebConfigServer(
            preferredPort = 0,
            htmlProvider = { "<html>web</html>" },
            loadSnapshot = {
                WebConfigSnapshot(
                    ok = true,
                    settings = WebConfigFields.fromSettings(AiSettings()),
                    device = WebConfigDeviceInfo("M", "A", "127.0.0.1", false, false, false, false, false, "ok", 0),
                    presets = emptyList(),
                )
            },
            saveConfig = { patch, _ -> WebConfigCodec.applyPatch(AiSettings(), patch).let {
                WebConfigSnapshot(true, WebConfigFields.fromSettings(it), WebConfigDeviceInfo("M", "A", "127.0.0.1", false, false, false, false, false, "ok", 0), emptyList())
            } },
            resetAecHealth = {
                WebConfigDeviceInfo("M", "A", "127.0.0.1", false, false, false, false, false, "ok", 0)
            },
            ipResolver = { "127.0.0.1" },
            listSessions = { q ->
                listOf(WebSessionInfo("s1", "北京旅游 $q", 1L, 2L, 3, "最后一句", "摘要"))
            },
            getSession = { id ->
                if (id == "s1") WebSessionDetail("s1", "北京旅游", listOf(WebMessageInfo(10L, "user", "你好", "爸爸", false))) else null
            },
            deleteSessions = { ids -> deletedSessions = ids; ids.size },
            deleteMessages = { _, ts -> deletedTs = ts; ts.size },
            summarizeSessions = { summary },
            listMemories = { listOf(WebMemoryInfo(42L, "PROFILE", "住北京", "长期", "总结")) },
            deleteMemories = { ts -> deletedMemTs = ts; ts.size },
            voiceprintStatus = {
                WebVoiceprintStatus("就绪", "已就绪", listOf(WebVoiceprintInfo("p1", "爸爸", "张三", "1980-01-01", "男", "", 3, listOf(WebRelationInfo("妈妈", "妻子")))), "爸爸 100%")
            },
        )
        val ep = srv.start()!!
        try {
            val base = "http://127.0.0.1:${ep.port}"
            val mt = "application/json".toMediaType()

            client.newCall(Request.Builder().url("$base/api/sessions").get().build()).execute().use {
                assertEquals(401, it.code) // 无口令仍受保护
            }
            client.newCall(Request.Builder().url("$base/api/sessions?q=%E5%8C%97%E4%BA%AC").header("X-Config-Token", ep.token).get().build()).execute().use {
                assertEquals(200, it.code)
                assertTrue(it.body!!.string().contains("北京旅游"))
            }
            client.newCall(Request.Builder().url("$base/api/session?id=s1").header("X-Config-Token", ep.token).get().build()).execute().use {
                assertEquals(200, it.code)
                val b = it.body!!.string()
                assertTrue(b.contains("你好"))
            }
            client.newCall(Request.Builder().url("$base/api/session?id=nope").header("X-Config-Token", ep.token).get().build()).execute().use {
                assertEquals(404, it.code)
            }
            client.newCall(Request.Builder().url("$base/api/sessions/delete").header("X-Config-Token", ep.token).post("""{"ids":["s1","s2"]}""".toRequestBody(mt)).build()).execute().use {
                assertEquals(200, it.code)
            }
            assertEquals(listOf("s1", "s2"), deletedSessions)
            client.newCall(Request.Builder().url("$base/api/session/messages/delete").header("X-Config-Token", ep.token).post("""{"sessionId":"s1","timestamps":[1,2]}""".toRequestBody(mt)).build()).execute().use {
                assertEquals(200, it.code)
            }
            assertEquals(listOf(1L, 2L), deletedTs)
            client.newCall(Request.Builder().url("$base/api/sessions/summarize").header("X-Config-Token", ep.token).post("""{"ids":["s1"]}""".toRequestBody(mt)).build()).execute().use {
                assertEquals(200, it.code)
                assertTrue(it.body!!.string().contains(summary))
            }
            client.newCall(Request.Builder().url("$base/api/memories").header("X-Config-Token", ep.token).get().build()).execute().use {
                assertTrue(it.body!!.string().contains("住北京"))
            }
            client.newCall(Request.Builder().url("$base/api/memories/delete").header("X-Config-Token", ep.token).post("""{"timestamps":[42]}""".toRequestBody(mt)).build()).execute().use {
                assertEquals(200, it.code)
            }
            assertEquals(listOf(42L), deletedMemTs)
            client.newCall(Request.Builder().url("$base/api/voiceprints").header("X-Config-Token", ep.token).get().build()).execute().use {
                val b = it.body!!.string()
                assertTrue(b.contains("爸爸"))
                assertTrue(b.contains("妻子"))
                assertTrue(b.contains("1980-01-01"))
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun `管理接口在provider抛异常时仍返回响应不悬挂`() {
        val srv = WebConfigServer(
            preferredPort = 0,
            htmlProvider = { "<html>web</html>" },
            loadSnapshot = {
                WebConfigSnapshot(
                    ok = true,
                    settings = WebConfigFields.fromSettings(AiSettings()),
                    device = WebConfigDeviceInfo("M", "A", "127.0.0.1", false, false, false, false, false, "ok", 0),
                    presets = emptyList(),
                )
            },
            saveConfig = { patch, _ -> WebConfigCodec.applyPatch(AiSettings(), patch).let {
                WebConfigSnapshot(true, WebConfigFields.fromSettings(it), WebConfigDeviceInfo("M", "A", "127.0.0.1", false, false, false, false, false, "ok", 0), emptyList())
            } },
            resetAecHealth = {
                WebConfigDeviceInfo("M", "A", "127.0.0.1", false, false, false, false, false, "ok", 0)
            },
            ipResolver = { "127.0.0.1" },
            listSessions = { throw IllegalStateException("模拟真机读取会话异常") },
            listMemories = { throw IllegalStateException("模拟真机读取记忆异常") },
            voiceprintStatus = { throw IllegalStateException("模拟真机读取声纹异常") },
        )
        val ep = srv.start()!!
        try {
            val base = "http://127.0.0.1:${ep.port}"
            // provider 抛异常时也必须写回 200 + 空结构，浏览器不会停在“加载中”
            client.newCall(Request.Builder().url("$base/api/sessions").header("X-Config-Token", ep.token).get().build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("[]", it.body!!.string())
            }
            client.newCall(Request.Builder().url("$base/api/memories").header("X-Config-Token", ep.token).get().build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("[]", it.body!!.string())
            }
            client.newCall(Request.Builder().url("$base/api/voiceprints").header("X-Config-Token", ep.token).get().build()).execute().use {
                assertEquals(200, it.code)
                assertTrue(it.body!!.string().contains("profiles"))
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun `网页端切换服务商时同步savedProviders且不丢失各自密钥`() {
        val init = AiSettings(
            presetId = "deepseek",
            baseUrl = "https://api.deepseek.com",
            apiKey = "ds-123",
            model = "deepseek-flash",
            savedProviders = mapOf(
                "doubao" to ProviderCredentials("https://ark.cn-beijing.volces.com/api/v3", "db-456", "doubao-1.5-pro-32k"),
            ),
        )
        val patch: JsonObject = buildJsonObject {
            put("presetId", "doubao")
            put("baseUrl", "https://ark.cn-beijing.volces.com/api/v3")
            put("apiKey", "db-456")
            put("model", "doubao-1.5-vision-pro")
            put(
                "savedProviders",
                WebConfigCodec.json.parseToJsonElement(
                    """{"deepseek":{"baseUrl":"https://api.deepseek.com","apiKey":"ds-123","model":"deepseek-flash"}}""",
                ),
            )
        }
        val updated = WebConfigCodec.applyPatch(init, patch)
        assertEquals("doubao", updated.presetId)
        assertEquals("db-456", updated.apiKey)
        assertEquals("doubao-1.5-vision-pro", updated.model)
        assertEquals("ds-123", updated.savedProviders["deepseek"]?.apiKey)
        assertFalse(updated.savedProviders["doubao"]?.apiKey.isNullOrBlank())
    }

    private fun pwdTestDevice() = WebConfigDeviceInfo(
        deviceModel = "TestPhone",
        androidRelease = "Android 14",
        lanIp = "127.0.0.1",
        isZhuoyi = false,
        isLandscapeRobot = false,
        hwAecDeclared = true,
        hwAecUnreliable = false,
        speexNativeReady = false,
        aecSummary = "ok",
        voiceprintCount = 0,
    )

    private fun pwdTestSnapshot(s: AiSettings, device: WebConfigDeviceInfo) = WebConfigSnapshot(
        ok = true,
        settings = WebConfigFields.fromSettings(s),
        device = device,
        presets = emptyList(),
    )

    private fun passwordBody(pwd: String): String = buildJsonObject { put("password", pwd) }.toString()

    private fun authBody(token: String): String = buildJsonObject { put("token", token) }.toString()

    @Test
    fun `网页修改固定口令立即生效并持久化重启后仍有效`() {
        var savedPassword = ""
        var store = AiSettings()
        var notifiedToken = ""
        val device = pwdTestDevice()
        fun snapshotOf(s: AiSettings) = pwdTestSnapshot(s, device)
        fun newServer() = WebConfigServer(
            preferredPort = 0,
            htmlProvider = { "<html>web</html>" },
            loadSnapshot = { snapshotOf(store) },
            saveConfig = { patch, _ ->
                store = WebConfigCodec.applyPatch(store, patch)
                snapshotOf(store)
            },
            resetAecHealth = { device },
            ipResolver = { "127.0.0.1" },
            loadStoredPassword = { savedPassword },
            savePassword = { newPassword ->
                savedPassword = newPassword
                store = store.copy(webConfigPassword = newPassword)
            },
            onPasswordChanged = { notifiedToken = it },
        )
        val mt = "application/json".toMediaType()
        val srv = newServer()
        val ep = srv.start()!!
        val oldRandom = ep.token
        val base = "http://127.0.0.1:${ep.port}"
        val newPassword = "Fixed-Pass-2026"
        try {
            // 未保存固定口令时保持随机 8 位
            assertEquals(8, oldRandom.length)
            assertTrue(ep.url.endsWith("?t=$oldRandom"))

            // 未鉴权 / 错误口令的修改请求必须 401，且不改动当前口令
            for (hdr in listOf<String?>(null, "wrong-token")) {
                val builder = Request.Builder()
                    .url("$base/api/password")
                    .post(passwordBody("hacked-pass").toRequestBody(mt))
                if (hdr != null) builder.header("X-Config-Token", hdr)
                client.newCall(builder.build()).execute().use { resp ->
                    assertEquals(401, resp.code)
                }
            }
            assertEquals("", savedPassword)
            assertEquals(oldRandom, srv.currentToken)
            assertEquals("", notifiedToken)

            // 已鉴权：首尾空白被 trim；成功后 currentToken/回调/持久化值立即切换并下发新 Cookie
            val newCookie: String
            client.newCall(
                Request.Builder()
                    .url("$base/api/password")
                    .header("X-Config-Token", oldRandom)
                    .post(passwordBody("  $newPassword  ").toRequestBody(mt))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body?.string().orEmpty().contains("\"ok\":true"))
                newCookie = resp.header("Set-Cookie").orEmpty()
                assertTrue(newCookie.contains("lyb_cfg_token=$newPassword"))
                assertTrue(newCookie.contains("HttpOnly"))
            }
            assertEquals(newPassword, savedPassword)
            assertEquals(newPassword, store.webConfigPassword)
            assertEquals(newPassword, srv.currentToken)
            assertEquals(newPassword, notifiedToken)

            // 旧随机口令（header 与 Cookie）立即 401，旧口令也不能再登录
            client.newCall(
                Request.Builder().url("$base/api/config").header("X-Config-Token", oldRandom).get().build(),
            ).execute().use { assertEquals(401, it.code) }
            client.newCall(
                Request.Builder().url("$base/api/config").header("Cookie", "lyb_cfg_token=$oldRandom").get().build(),
            ).execute().use { assertEquals(401, it.code) }
            client.newCall(
                Request.Builder().url("$base/api/auth").post(authBody(oldRandom).toRequestBody(mt)).build(),
            ).execute().use { assertEquals(401, it.code) }

            // 新口令（header、登录下发的 Cookie、/api/auth 登录）都可用
            client.newCall(
                Request.Builder().url("$base/api/config").header("X-Config-Token", newPassword).get().build(),
            ).execute().use { assertEquals(200, it.code) }
            client.newCall(
                Request.Builder().url("$base/api/config").header("Cookie", newCookie.substringBefore(';')).get().build(),
            ).execute().use { assertEquals(200, it.code) }
            client.newCall(
                Request.Builder().url("$base/api/auth").post(authBody(newPassword).toRequestBody(mt)).build(),
            ).execute().use { assertEquals(200, it.code) }
        } finally {
            srv.stop()
        }

        // 重启（新的 WebConfigServer 实例读取已保存口令）：不再随机生成，旧随机口令仍无效，新固定口令可用
        val srv2 = newServer()
        val ep2 = srv2.start()!!
        try {
            assertEquals(newPassword, ep2.token)
            assertTrue(ep2.url.endsWith("?t=$newPassword"))
            val base2 = "http://127.0.0.1:${ep2.port}"
            client.newCall(
                Request.Builder().url("$base2/api/config").header("X-Config-Token", oldRandom).get().build(),
            ).execute().use { assertEquals(401, it.code) }
            client.newCall(
                Request.Builder().url("$base2/api/config").header("X-Config-Token", newPassword).get().build(),
            ).execute().use { assertEquals(200, it.code) }
        } finally {
            srv2.stop()
        }
    }

    @Test
    fun `修改口令接口校验输入且GET与未鉴权请求不能改口令`() {
        var savedPassword = "initial-pass"
        var store = AiSettings(webConfigPassword = savedPassword)
        val device = pwdTestDevice()
        fun snapshotOf(s: AiSettings) = pwdTestSnapshot(s, device)
        val srv = WebConfigServer(
            preferredPort = 0,
            htmlProvider = { "<html>web</html>" },
            loadSnapshot = { snapshotOf(store) },
            saveConfig = { patch, _ ->
                store = WebConfigCodec.applyPatch(store, patch)
                snapshotOf(store)
            },
            resetAecHealth = { device },
            ipResolver = { "127.0.0.1" },
            loadStoredPassword = { savedPassword },
            savePassword = { newPassword ->
                savedPassword = newPassword
                store = store.copy(webConfigPassword = newPassword)
            },
        )
        val ep = srv.start()!!
        val base = "http://127.0.0.1:${ep.port}"
        val mt = "application/json".toMediaType()
        try {
            // 已保存非空固定口令时，start() 直接使用它而不是随机生成
            assertEquals("initial-pass", ep.token)
            assertEquals("initial-pass", srv.currentToken)

            val invalidPasswords = listOf(
                "", "   ", "abc", "a".repeat(33), "abcd efgh", "abcd\tefgh", "abcd\u0001efgh", "abcd\nefgh",
            )
            for (pwd in invalidPasswords) {
                client.newCall(
                    Request.Builder().url("$base/api/password")
                        .header("X-Config-Token", "initial-pass")
                        .post(passwordBody(pwd).toRequestBody(mt)).build(),
                ).execute().use { resp ->
                    assertEquals("pwd=[$pwd]", 400, resp.code)
                    assertTrue(resp.body?.string().orEmpty().contains("\"ok\":false"))
                }
                assertEquals("initial-pass", srv.currentToken)
                assertEquals("initial-pass", savedPassword)
            }

            // 缺失 password 字段 / 合法新口令但未鉴权：都不能改
            client.newCall(
                Request.Builder().url("$base/api/password").header("X-Config-Token", "initial-pass")
                    .post("{}".toRequestBody(mt)).build(),
            ).execute().use { assertEquals(400, it.code) }
            client.newCall(
                Request.Builder().url("$base/api/password").post(passwordBody("new-fixed-pass").toRequestBody(mt)).build(),
            ).execute().use { assertEquals(401, it.code) }
            assertEquals("initial-pass", savedPassword)

            // GET（即使带正确口令）不能改口令
            client.newCall(
                Request.Builder().url("$base/api/password?password=new-fixed-pass")
                    .header("X-Config-Token", "initial-pass").get().build(),
            ).execute().use { assertEquals(405, it.code) }
            assertEquals("initial-pass", srv.currentToken)
            assertEquals("initial-pass", savedPassword)

            // 非法尝试之后旧口令仍可正常读取
            client.newCall(
                Request.Builder().url("$base/api/config").header("X-Config-Token", "initial-pass").get().build(),
            ).execute().use { assertEquals(200, it.code) }

            // 边界长度 4 位 / 32 位均可用，并更新后续持久化值
            val p4 = "Ab3!"
            client.newCall(
                Request.Builder().url("$base/api/password").header("X-Config-Token", "initial-pass")
                    .post(passwordBody(p4).toRequestBody(mt)).build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals(p4, srv.currentToken)
            assertEquals(p4, savedPassword)

            val p32 = "a".repeat(32)
            client.newCall(
                Request.Builder().url("$base/api/password").header("X-Config-Token", p4)
                    .post(passwordBody(p32).toRequestBody(mt)).build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals(p32, srv.currentToken)
            assertEquals(p32, savedPassword)
        } finally {
            srv.stop()
        }
    }

    @Test
    fun `网页配置支持读写 Wi-Fi 对讲机字段并钳制编号范围`() {
        val patch = kotlinx.serialization.json.buildJsonObject {
            put("walkieName", kotlinx.serialization.json.JsonPrimitive(" 青松 "))
            put("walkieNumber", kotlinx.serialization.json.JsonPrimitive(1200))
            put("walkieGroupId", kotlinx.serialization.json.JsonPrimitive("325296"))
            put("walkieGroupToken", kotlinx.serialization.json.JsonPrimitive("ABCD1234"))
            put("walkieRelayEnabled", kotlinx.serialization.json.JsonPrimitive(false))
            put("walkieShareLocation", kotlinx.serialization.json.JsonPrimitive(true))
            put("walkieRelayServerUrl", kotlinx.serialization.json.JsonPrimitive(" http://114.215.205.75:49830 "))
        }
        val updated = WebConfigCodec.applyPatch(AiSettings(), patch)
        assertEquals("青松", updated.walkieName)
        assertEquals(999, updated.walkieNumber)
        assertEquals("325296", updated.walkieGroupId)
        assertEquals("ABCD1234", updated.walkieGroupToken)
        assertEquals(false, updated.walkieRelayEnabled)
        assertEquals(true, updated.walkieShareLocation)
        assertEquals("http://114.215.205.75:49830", updated.walkieRelayServerUrl)

        val fields = WebConfigFields.fromSettings(updated)
        assertEquals("青松", fields.walkieName)
        assertEquals(999, fields.walkieNumber)
        assertEquals("http://114.215.205.75:49830", fields.walkieRelayServerUrl)
    }
}
