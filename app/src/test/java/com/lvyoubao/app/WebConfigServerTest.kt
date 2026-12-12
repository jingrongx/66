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
}
