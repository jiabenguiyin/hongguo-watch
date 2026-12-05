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
    fun keepsFullUploadPath() {
        val full = "https://diag.example.com/terminal/upload/diagnostics"
        assertEquals(full, DiagUploadEndpoint.resolve(full))
        assertEquals(full, DiagUploadEndpoint.resolve("$full/"))
    }
}
