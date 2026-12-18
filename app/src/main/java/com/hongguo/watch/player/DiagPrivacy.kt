package com.hongguo.watch.player

import org.json.JSONObject

/** The same filter applies before storage, to older pending rows and to the text report. */
internal object DiagPrivacy {
    private val secret = Regex(
        """(?i)(?:\b(?:bearer|basic)\s+|(?:cookie|authorization|token|password|passwd|pwd|access[_-]?key|sessionid|spade_a|key_seed)\s*["']?\s*[:=]).*""",
    )
    private val address = Regex(
        """(?i)(?:\b(?:https?|file|content)://|\b(?:[\w-]+\.)+[\w-]+(?::\d+)?/)\S+""",
    )
    private val identifier = Regex(
        """(?i)\b(?:series|episode|video|book|item|user|account|install|device|android|author|play|content)(?:[_-]?(?:id|title)(?:[_-]?str)?)?["']?\s*[:=]\s*["']?[^\s,;)}]+|\b(?:vid|uid|iid|cdid|aid|phone|mobile)\s*[:=]\s*\S+""",
    )
    private val longNumber = Regex("""(?<![0-9])[0-9]{10,}(?![0-9])""")

    fun message(value: String): String {
        // Bound work before running patterns on text originating in network or codec errors.
        val raw = value.take(1024).replace('\n', ' ').replace('\r', ' ').trim()
        if (raw.startsWith("{") || (raw.startsWith("[") && raw.length > 32)) {
            return "[structured payload omitted]"
        }
        val text = raw.substringBefore('{')
        return text.replace(secret, "[redacted]")
            .replace(address, "[url]")
            .replace(identifier, "[id]")
            .replace(longNumber, "[id]")
            .take(240)
    }

    /** Rebuild known events instead of forwarding arbitrary JSON written by an older version. */
    fun pendingEvent(raw: String): String? {
        if (!raw.startsWith('{')) return null
        return try {
            val source = JSONObject(raw)
            val name = source.getString("name")
            val details = source.getJSONObject("details")
            val safe = when (name) {
                "app_start" -> JSONObject().put("cold_start", details.optBoolean("cold_start", true))
                "cast_control" -> CastDiagDetails.clean(details) ?: return null
                "debug_log" -> {
                    val level = details.optString("level").takeIf { it in setOf("I", "W", "E") } ?: "I"
                    val text = details.opt("message") as? String ?: return null
                    JSONObject().put("level", level).put("tag", PlayerDiagLog.TAG).put("message", message(text))
                }
                // An interrupted upload may have appended an earlier version/profile at the end.
                // The new upload carries a freshly generated pair in its first batch.
                else -> return null
            }
            JSONObject().put("time", source.getLong("time")).put("name", name).put("details", safe).toString()
        } catch (_: Exception) {
            null
        }
    }
}

/** Maps accepted wire events back to their positions in the immutable, unfiltered file snapshot. */
internal class DiagUploadPlan(header: List<String>, source: List<String>) {
    private val ends = ArrayList<Int>(source.size + header.size)
    val events = buildList {
        header.forEach { add(it); ends.add(0) }
        source.forEachIndexed { index, raw ->
            val sanitized = DiagPrivacy.pendingEvent(raw) ?: return@forEachIndexed
            add(sanitized)
            ends.add(index + 1)
        }
    }

    fun rawThrough(acceptedEvents: Int): Int = if (acceptedEvents == 0) 0 else ends[acceptedEvents - 1]
}
