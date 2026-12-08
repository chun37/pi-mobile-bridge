package com.chun.pibridge

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Read-only diagnostic of the unchanged app. Stops network input before heap exhaustion.
 * No send, reload, abort or terminal/pane operations. Proof contains metrics, never body text.
 */
@RunWith(AndroidJUnit4::class)
class LiveMemoryDiagnosticDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun observeRetainedHistoryAndLiveEventBacklogWithoutChangingProductionCode() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("readOnlyExisting") == "true")
        val profile = args.getString("profileId") ?: error("Pass profileId")
        val pane = args.getString("pane") ?: error("Pass pane")
        val duration = args.getString("durationSeconds")?.toInt() ?: 90
        require(duration in 1..120)
        val store = BridgeStore.get(ui.activity)
        val proof = File(ui.activity.filesDir, "live-memory-diagnostic.jsonl")
        proof.writeText("")
        ui.runOnUiThread {
            if (!store.connectionActive) store.connect(store.profiles.all().first { it.id == profile })
        }
        ui.waitUntil(30000) {
            store.state.value.connected && store.state.value.sessions.any { it.optString("sessionKey") == pane }
        }
        val clientField = BridgeStore::class.java.getDeclaredField("client").apply { isAccessible = true }
        val client = clientField.get(store) as BridgeClient
        val original = client.events
        val received = AtomicLong()
        val lastSeq = AtomicLong()
        client.events = { packet ->
            if (packet.optString("event") == "session.event" && packet.optString("sessionKey") == pane) {
                received.incrementAndGet(); lastSeq.set(packet.optLong("seq"))
            }
            original(packet)
        }
        ui.runOnUiThread { store.select(pane) }
        val runtime = Runtime.getRuntime()
        val started = android.os.SystemClock.elapsedRealtime()
        var stopped = false
        try {
            while (android.os.SystemClock.elapsedRealtime() - started < duration * 1000L) {
                val state = store.state.value
                val used = runtime.totalMemory() - runtime.freeMemory()
                val children = store.scope.coroutineContext[Job]!!.children.count()
                val chat = state.chats[pane]
                val row = JSONObject().put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started)
                    .put("usedHeap", used).put("allocatedHeap", runtime.totalMemory()).put("maxHeap", runtime.maxMemory())
                    .put("scopeChildren", children).put("receivedEvents", received.get()).put("wireSeq", lastSeq.get())
                    .put("appliedSeq", chat?.seq ?: 0).put("chats", state.chats.size)
                    .put("entries", chat?.entries?.size ?: 0).put("errorPresent", state.error.isNotEmpty())
                proof.appendText(row.toString() + "\n")
                if (used >= 160L * 1024 * 1024 || children >= 200) {
                    // Separate live retention from startup/transient garbage in this diagnostic.
                    runtime.gc()
                    val afterGc = runtime.totalMemory() - runtime.freeMemory()
                    proof.appendText(JSONObject().put("afterGcHeap", afterGc)
                        .put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started).toString() + "\n")
                    if (afterGc >= 160L * 1024 * 1024 || children >= 200) {
                        stopped = true
                        proof.appendText(JSONObject().put("stoppedInputForSafety", true).toString() + "\n")
                        client.close()
                        break
                    }
                }
                Thread.sleep(200)
            }
        } finally {
            client.events = original
            proof.appendText(JSONObject().put("complete", true).put("stoppedInputForSafety", stopped).toString() + "\n")
        }
    }
}
