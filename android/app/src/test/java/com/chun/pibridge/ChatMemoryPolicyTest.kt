package com.chun.pibridge

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatMemoryPolicyTest {
    private fun chat(id: String) = Conversation(entries = listOf(JSONObject().put("entryId", id)), leaf = id, seq = 8)

    @Test fun onlyTheViewedHistoryIsRetained() {
        val a = chat("a"); val b = chat("b")
        val next = BridgeState(chats = mapOf("a" to a, "b" to b)).retainingViewedChat("b")
        assertEquals(setOf("b"), next.chats.keys); assertSame(b, next.chats["b"])
    }

    @Test fun leavingTheChatDropsAllLoadedHistories() {
        assertTrue(BridgeState(chats = mapOf("a" to chat("a"))).retainingViewedChat("").chats.isEmpty())
    }

    @Test fun unconfirmedDraftsSurviveWithoutKeepingTheOldHistory() {
        val draft = JSONObject().put("clientMsgId", "unconfirmed").put("text", "do not lose")
        val old = chat("a").copy(pending = listOf(draft), sessionId = "s", instanceId = "i")
        val evicted = BridgeState(chats = mapOf("a" to old)).retainingViewedChat("b").chats["a"]!!
        assertTrue(evicted.entries.isEmpty()); assertEquals("", evicted.leaf); assertEquals(0L, evicted.seq)
        assertSame(draft, evicted.pending.single()); assertFalse(evicted.hasLoadedHistory())
    }

    @Test fun stalePacketsCannotRecreateAnEvictedHistoryButStillUpdateTheBadge() {
        val state = BridgeState(connected = true, selected = "other", sessions = listOf(JSONObject().put("sessionKey", "p").put("bridge", true)),
            sessionStates = mapOf("p" to SessionUiState("s", "i", "done", 0, true, true)))
        val packet = JSONObject().put("sessionId", "s").put("instanceId", "i").put("seq", 1)
            .put("kind", "agent_start").put("payload", JSONObject())
        val next = state.reduceSessionPacket("p", packet)
        assertTrue(next.state.chats.isEmpty()); assertFalse(next.resync)
        assertEquals("working", next.state.sessionUi("p").phase)
    }

    @Test fun streamingCopiesOnlyChangedContainersAndDoesNotMutateTheOldSnapshot() {
        val unchanged = JSONObject().put("type", "thinking").put("thinking", "keep")
        val originalBlock = JSONObject().put("type", "text").put("text", "a")
        val original = JSONObject().put("role", "assistant").put("timestamp", 1)
            .put("content", JSONArray().put(originalBlock).put(unchanged))
        val old = Conversation(entries = listOf(JSONObject().put("message", original)))
        val next = accumulateStream(old, original, JSONObject().put("type", "text_delta")
            .put("contentIndex", 0).put("delta", "b"))
        assertEquals("a", originalBlock.getString("text"))
        assertEquals("ab", next.getJSONArray("content").getJSONObject(0).getString("text"))
        assertNotSame(original.getJSONArray("content"), next.getJSONArray("content"))
        assertSame(unchanged, next.getJSONArray("content").getJSONObject(1))
    }

    @Test fun toolCardsDoNotCloneUnchangedArgumentsThroughJsonStrings() {
        val args = JSONObject().put("command", "test")
        val card = JSONObject().put("entryId", "tool:x").put("args", args).put("toolCallId", "x")
        val old = Conversation(entries = listOf(card), seq = 1)
        val next = Reducer.event(old, JSONObject().put("seq", 2).put("kind", "tool_execution_end")
            .put("payload", JSONObject().put("toolCallId", "x").put("durationMs", 42)))
        assertFalse(card.has("durationMs")); assertSame(args, next.entries.single().getJSONObject("args"))
        assertEquals(42L, next.entries.single().getLong("durationMs"))
    }
}
