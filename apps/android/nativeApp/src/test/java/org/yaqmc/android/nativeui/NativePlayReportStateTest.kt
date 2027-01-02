package org.yaqmc.android.nativeui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class NativePlayReportStateTest {

    @Test
    fun parseHandlesMissingNullZeroAndValidTimestampsAndErrorCodes() {
        val waiting = NativePlayReportState.parse(
            JSONObject()
                .put("enabled", false)
                .put("reportStatus", "not-sent")
                .put("lastErrorCode", JSONObject.NULL)
                .put("lastReportedAtMs", JSONObject.NULL),
        )
        assertTrue(waiting.supported)
        assertTrue(waiting.loaded)
        assertEquals(false, waiting.enabled)
        assertEquals("not-sent", waiting.reportStatus)
        assertEquals("", waiting.lastError)
        assertNull(waiting.lastReportedAtMs)

        val zeroTimestamp = NativePlayReportState.parse(
            JSONObject()
                .put("enabled", true)
                .put("reportStatus", "reported")
                .put("lastReportedAtMs", 0L),
        )
        assertNull(zeroTimestamp.lastReportedAtMs)

        val reported = NativePlayReportState.parse(
            JSONObject()
                .put("enabled", true)
                .put("reportStatus", "reported")
                .put("lastReportedAtMs", 1_700_000_000_000L),
        )
        assertEquals(1_700_000_000_000L, reported.lastReportedAtMs)
        assertEquals("", reported.lastError)

        val unconfirmed = NativePlayReportState.parse(
            JSONObject()
                .put("enabled", true)
                .put("reportStatus", "unconfirmed")
                .put("lastErrorCode", "ret-4001"),
        )
        assertEquals("unconfirmed", unconfirmed.reportStatus)
        assertEquals("ret-4001", unconfirmed.lastError)
        assertNull(unconfirmed.lastReportedAtMs)
    }

    @Test
    fun formatReportTimeUsesExplicitTimeZone() {
        // 1970-01-01 05:07:09 UTC
        val formatted = formatReportTime(
            timestampMs = (5L * 3600L + 7L * 60L + 9L) * 1_000L,
            locale = Locale.US,
            timeZone = TimeZone.getTimeZone("UTC"),
        )
        assertEquals("05:07:09", formatted)
    }

    @Test
    fun resolvePlayReportSummaryCoversAllStates() {
        assertEquals(
            PlayReportSummaryKind.Error,
            resolvePlayReportSummary(NativePlayReportState(error = true, enabled = true)),
        )
        assertEquals(
            PlayReportSummaryKind.Disabled,
            resolvePlayReportSummary(NativePlayReportState(enabled = false, reportStatus = "reported")),
        )
        assertEquals(
            PlayReportSummaryKind.Waiting,
            resolvePlayReportSummary(NativePlayReportState(enabled = true, reportStatus = "not-sent")),
        )
        assertEquals(
            PlayReportSummaryKind.Reported,
            resolvePlayReportSummary(NativePlayReportState(enabled = true, reportStatus = "reported")),
        )
        assertEquals(
            PlayReportSummaryKind.ReportedAt,
            resolvePlayReportSummary(
                NativePlayReportState(enabled = true, reportStatus = "reported", lastReportedAtMs = 1_700_000_000_000L),
            ),
        )
        assertEquals(
            PlayReportSummaryKind.Unconfirmed,
            resolvePlayReportSummary(NativePlayReportState(enabled = true, reportStatus = "unconfirmed")),
        )
        assertEquals(
            PlayReportSummaryKind.UnconfirmedWithCode,
            resolvePlayReportSummary(
                NativePlayReportState(enabled = true, reportStatus = "unconfirmed", lastError = "cgi-1000"),
            ),
        )
    }
}
