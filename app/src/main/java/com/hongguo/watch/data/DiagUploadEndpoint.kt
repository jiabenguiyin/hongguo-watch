package com.hongguo.watch.data

/**
 * 将构建注入的 [HG_DIAG_UPLOAD_URL] 解析为自建诊断上传完整路径。
 * 空字符串表示未配置（走公开粘贴降级）。
 */
internal object DiagUploadEndpoint {
    const val PATH = "/terminal/upload/diagnostics"

    fun resolve(configured: String): String? {
        val raw = configured.trim()
        if (raw.isEmpty()) return null
        val trimmed = raw.trimEnd('/')
        return if (trimmed.endsWith(PATH)) {
            trimmed
        } else {
            trimmed + PATH
        }
    }
}
