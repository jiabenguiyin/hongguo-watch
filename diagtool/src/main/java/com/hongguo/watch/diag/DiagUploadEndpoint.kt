package com.hongguo.watch.diag

internal object DiagUploadEndpoint {
    const val PATH = "/terminal/upload/diagnostics"

    fun resolve(configured: String): String? {
        val raw = configured.trim()
        if (raw.isEmpty()) return null
        val trimmed = raw.trimEnd('/')
        return if (trimmed.endsWith(PATH)) trimmed else trimmed + PATH
    }
}
