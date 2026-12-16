package com.hongguo.watch.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseNotesFormatterTest {
    @Test
    fun normalizesDecoratedSectionTitlesAndDropsEmptyMarkdown() {
        val raw = """
            ## **更新内容** ##
            ## ##
            ** **
            ### **屏幕适配** ###
            - **方屏** 保留标题
            - **圆屏** 贴边显示
            - ** **
            - **进度** 保留 50% 和 #153
            ## 安装包
            Android 7.0+ · versionCode 73
        """.trimIndent()
        assertEquals(
            "更新内容\n屏幕适配\n· 方屏 保留标题\n· 圆屏 贴边显示\n· 进度 保留 50% 和 #153",
            ReleaseNotesFormatter.formatPlain(raw),
        )
        assertEquals("", ReleaseNotesFormatter.formatPlain("## 更新内容\n## ##\n** **\n## 安装包\napp.apk"))
    }

    @Test
    fun headingsAndTitlesKeepRealPunctuation() {
        assertEquals("红果终端 v0.7.4", ReleaseNotesFormatter.title("## **红果终端 v0.7.4** ##"))
        assertEquals("修复 #153 和 C#", ReleaseNotesFormatter.title("修复 #153 和 C#"))
        assertEquals("#153", ReleaseNotesFormatter.title("#153"))
        assertEquals("", ReleaseNotesFormatter.title("** **"))
        assertEquals("更新内容\n· 快进和快退", ReleaseNotesFormatter.formatPlain(
            "\uFEFF##更新内容\r\n- **快进**和**快退**\r\n## 安装包\r\napp.apk",
        ))
    }

    @Test
    fun removesPairedMarkdownMarkersWithoutTouchingOtherPunctuation() {
        val message = "- **离线弹幕** 支持 `480p`\n保留 2*3 和未闭合的 **"
        assertEquals("· 离线弹幕 支持 480p\n保留 2*3 和未闭合的 **", ReleaseNotesFormatter.formatPlain(message))
    }

    @Test
    fun prepareFocusesUpdateSection() {
        val raw = """
            ## 更新内容
            - 修复设置单选选中态
            - 新增关于页

            ## 安装包
            - hongguo-watch-0.6.0-universal.apk

            Android 7.0+ · versionCode 57 · 可使用同签名的旧版本覆盖安装
        """.trimIndent()
        val prepared = ReleaseNotesFormatter.prepare(raw)
        assertTrue(prepared.contains("## 更新内容"))
        assertTrue(prepared.contains("修复设置单选选中态"))
        assertFalse(prepared.contains("hongguo-watch-0.6.0-universal.apk"))
        assertFalse(prepared.contains("versionCode 57"))
    }

    @Test
    fun formatPlainRendersHeadingsAndBullets() {
        val text = ReleaseNotesFormatter.formatPlain(
            """
            ## 更新内容
            - 第一项
            - 第二项

            补充说明一行
            """.trimIndent(),
        )
        assertTrue(text.contains("更新内容"))
        assertTrue(text.contains("· 第一项"))
        assertTrue(text.contains("· 第二项"))
        assertTrue(text.contains("补充说明一行"))
        assertFalse(text.contains("- 第一项"))
        assertEquals(
            """
            更新内容
            · 第一项
            · 第二项

            补充说明一行
            """.trimIndent(),
            text,
        )
    }

    @Test
    fun formatPlainBlankFallsBackEmpty() {
        assertTrue(ReleaseNotesFormatter.formatPlain("   ").isBlank())
        assertTrue(ReleaseNotesFormatter.formatPlain("<!-- only comment -->").isBlank())
    }

    @Test
    fun prepareWithoutSectionKeepsBody() {
        val prepared = ReleaseNotesFormatter.prepare("- 仅有列表\n- 另一项")
        assertTrue(prepared.contains("仅有列表"))
        assertTrue(prepared.contains("另一项"))
    }
}
