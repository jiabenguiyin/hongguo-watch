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
            "https://example.test:8443/prefix/terminal/upload/diagnostics",
            DiagUploadEndpoint.resolve("https://example.test:8443/prefix/"),
        )
    }

    @Test
    fun productionUsesExistingTlsListenerWithExactUploadPath() {
        val target = "https://121.4.26.60:18768/terminal/upload/diagnostics"
        assertEquals(target, DiagUploadEndpoint.resolve("https://121.4.26.60:18768"))
        assertEquals(target, DiagUploadEndpoint.resolve(" https://121.4.26.60:18768/ "))
    }

    @Test
    fun rejectsCleartextSecretsAndAmbiguousUrls() {
        for (url in listOf(
            "http://121.4.26.60:18766",
            "http://192.168.1.10:8080",
            "http://localhost:8080/",
            "https://test:password@example.test",
            "https://test@example.test/",
            "https://example.test/?auth=test",
            "https://example.test/#private",
            "https://example.test:65536",
            "https://example.test:0",
            "https://example.test\\other",
            "https:/example.test", "https://", "://",
        )) assertNull(url, DiagUploadEndpoint.resolve(url))
    }

    @Test
    fun keepsFullUploadPath() {
        val full = "https://diag.example.com/terminal/upload/diagnostics"
        assertEquals(full, DiagUploadEndpoint.resolve(full))
        assertEquals(full, DiagUploadEndpoint.resolve("$full/"))
    }
}
