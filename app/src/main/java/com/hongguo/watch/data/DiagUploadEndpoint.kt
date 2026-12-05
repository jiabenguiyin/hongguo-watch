package com.hongguo.watch.data

/**
 * 将构建注入的 [BuildConfig.DIAG_UPLOAD_URL] / `HG_DIAG_UPLOAD_URL` 解析为自建诊断上传完整路径。
 * 空字符串表示未配置（走公开粘贴降级）。
 *
 * 支持非标准端口（如 `https://host:8443`）：仅做末尾 `/` 裁剪与路径拼接，**保留** `:port`，
 * 不会改写成 443/80。适用于服务端禁用 80/443、只开 8443 等场景。
 */
internal object DiagUploadEndpoint {
    const val PATH = "/terminal/upload/diagnostics"

    fun resolve(configured: String): String? {
        val raw = configured.trim()
        if (raw.isEmpty()) return null
        // 只 trim 路径末尾的 `/`，勿触碰 `host:8443` 中的冒号端口
        val trimmed = raw.trimEnd('/')
        return if (trimmed.endsWith(PATH)) {
            trimmed
        } else {
            trimmed + PATH
        }
    }
}
