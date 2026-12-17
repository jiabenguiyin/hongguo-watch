package com.hongguo.watch.player

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CastDiagnosticsTest {
    @Test fun manualUploadKeepsOnlyProtocolEnumsAndBoundedMeasurements() {
        val details = JSONObject()
            .put("receiver_kind", "dlna").put("operation", "volume").put("phase", "readback")
            .put("outcome", "not_confirmed").put("avtransport_version", 1).put("rendering_version", 2)
            .put("read_before", 6).put("requested", 10).put("read_after", 6).put("read_attempts", 3)
            .put("step", 4).put("elapsed_ms", 658).put("input_source", "phone_key")
            .put("fault_category", "untrusted receiver text")
            .put("maximum", 90000).put("minimum", 1.5)
            .put("ip", "192.168.0.5").put("url", "https://example.invalid/secret")
            .put("name", "device nickname").put("series_title", "private title").put("serial", "device serial")
            .put("credential", "secret")
        val raw = JSONObject().put("name", "cast_control").put("time", 123L).put("details", details)
        val wire = JSONObject(requireNotNull(DiagPrivacy.pendingEvent(raw.toString())))
        val sent = wire.getJSONObject("details")
        assertEquals(6, sent.getInt("read_before"))
        assertEquals(10, sent.getInt("requested"))
        assertEquals(6, sent.getInt("read_after"))
        assertEquals(4, sent.getInt("step"))
        assertEquals("not_confirmed", sent.getString("outcome"))
        assertEquals("phone_key", sent.getString("input_source"))
        val arbitrarySource = CastDiagDetails.clean(details.put("input_source", "untrusted raw key or device id"))!!
        assertFalse(arbitrarySource.has("input_source"))
        for (key in listOf("ip", "url", "name", "series_title", "serial", "credential", "fault_category", "minimum", "maximum")) {
            assertFalse(sent.has(key))
        }
        assertEquals(2, sent.getInt("rendering_version"))
    }

    @Test fun rejectsUnknownEventsAndDisallowsOperationUnrelatedDetails() {
        val details = JSONObject().put("receiver_kind", "dlna").put("operation", "sync").put("phase", "poll")
            .put("outcome", "state_change").put("elapsed_ms", 135).put("interval_ms", 1000).put("requested", 10)
        val row = CastDiagDetails.clean(details)!!
        assertEquals(135, row.getInt("elapsed_ms"))
        assertEquals(1000, row.getInt("interval_ms"))
        assertFalse(row.has("requested"))
        assertNull(CastDiagDetails.clean(details.put("phase", "arbitrary payload")))
        assertNull(CastDiagDetails.clean(details.put("phase", "poll").put("receiver_kind", "guessed-device")))
    }
}
