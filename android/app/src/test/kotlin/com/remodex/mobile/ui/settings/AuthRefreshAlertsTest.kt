package com.remodex.mobile.ui.settings

import com.remodex.mobile.core.model.JSONValue
import java.time.Instant
import kotlin.test.*

class AuthRefreshAlertsTest {
    private fun event(id: String, status: String = "failed") = AuthRefreshNotice(id, "2", "备用账号", Instant.EPOCH, status,
        "TOKEN_REFRESH_HTTP_REJECTED", "refresh_request", listOf("401"))

    @Test fun deferredAlertReturnsOnNextOpenButReadAlertDoesNot() {
        val rows = listOf(event("first"))
        assertEquals(rows, unreadRefreshNotices(rows, emptySet()))
        assertTrue(unreadRefreshNotices(rows, emptySet(), setOf("first")).isEmpty())
        // Opening again resets the temporary dismissal set, not the persisted read set.
        assertEquals(rows, unreadRefreshNotices(rows, emptySet(), emptySet()))
        assertTrue(unreadRefreshNotices(rows, setOf("first"), emptySet()).isEmpty())
    }

    @Test fun newFailureForSameAccountStillAlertsAndReadDoesNotModifyFailure() {
        val first = event("first")
        val next = event("next")
        assertEquals(listOf(next), unreadRefreshNotices(listOf(next, first), setOf("first")))
        assertEquals("failed", first.status)
        assertEquals(listOf(first), unreadRefreshNotices(listOf(event("success", "refreshed"), first), emptySet()))
    }

    @Test fun interruptedIsAlertableButRunningAndSuccessfulAreNot() {
        val interrupted = event("interrupted", "interrupted")
        assertEquals(listOf(interrupted), unreadRefreshNotices(listOf(interrupted,event("running","running"),event("ok","refreshed")),emptySet()))
    }

    @Test fun decoderRetainsServerOperationIdentityAndHttpEvidence() {
        val row = JSONValue.Obj(mapOf("id" to JSONValue.Str("operation"), "profile" to JSONValue.Str("2"),
            "status" to JSONValue.Str("failed"), "startedAt" to JSONValue.Str("2026-11-29T04:00:00+08:00"),
            "errorCode" to JSONValue.Str("TOKEN_REFRESH_HTTP_REJECTED"), "errorStage" to JSONValue.Str("refresh_request"),
            "credentialOutcome" to JSONValue.Str("verified_and_saved"),
            "httpStatuses" to JSONValue.Arr(listOf(JSONValue.Str("401")))))
        val decoded = AuthRefreshNotice.decode(mapOf("records" to JSONValue.Arr(listOf(row)))).single()
        assertEquals("operation", decoded.id)
        assertEquals(listOf("401"), decoded.http)
        assertEquals("refresh_request", decoded.stage)
        assertEquals("verified_and_saved", decoded.credentialOutcome)
        assertFailsWith<IllegalArgumentException> { AuthRefreshNotice.decode(mapOf("records" to JSONValue.Arr(listOf(row,row)))) }
    }
}
