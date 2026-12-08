package com.chun.pibridge

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in: browse existing sessions and reconnect, with no model/pane mutations. */
@RunWith(AndroidJUnit4::class)
class HistoryMemoryNavigationDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun repeatedNavigationFullResyncAndReconnectKeepOnlyTheViewedHistory() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("readOnlyExisting") == "true")
        val profileId = args.getString("profileId") ?: error("Pass profileId")
        val pane = args.getString("pane") ?: error("Pass pane")
        val store = BridgeStore.get(ui.activity)
        val profile = store.profiles.all().first { it.id == profileId }
        val proof = File(ui.activity.filesDir, "history-memory-navigation-proof.json")
        val samples = JSONArray()
        val runtime = Runtime.getRuntime()
        val started = android.os.SystemClock.elapsedRealtime()
        fun sample(stage: String) {
            runtime.gc()
            val state = store.state.value
            val retained = runtime.totalMemory() - runtime.freeMemory()
            val fullChats = state.chats.values.count { it.entries.isNotEmpty() }
            samples.put(JSONObject().put("stage", stage).put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started)
                .put("retainedHeapAfterGc", retained).put("loadedHistories", fullChats)
                .put("entries", state.chats[state.selected]?.entries?.size ?: 0)
                .put("scopeChildren", store.scope.coroutineContext[Job]!!.children.count())
                .put("errorPresent", state.error.isNotEmpty()))
            proof.writeText(JSONObject().put("samples", samples).put("messagesSent", 0).toString(2))
            if (retained >= 160L * 1024 * 1024) {
                ui.runOnUiThread { store.disconnect() }
                fail("safety stop: retained heap=$retained")
            }
            assertTrue("multiple retained histories: $fullChats", fullChats <= 1)
            assertEquals("", state.error)
        }
        fun browse(key: String, minEntries: Int = 0) {
            ui.runOnUiThread { store.select(key) }
            ui.waitUntil(60000) {
                store.state.value.chats[key]?.let { it.sessionId.isNotEmpty() && it.entries.size >= minEntries } == true ||
                    store.state.value.error.isNotEmpty()
            }
            // Drain the transition and cache writer; neither waits for a model response.
            runBlocking {
                withTimeout(60000) {
                    val jobs = withContext(Dispatchers.Main) {
                        val field = BridgeStore::class.java.getDeclaredField("viewJob").apply { isAccessible = true }
                        listOfNotNull(field.get(store) as? Job)
                    }
                    jobs.forEach { it.join() }
                }
            }
            Thread.sleep(1000)
        }
        ui.runOnUiThread { if (!store.connectionActive) store.connect(profile) }
        ui.waitUntil(30000) { store.state.value.connected && store.state.value.sessions.any { it.optString("sessionKey") == pane } }
        browse(pane, 3000)
        sample("initial-large")
        val other = args.getString("otherPane") ?: store.state.value.sessions.first {
            it.optBoolean("bridge") && it.optString("sessionKey") != pane
        }.optString("sessionKey")
        require(other != pane && other.isNotEmpty())
        repeat(2) { round ->
            browse(other); sample("other-$round")
            browse(pane, 3000); sample("back-large-$round")
            runBlocking { withTimeout(60000) { store.open(pane, true) } }
            Thread.sleep(1000)
            sample("full-resync-$round")
        }
        ui.runOnUiThread { repeat(6) { store.select(if (it % 2 == 0) other else pane) } }
        browse(pane, 3000)
        sample("rapid-navigation")
        // Exercise the control event path: it must schedule refresh, not deadlock the reader.
        val event = BridgeStore::class.java.getDeclaredMethod("onEvent", JSONObject::class.java).apply { isAccessible = true }
        ui.runOnUiThread { event.invoke(store, JSONObject().put("event", "resync").put("sessionKey", pane)) }
        runBlocking {
            withTimeout(60000) {
                val job = withContext(Dispatchers.Main) {
                    BridgeStore::class.java.getDeclaredField("refreshEventJob").apply { isAccessible = true }.get(store) as? Job
                }
                job?.join()
            }
        }
        sample("control-event-refresh")
        ui.runOnUiThread { store.disconnect(); store.connect(profile) }
        ui.waitUntil(30000) { store.state.value.connected }
        browse(pane, 3000)
        sample("reconnected")
        repeat(12) { Thread.sleep(5000); sample("displayed-${(it + 1) * 5}s") }
        assertTrue(store.state.value.connected)
        assertEquals(pane, store.state.value.selected)
        ui.waitForIdle()
    }
}
