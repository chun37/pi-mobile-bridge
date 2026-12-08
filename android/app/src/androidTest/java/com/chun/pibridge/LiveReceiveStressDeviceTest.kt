package com.chun.pibridge

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Deterministic live traffic through the production receive loop, reducer, cache and ChatScreen.
 * Uses synthetic data only, with no SSH, model API or user's conversation.
 */
@RunWith(AndroidJUnit4::class)
class LiveReceiveStressDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun sustainedSignedUpdatesRemainOrderedAndBoundedWhileTheChatIsDisplayed() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = BridgeStore.get(context)
        val mutableField = BridgeStore::class.java.getDeclaredField("mutable").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val mutable = mutableField.get(store) as MutableStateFlow<BridgeState>
        val original = mutable.value
        val profile = "live-stress-${java.util.UUID.randomUUID()}"
        val pane = "synthetic-pane"
        val file = File.createTempFile("live-receive-", ".jsonl", context.cacheDir)
        val updates = 1200
        val signature = "opaque-provider-signature-".repeat(700)
        fun message(n: Int) = JSONObject().put("role", "assistant").put("timestamp", 123)
            .put("content", JSONArray().put(JSONObject().put("type", "thinking")
                .put("thinking", "x".repeat(n)).put("thinkingSignature", signature)))
        try {
            file.bufferedWriter().use { output ->
                for (n in 1..updates) output.append(JSONObject().put("event", "session.event")
                    .put("sessionKey", pane).put("sessionId", "s").put("instanceId", "i").put("seq", n)
                    .put("kind", "message_update").put("payload", JSONObject().put("message", message(n))
                        .put("assistantMessageEvent", JSONObject().put("type", "thinking_delta")
                            .put("contentIndex", 0).put("delta", "x").put("partial", message(n))))
                    .toString()).append('\n')
            }
            ui.runOnUiThread { mutable.value = BridgeState(profileId = profile, selected = pane, connected = true,
                sessions = listOf(JSONObject().put("sessionKey", pane).put("sessionName", "synthetic live stress")
                    .put("sessionId", "s").put("instanceId", "i").put("bridge", true)),
                sessionStates = mapOf(pane to SessionUiState("s", "i", "working", 0, true, true)),
                chats = mapOf(pane to Conversation(sessionId = "s", instanceId = "i"))) }
            ui.setContent {
                val state by store.state.collectAsState()
                MaterialTheme { Column(Modifier.fillMaxSize()) { ChatScreen(store, state) } }
            }
            ui.waitForIdle()
            val method = BridgeStore::class.java.getDeclaredMethod("onEvent", JSONObject::class.java).apply { isAccessible = true }
            val runtime = Runtime.getRuntime()
            runtime.gc()
            val baseline = runtime.totalMemory() - runtime.freeMemory()
            var count = 0
            var maxChildren = 0
            var peakUsed = baseline
            val client = BridgeClient()
            client.events = { packet ->
                // This awaited main-thread application is the same contract used by BridgeStore.
                withContext(Dispatchers.Main.immediate) {
                    assertFalse(packet.getJSONObject("payload").getJSONObject("message")
                        .getJSONArray("content").getJSONObject(0).has("thinkingSignature"))
                    method.invoke(store, packet)
                    count++
                    assertEquals(count.toLong(), store.state.value.chats[pane]!!.seq)
                    maxChildren = maxOf(maxChildren, store.scope.coroutineContext[Job]!!.children.count())
                    peakUsed = maxOf(peakUsed, runtime.totalMemory() - runtime.freeMemory())
                }
                // Deliberately slow consumer: a fire-and-forget loop would create a backlog.
                delay(2)
            }
            val started = android.os.SystemClock.elapsedRealtime()
            withTimeout(120000) {
                file.inputStream().use { input ->
                    try { client.readPackets(input); fail("expected EOF disconnect") }
                    catch (e: IllegalStateException) { assertEquals("SSH connection closed", e.message) }
                }
            }
            assertEquals(updates, count)
            assertEquals("x".repeat(updates), store.state.value.chats[pane]!!.entries.single()
                .getJSONObject("message").getJSONArray("content").getJSONObject(0).getString("thinking"))
            assertTrue("unbounded event jobs: $maxChildren", maxChildren < 32)
            delay(1000)
            ui.waitForIdle()
            ui.onNodeWithTag("chat").assertIsDisplayed()
            runtime.gc()
            val retained = runtime.totalMemory() - runtime.freeMemory()
            assertTrue("retained heap=$retained", retained < runtime.maxMemory() * 3 / 4)
            File(context.filesDir, "live-receive-stress-proof.json").writeText(JSONObject()
                .put("updates", count).put("wireBytes", file.length()).put("maxScopeChildren", maxChildren)
                .put("baselineHeapAfterGc", baseline).put("peakUsedHeap", peakUsed).put("retainedHeapAfterGc", retained)
                .put("maxHeap", runtime.maxMemory()).put("durationMs", android.os.SystemClock.elapsedRealtime() - started)
                .put("messagesSent", 0).toString(2))
        } finally {
            file.delete()
            withContext(Dispatchers.Main) { store.select("") }
            delay(1000)
            val cacheId = java.security.MessageDigest.getInstance("SHA-256")
                .digest("${profile.length}:$profile$pane".toByteArray()).joinToString("") { "%02x".format(it) }
            File(context.filesDir, "conversations/$cacheId.json").delete()
            withContext(Dispatchers.Main) { mutable.value = original }
        }
    }
}
