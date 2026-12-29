// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

/** Try the primary route for a tone first, then at most one legacy POST.
 * A change of tone cannot fix a round made solely of transport failures.
 */
internal object AudioStreamRoutePlan {
    data class Attempt<T>(val value: T? = null, val noSuchTone: Boolean = false)

    fun <T : Any> resolve(
        hosts: List<String>,
        tones: List<Long>,
        beforeAttempt: () -> Unit,
        playInfo: (String, Long) -> Attempt<T>,
        playUrl: ((String, Long) -> Attempt<T>)?,
    ): T {
        val uniqueHosts = hosts.distinct()
        var lastError: Exception? = null
        for (tone in tones.distinct()) {
            fun attempt(action: () -> Attempt<T>): Attempt<T>? {
                beforeAttempt()
                return try {
                    action()
                } catch (error: Exception) {
                    if (DetailRoutePlan.mustStop(error)) throw error
                    lastError = error
                    null
                }
            }
            var noSuchTone = false
            for (host in uniqueHosts) {
                val result = attempt { playInfo(host, tone) }
                result?.value?.let { return it }
                if (result?.noSuchTone == true) {
                    noSuchTone = true
                    break
                }
            }
            if (noSuchTone) continue
            if (playUrl != null && uniqueHosts.isNotEmpty()) {
                val result = attempt { playUrl(uniqueHosts.first(), tone) }
                result?.value?.let { return it }
                if (result?.noSuchTone == true) continue
            }
            // Only an explicit tone mismatch justifies changing the user's voice selection.
            break
        }
        throw IllegalStateException(lastError?.message ?: "本章音频暂时无法获取", lastError)
    }
}
