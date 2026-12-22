// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import java.math.BigInteger
import java.security.MessageDigest

/**
 * 匿名灰度分组与遥测假名。
 *
 * 输入只使用本地随机生成、与账号无关的 install id；不把它发送给服务端。
 * 分组哈希带固定域分隔串，和诊断/统计用途的哈希彼此不可关联。
 */
internal object UpstreamRollout {
    fun bucketFor(installId: String): Int {
        val id = installId.trim()
        if (id.isEmpty()) return 0
        return BigInteger(1, digest("hg-upstream-bucket-v1:$id")).mod(BigInteger.valueOf(100)).toInt()
    }

    /** 16 位小写十六进制假名；没有 install id 时返回空串。 */
    fun clientHash(installId: String): String {
        val id = installId.trim()
        if (id.isEmpty()) return ""
        return digest("hg-upstream-client-v1:$id").take(8).joinToString("") { "%02x".format(it) }
    }

    private fun digest(input: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
}
