package com.chun.pibridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReloadIdentityTest {
    @Test fun resetIsCapturableBeforeDiscoveryRestoresTheSessionIds() {
        val key = "fixture"
        val unavailable = JSONObject().put("sessionKey", key).put("bridge", false)
        val state = BridgeState(connected = true).withSessionList(listOf(unavailable))
        val reset = JSONObject().put("sessionId", "session").put("instanceId", "new").put("bridge", true)
        val next = state.withSessionUi(key, SessionUiReducer.unavailable(
            SessionUiReducer.metadata(state.sessionUi(key), reset)))
        assertFalse(next.sessions.single().has("sessionId"))
        assertTrue(reloadIdentityMatches(next.sessionUi(key), "session", "new"))
    }

    @Test fun aNewReloadInvalidatesAnOlderCaptureEvenWithinTheSameSession() {
        assertFalse(reloadIdentityMatches(SessionUiState("session", "new"), "session", "old"))
    }

    @Test fun switchingSessionsInvalidatesTheCapture() {
        assertFalse(reloadIdentityMatches(SessionUiState("other", "instance"), "session", "instance"))
    }

    @Test fun missingIdentityDoesNotAuthorizeACapture() {
        val state = SessionUiState()
        assertFalse(reloadIdentityMatches(state, "", ""))
        assertFalse(reloadIdentityMatches(state, "session", ""))
        assertFalse(reloadIdentityMatches(state, "", "instance"))
    }
}
