package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanzouResolverTest {
    @Test
    fun solvesCurrentAcwChallengeCookie() {
        val html = "<html><script>var arg1='957A9DAAAD81285BAB231805B24F297CF8B17A4F';</script></html>"
        assertEquals(
            "6b25ecfadaa29486b4cd4a69b1c130aa8eff8464",
            LanzouResolver.acwScV2Cookie(html),
        )
    }

    @Test
    fun rejectsBrokenChallenge() {
        assertNull(LanzouResolver.acwScV2Cookie("<html><script>var arg1='not-hex';</script></html>"))
        assertNull(LanzouResolver.acwScV2CookieForArg1("ABCD"))
        assertNull(LanzouResolver.acwScV2Cookie(""))
    }
}
