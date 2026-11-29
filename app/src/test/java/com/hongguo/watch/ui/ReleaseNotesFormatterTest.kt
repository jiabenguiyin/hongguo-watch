package com.hongguo.watch.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseNotesFormatterTest {
    private val colors = ReleaseNotesFormatter.Colors(
        heading = 0xFFFFFFFF.toInt(),
        body = 0xFFFFFFFF.toInt(),
        muted = 0xFF9A9A9A.toInt(),
    )

    @Test
    fun prepareFocusesUpdateSection() {
        val raw = """
            ## 更新内容
            - 修复设置单选选中态
            - 新增关于页

            ## 安装包
            - hongguo-watch-0.6.0-arm64-v8a.apk
            - hongguo-watch-0.6.0-armeabi-v7a.apk

            Android 7.0+ · versionCode 57 · 可使用同签名的旧版本覆盖安装
        """.trimIndent()
        val prepared = ReleaseNotesFormatter.prepare(raw)
        assertTrue(prepared.contains("## 更新内容"))
        assertTrue(prepared.contains("修复设置单选选中态"))
        assertFalse(prepared.contains("hongguo-watch-0.6.0-arm64-v8a.apk"))
        assertFalse(prepared.contains("versionCode 57"))
    }

    @Test
    fun formatRendersHeadingsAndBullets() {
        val text = ReleaseNotesFormatter.format(
            """
            ## 更新内容
            - 第一项
            - 第二项

            补充说明一行
            """.trimIndent(),
            colors,
        ).toString()
        assertTrue(text.contains("更新内容"))
        assertTrue(text.contains("· 第一项"))
        assertTrue(text.contains("· 第二项"))
        assertTrue(text.contains("补充说明一行"))
        assertFalse(text.contains("- 第一项"))
    }

    @Test
    fun formatBlankFallsBackEmpty() {
        assertTrue(ReleaseNotesFormatter.format("   ", colors).isBlank())
        assertTrue(ReleaseNotesFormatter.format("<!-- only comment -->", colors).isBlank())
    }

    @Test
    fun prepareWithoutSectionKeepsBody() {
        val prepared = ReleaseNotesFormatter.prepare("- 仅有列表\n- 另一项")
        assertTrue(prepared.contains("仅有列表"))
        assertTrue(prepared.contains("另一项"))
    }
}
