package com.chun.pibridge

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in browsing only: no prompts, reload, abort, terminal input or pane lifecycle actions. */
@RunWith(AndroidJUnit4::class)
class LargeHistoryUiDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun actualChatScreenLoadsAndSavesExistingLargeHistory() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("readOnlyExisting") == "true")
        val profileId = args.getString("profileId") ?: error("Pass profileId")
        val pane = args.getString("pane") ?: error("Pass pane")
        val sessionId = args.getString("sessionId") ?: error("Pass sessionId")
        val store = BridgeStore.get(ui.activity)
        ui.runOnUiThread {
            if (!store.connectionActive) store.connect(store.profiles.all().first { it.id == profileId })
        }
        ui.waitUntil(30000) {
            store.state.value.connected && store.state.value.sessions.any {
                it.optString("sessionKey") == pane && it.optString("sessionId") == sessionId
            }
        }
        val started = System.currentTimeMillis()
        ui.runOnUiThread { store.select(pane) }
        ui.waitUntil(60000) {
            store.state.value.chats[pane]?.let { it.sessionId == sessionId && it.entries.size > 3000 } == true ||
                store.state.value.error.isNotEmpty()
        }
        assertEquals("", store.state.value.error)
        assertEquals(pane, store.state.value.selected)
        val id = MessageDigest.getInstance("SHA-256")
            .digest("${profileId.length}:$profileId$pane".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val saved = File(ui.activity.filesDir, "conversations/$id.json")
        ui.waitUntil(60000) {
            (saved.exists() && saved.lastModified() >= started && saved.length() > 0 &&
                !File(saved.path + ".new").exists()) || store.state.value.error.isNotEmpty()
        }
        assertEquals("", store.state.value.error)
        ui.waitForIdle()
        val chat = store.state.value.chats[pane]!!
        val signatures = chat.entries.sumOf { entry ->
            entry.optJSONObject("message")?.optJSONArray("content").objects().count { it.has("thinkingSignature") }
        }
        assertEquals(0, signatures)
        val proof = JSONObject().put("entries", chat.entries.size).put("retainedThinkingSignatures", signatures)
            .put("cacheBytes", saved.length()).put("selectedMatches", store.state.value.selected == pane)
            .put("error", store.state.value.error).put("messagesSent", 0)
        File(ui.activity.filesDir, "large-history-ui-proof.json").writeText(proof.toString(2))
    }
}
