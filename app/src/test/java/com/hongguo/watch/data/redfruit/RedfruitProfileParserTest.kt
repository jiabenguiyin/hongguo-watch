package com.hongguo.watch.data.redfruit

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RedfruitProfileParserTest {
    @Test
    fun prefersAvatarUrlFromUserInfo() {
        val data = JSONObject()
            .put("avatar_url", "https://p3-passport.byteacctimg.com/img/user~tplv-obj.image")
            .put("user_avatar", "https://example.com/ignored.png")
        assertEquals(
            "https://p3-passport.byteacctimg.com/img/user~tplv-obj.image",
            RedfruitProfileParser.avatarUrl(data),
        )
    }

    @Test
    fun fallsBackToExpandAvatarUrl() {
        val data = JSONObject()
            .put("expand_avatar_url", "https://p26-passport.byteacctimg.com/img/x~300x300.image")
        assertEquals(
            "https://p26-passport.byteacctimg.com/img/x~300x300.image",
            RedfruitProfileParser.avatarUrl(data),
        )
    }

    @Test
    fun upgradesHttpAndProtocolRelative() {
        assertEquals(
            "https://cdn.example.com/a.png",
            RedfruitProfileParser.safeAvatarUrl("http://cdn.example.com/a.png"),
        )
        assertEquals(
            "https://cdn.example.com/a.png",
            RedfruitProfileParser.safeAvatarUrl("//cdn.example.com/a.png"),
        )
    }

    @Test
    fun rejectsBlankOrNonHttp() {
        assertEquals("", RedfruitProfileParser.safeAvatarUrl(""))
        assertEquals("", RedfruitProfileParser.safeAvatarUrl("not-a-url"))
        assertEquals("", RedfruitProfileParser.avatarUrl(JSONObject().put("user_avatar", "")))
    }

    @Test
    fun sessionRoundTripKeepsAvatar() {
        val session = StoredRedfruitSession(
            credentials = RedfruitCredentials("sessionid=example", "tok"),
            profile = RedfruitCloudProfile(
                id = "business-123",
                name = "魁首复仇者冷风",
                shelfUserId = "456",
                avatarUrl = "https://p3-passport.byteacctimg.com/img/user.image",
            ),
        )
        val restored = StoredRedfruitSession.read(JSONObject(session.toJson().toString()))
        assertEquals(session.profile.avatarUrl, restored.profile.avatarUrl)
        assertTrue(restored.profile.avatarUrl.startsWith("https://"))
    }
}
