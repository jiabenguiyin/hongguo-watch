package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanzouShareTest {
    @Test
    fun parsesBulletLinkAndNearbyPassword() {
        val body = """
            ## 安装包

            - **蓝奏云**：https://wwab.lanzouq.com/iAbCdEf12345
              提取码：a1b2

            Android 7.0+
        """.trimIndent()
        val share = LanzouShare.parse(body)
        assertEquals("https://wwab.lanzouq.com/iAbCdEf12345", share?.url)
        assertEquals("a1b2", share?.password)
    }

    @Test
    fun parsesMarkdownLinkAndPasswordOnSameLine() {
        val body = "[蓝奏云下载](https://www.ilanzou.com/s/abc123) 密码: 9xYz"
        val share = LanzouShare.parse(body)
        assertEquals("https://www.ilanzou.com/s/abc123", share?.url)
        assertEquals("9xYz", share?.password)
    }

    @Test
    fun parsesUnlabelledLanzouUrl() {
        val share = LanzouShare.parse("备用下载：https://wwa.lanzoui.com/abc_123")
        assertEquals("https://wwa.lanzoui.com/abc_123", share?.url)
        assertNull(share?.password)
    }

    @Test
    fun trimsTrailingChinesePunctuation() {
        val share = LanzouShare.parse("蓝奏云：https://wwa.lanzoui.com/abc123。")
        assertEquals("https://wwa.lanzoui.com/abc123", share?.url)
    }

    @Test
    fun ignoresReleaseNotesWithoutLanzouLink() {
        assertNull(LanzouShare.parse("## 更新内容\n- 修复了若干问题。\n- 发布页：https://github.com/example/repo"))
        assertNull(LanzouShare.parse("蓝奏云说明：https://github.com/example/repo/releases"))
        assertNull(LanzouShare.parse("蓝奏云暂时不可用"))
        assertNull(LanzouShare.parse(""))
    }

    @Test
    fun passwordOutsideNearbyLinesIsIgnored() {
        val body = """
            蓝奏云：https://wwa.lanzoui.com/abc123
            其他：一些说明
            更多：说明
            说明：说明
            提取码：abcd
        """.trimIndent()
        val share = LanzouShare.parse(body)
        assertEquals("https://wwa.lanzoui.com/abc123", share?.url)
        assertNull(share?.password)
    }
}
