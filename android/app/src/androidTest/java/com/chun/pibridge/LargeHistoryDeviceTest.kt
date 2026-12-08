package com.chun.pibridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in read-only: hello/list/open/ping/close only. No send, abort, reload or pane actions. */
@RunWith(AndroidJUnit4::class)
class LargeHistoryDeviceTest {
    @Test fun existingLargeHistoryTraversesSshRelayAndAndroidWithoutTruncation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("readOnlyExisting") == "true")
        val profileId = args.getString("profileId") ?: error("Pass profileId")
        val pane = args.getString("pane") ?: error("Pass pane")
        val expectedSession = args.getString("sessionId") ?: error("Pass sessionId")
        val profile = Profiles(context).all().first { it.id == profileId }
        val client = BridgeClient()
        var reader: Job? = null
        try {
            client.connect(profile, Identity(context).privatePem())
            val channel = BridgeClient::class.java.getDeclaredField("channel").apply { isAccessible = true }
                .get(client) as net.schmizz.sshj.connection.channel.direct.Session.Command
            val source = channel.inputStream
            val receivedBytes = java.util.concurrent.atomic.AtomicLong()
            val counted = object : java.io.InputStream() {
                override fun read(): Int = source.read().also { if (it >= 0) receivedBytes.incrementAndGet() }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    source.read(buffer, offset, length).also { if (it > 0) receivedBytes.addAndGet(it.toLong()) }
            }
            reader = launch(Dispatchers.IO) { runCatching { client.readPackets(counted) } }
            client.request("hello", JSONObject().put("protocol", 1))
            val sessions = client.request("sessions.list").getJSONArray("sessions").objects()
            assertEquals(expectedSession, sessions.first { it.optString("sessionKey") == pane }.getString("sessionId"))
            val beforeHistory = receivedBytes.get()
            val history = client.request("session.open", JSONObject().put("sessionKey", pane), timeoutMs = 60000)
            val wireBytes = receivedBytes.get() - beforeHistory
            assertEquals(expectedSession, history.getJSONObject("info").getString("sessionId"))
            val entries = history.getJSONArray("entries")
            assertTrue(entries.length() > 0)
            assertTrue(history.getString("leafId").isNotBlank())
            val digest = MessageDigest.getInstance("SHA-256")
            var textBytes = 0L
            fun strings(value: Any?) {
                when (value) {
                    is JSONObject -> value.keys().asSequence().toList().sorted().forEach { key -> strings(value.get(key)) }
                    is JSONArray -> (0 until value.length()).forEach { strings(value.get(it)) }
                    is String -> {
                        val bytes = value.toByteArray(Charsets.UTF_8)
                        textBytes += bytes.size
                        digest.update("${bytes.size}:".toByteArray(Charsets.UTF_8)); digest.update(bytes)
                    }
                }
            }
            strings(entries)
            // The wire still exceeds 24 MiB, but Android deliberately does not retain
            // provider-only signatures. Measure transport size before this projection.
            assertTrue("Expected wire history over 24 MiB: $wireBytes", wireBytes > 24L * 1024 * 1024)
            assertTrue(textBytes > 0)
            val signatureCount = entries.objects().sumOf { entry ->
                entry.optJSONObject("message")?.optJSONArray("content").objects().count { it.has("thinkingSignature") }
            }
            assertEquals(0, signatureCount)
            assertTrue(client.request("ping").getBoolean("pong"))
            assertTrue(client.request("session.close", JSONObject().put("sessionKey", pane)).getBoolean("closed"))
            assertEquals(profile, Profiles(context).all().first { it.id == profileId })
            val proof = JSONObject().put("entries", entries.length()).put("textBytes", textBytes)
                .put("wireBytes", wireBytes).put("retainedThinkingSignatures", signatureCount)
                .put("seq", history.getLong("seq")).put("leafId", history.getString("leafId"))
                .put("stringSha256", digest.digest().joinToString("") { "%02x".format(it) })
                .put("maxHeap", Runtime.getRuntime().maxMemory()).put("messagesSent", 0)
            File(context.filesDir, "large-history-proof.json").writeText(proof.toString(2))
        } finally {
            client.close(); reader?.cancelAndJoin()
        }
    }
}
