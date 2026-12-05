package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiagUploadEndpointTest {
    @Test
    fun emptyMeansUnset() {
        assertNull(DiagUploadEndpoint.resolve(""))
        assertNull(DiagUploadEndpoint.resolve("   "))
    }

    @Test
    fun appendsPathToBase() {
        assertEquals(
            "https://diag.example.com/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("https://diag.example.com"),
        )
        assertEquals(
            "https://diag.example.com/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("https://diag.example.com/"),
        )
    }

    @Test
    fun preservesNonstandardPort() {
        // 80/443 不可用时：base 带 :8443 / :18766 等端口，拼接不得丢掉端口
        assertEquals(
            "https://diag.example.com:8443/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("https://diag.example.com:8443"),
        )
        assertEquals(
            "https://diag.example.com:8443/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("https://diag.example.com:8443/"),
        )
        val full = "https://diag.example.com:8443/terminal/upload/diagnostics"
        assertEquals(full, DiagUploadEndpoint.resolve(full))
        assertEquals(full, DiagUploadEndpoint.resolve("$full/"))
        assertEquals(
            "http://192.168.1.10:8080/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("http://192.168.1.10:8080"),
        )
    }

    @Test
    fun productionBaseKeepsHttpIpAndPort() {
        assertEquals(
            "http://121.4.26.60:18766/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("http://121.4.26.60:18766"),
        )
        assertEquals(
            "http://121.4.26.60:18766/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("http://121.4.26.60:18766/"),
        )
    }

    @Test
    fun keepsFullUploadPath() {
        val full = "https://diag.example.com/terminal/upload/diagnostics"
        assertEquals(full, DiagUploadEndpoint.resolve(full))
        assertEquals(full, DiagUploadEndpoint.resolve("$full/"))
    }
}
