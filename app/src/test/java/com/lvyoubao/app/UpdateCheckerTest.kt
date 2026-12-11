package com.lvyoubao.app

import com.lvyoubao.app.data.UpdateChecker
import com.lvyoubao.app.data.Versions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应用内更新模块纯 JVM 单元测试：
 * 验证 Gitee Releases 网页直连解析（绕过无令牌 API 403 限流）、HTML 实体还原与版本号比对。
 */
class UpdateCheckerTest {

    @Test
    fun `解析 Gitee Releases 网页提取版本标签、APK 下载链与更新说明`() {
        val sampleHtml = """
            <!DOCTYPE html>
            <html lang='zh-CN'>
            <head><title>旅游宝 v0.9.118 · xfree/66-releases - Gitee.com</title></head>
            <body>
            <div class='markdown-body'>
            <rich-markdown-renderer>
            <textarea class='content' style='display:none;'>## 本次更新&#x000A;&#x000A;- 修复 &quot;Gitee&quot; 限流 &amp; 音频体验优化</textarea>
            </rich-markdown-renderer>
            </div>
            <div class='ui celled list releases-download-list'>
            <div class='item'>
            <a href="/xujingrong/66-releases/releases/download/v0.9.118/lvyoubao-0.9.118.apk"><i class='file'></i>
            lvyoubao-0.9.118.apk
            </a></div>
            <div class='item'>
            <a href="/xujingrong/66-releases/archive/refs/tags/v0.9.118.zip">Source code (zip)</a>
            </div></div>
            </body>
            </html>
        """.trimIndent()

        val info = UpdateChecker.parseGiteeReleaseHtml(sampleHtml)
        assertNotNull(info)
        assertEquals("v0.9.118", info!!.tag_name)
        assertEquals("旅游宝 v0.9.118", info.name)
        assertEquals("## 本次更新\n\n- 修复 \"Gitee\" 限流 & 音频体验优化", info.body)
        assertEquals("lvyoubao-0.9.118.apk", info.apkAsset?.name)
        assertEquals(
            "https://gitee.com/xujingrong/66-releases/releases/download/v0.9.118/lvyoubao-0.9.118.apk",
            info.apkAsset?.browser_download_url,
        )
    }

    @Test
    fun `仅含源码压缩包不含 APK 时返回空避免误判有可用包`() {
        val noApkHtml = """
            <html><head><title>v0.9.118</title></head>
            <body>
            <a href="/xujingrong/66-releases/archive/refs/tags/v0.9.118.zip">Source code (zip)</a>
            </body></html>
        """.trimIndent()

        assertNull(UpdateChecker.parseGiteeReleaseHtml(noApkHtml))
    }

    @Test
    fun `HTML 实体解码支持十六进制与命名实体`() {
        val raw = "A &amp; B&#x000A;&lt;Tag attr=&quot;x&quot; &#39;ok&#39;&gt;&#33;"
        assertEquals("A & B\n<Tag attr=\"x\" 'ok'>!", UpdateChecker.decodeHtmlEntities(raw))
    }

    @Test
    fun `版本号标准化与新版判定准确`() {
        assertEquals("0.9.118", Versions.normalize("v0.9.118"))
        assertTrue(Versions.isNewer("v0.9.118", "0.9.117"))
        assertFalse(Versions.isNewer("v0.9.117", "0.9.117"))
        assertFalse(Versions.isNewer("v0.9.116", "0.9.117"))
    }
}
