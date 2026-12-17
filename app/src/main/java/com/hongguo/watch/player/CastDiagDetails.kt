package com.hongguo.watch.player

import org.json.JSONObject

/** Manual report payload: allow only protocol enums and bounded numbers, never device or media identity. */
internal object CastDiagDetails {
    fun clean(input: JSONObject): JSONObject? {
        if (input.optString("receiver_kind") != "dlna") return null
        val operation = input.optString("operation")
        val phases = when (operation) {
            "receiver" -> setOf("connected")
            "volume" -> setOf("read_before", "set", "readback")
            "quality" -> setOf("prepare", "switch", "restore")
            "sync" -> setOf("poll")
            else -> return null
        }
        val phase = input.optString("phase").takeIf { it in phases } ?: return null
        val outcome = input.optString("outcome").takeIf { it in setOf(
            "ready", "changed", "at_limit", "not_confirmed", "failed", "unsupported",
            "applied", "kept", "restored", "source_changed", "cancelled", "state_change", "progress_jump", "both",
        ) } ?: return null
        val safe = JSONObject()
            .put("receiver_kind", "dlna").put("operation", operation).put("phase", phase).put("outcome", outcome)
        fun keep(key: String, range: LongRange) {
            val n = input.opt(key) as? Number ?: return
            val v = n.toLong()
            if (v.toDouble() == n.toDouble() && v in range) safe.put(key, v)
        }
        keep("avtransport_version", 1L..3L)
        keep("rendering_version", 1L..3L)
        keep("elapsed_ms", 0L..60_000L)
        if (operation == "volume") {
            (input.opt("input_source") as? String)
                ?.takeIf { it == "panel" || it == "phone_key" }
                ?.let { safe.put("input_source", it) }
            listOf("read_before", "requested", "read_after", "minimum", "maximum", "step").forEach { keep(it, 0L..65_535L) }
            keep("read_attempts", 1L..3L)
        }
        if (operation == "quality") {
            keep("previous_quality", 240L..1080L)
            keep("requested_quality", 240L..1080L)
        }
        if (operation == "sync") keep("interval_ms", 200L..10_000L)
        input.optString("fault_category").takeIf {
            it in setOf("upnp_fault", "unsupported", "timeout", "io", "invalid_data", "cancelled", "other")
        }?.let { safe.put("fault_category", it) }
        keep("fault_code", 400L..899L)
        return safe
    }
}
