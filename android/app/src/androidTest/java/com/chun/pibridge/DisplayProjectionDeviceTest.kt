package com.chun.pibridge

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.StringReader
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DisplayProjectionDeviceTest {
    private fun message(): JSONObject = JSONObject().put("role", "assistant").put("content", JSONArray()
        .put(JSONObject().put("type", "thinking").put("thinking", "display this thought")
            .put("thinkingSignature", "opaque-not-display-data"))
        .put(JSONObject().put("type", "toolCall").put("id", "tool").put("name", "test")
            .put("arguments", JSONObject().put("thinkingSignature", "user data must survive")
                .put("message", JSONObject().put("content", JSONArray().put(JSONObject()
                    .put("thinkingSignature", "nested user data"))))))
        .put(JSONObject().put("type", "text").put("text", "literal thinkingSignature must survive")))

    private fun checkMessage(m: JSONObject) {
        val content = m.getJSONArray("content")
        assertEquals("display this thought", content.getJSONObject(0).getString("thinking"))
        assertFalse(content.getJSONObject(0).has("thinkingSignature"))
        val args = content.getJSONObject(1).getJSONObject("arguments")
        assertEquals("user data must survive", args.getString("thinkingSignature"))
        assertEquals("nested user data", args.getJSONObject("message").getJSONArray("content")
            .getJSONObject(0).getString("thinkingSignature"))
        assertEquals("literal thinkingSignature must survive", content.getJSONObject(2).getString("text"))
    }

    @Test fun historyRepliesDropOnlyContentPartSignatures() = runBlocking {
        val original = message()
        val packet = JSONObject().put("id", "h").put("result", JSONObject().put("entries", JSONArray()
            .put(JSONObject().put("message", original))))
        val result = JsonPackets(StringReader(packet.toString())).next()!!
        checkMessage(result.getJSONObject("result").getJSONArray("entries").getJSONObject(0).getJSONObject("message"))
        assertTrue(original.getJSONArray("content").getJSONObject(0).has("thinkingSignature"))
    }

    @Test fun streamingSnapshotsAndPartialSnapshotsAreBothProjected() = runBlocking {
        val payload = JSONObject().put("message", message()).put("assistantMessageEvent", JSONObject()
            .put("type", "thinking_delta").put("partial", message()))
        val result = JsonPackets(StringReader(JSONObject().put("payload", payload).toString())).next()!!.getJSONObject("payload")
        checkMessage(result.getJSONObject("message")); checkMessage(result.getJSONObject("assistantMessageEvent").getJSONObject("partial"))
    }

    @Test fun historySyncAndToolResultsKeepAllDisplayData() = runBlocking {
        val payload = JSONObject().put("entries", JSONArray().put(JSONObject().put("message", message())))
            .put("result", JSONObject().put("thinkingSignature", "tool result user data"))
        val result = JsonPackets(StringReader(JSONObject().put("payload", payload).toString())).next()!!.getJSONObject("payload")
        checkMessage(result.getJSONArray("entries").getJSONObject(0).getJSONObject("message"))
        assertEquals("tool result user data", result.getJSONObject("result").getString("thinkingSignature"))
    }

    @Test fun oldAtomicAndRoomSnapshotsProjectBeforeTheyBecomeInMemoryHistories() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "projection-${java.util.UUID.randomUUID()}")
        val db = Room.inMemoryDatabaseBuilder(context, CacheDb::class.java).build()
        try {
            val original = Conversation(entries = listOf(JSONObject().put("message", message())), leaf = "leaf", seq = 4)
            db.cache().put(CacheRow("host", "pane", original.json()))
            val cache = ConversationCache(directory, db.cache())
            val read = cache.read("host", "pane")!!
            checkMessage(read.entries.single().getJSONObject("message"))
            assertEquals("leaf", read.leaf); assertEquals(4L, read.seq)
            cache.write("host", "pane", read)
            checkMessage(cache.read("host", "pane")!!.entries.single().getJSONObject("message"))
            assertTrue(Conversation.from(db.cache().row("host", "pane")!!.json).entries.single()
                .getJSONObject("message").getJSONArray("content").getJSONObject(0).has("thinkingSignature"))
        } finally { db.close(); directory.deleteRecursively() }
    }
}
