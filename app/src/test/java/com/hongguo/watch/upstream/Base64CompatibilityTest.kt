package com.hongguo.watch.upstream

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class Base64CompatibilityTest {
    @Test fun matchesStandardAndUrlEncodingsAcrossLengths() {
        for (n in 0..128) {
            val raw = ByteArray(n) { (it * 97 + n).toByte() }
            val standard = Base64.getEncoder().encodeToString(raw)
            val url = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
            assertEquals(standard, raw.base64())
            assertEquals(url, raw.base64UrlUnpadded())
            for (s in listOf(standard, standard.trimEnd('='), url, standard.removeSuffix("="))) {
                assertArrayEquals(raw, decode64(s))
            }
        }
    }

    @Test fun invalidInputStillFails() {
        for (s in listOf("A", "A===", "a b", "YWJj\n", "YQ===", "YWJj=", "Q=Q", "AA%/", "===")) {
            assertThrows(s, IllegalArgumentException::class.java) { decode64(s) }
        }
    }
}
