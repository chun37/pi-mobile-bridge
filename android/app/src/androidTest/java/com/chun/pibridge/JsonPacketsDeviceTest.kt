package com.chun.pibridge

import android.util.JsonWriter
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.StringReader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JsonPacketsDeviceTest {
    @Test fun repliesEventsAndEscapedNewlinesRemainSeparatePackets() = runBlocking {
        val packets = JsonPackets(StringReader("{\"id\":\"1\",\"result\":{\"text\":\"日本語😀\\nline\"}}\n" +
            "{\"event\":\"session.event\",\"seq\":2}\n{\"id\":\"3\",\"result\":{\"pong\":true}}\n"))
        assertEquals("日本語😀\nline", packets.next()!!.getJSONObject("result").getString("text"))
        assertEquals("session.event", packets.next()!!.getString("event"))
        assertEquals("3", packets.next()!!.getString("id"))
        assertNull(packets.next())
    }

    @Test fun blankLinesEmptyStreamsAndAllJsonScalarTypes() = runBlocking {
        assertNull(JsonPackets(StringReader(" \n\r\n")).next())
        val p = JsonPackets(StringReader("\n{\"a\":[null,true,false,9223372036854775806,1.25,\"\"]}\n")).next()!!
        val a = p.getJSONArray("a")
        assertTrue(a.isNull(0)); assertTrue(a.getBoolean(1)); assertFalse(a.getBoolean(2))
        assertEquals(9223372036854775806L, a.getLong(3)); assertEquals(1.25, a.getDouble(4), 0.0)
        assertEquals("", a.getString(5))
    }

    @Test fun malformedOrNonObjectPacketsAreRejected() = runBlocking {
        for (text in listOf("[]", "true", "{\"text\":\"unterminated")) {
            try { JsonPackets(StringReader(text)).next(); fail("accepted malformed packet") }
            catch (_: Exception) { }
        }
    }

    @Test fun oversizedInputStillHasAnExplicitBound() = runBlocking {
        try {
            JsonPackets(StringReader("{\"text\":\"" + "x".repeat(8192) + "\"}"), 2048).next()
            fail("accepted oversized packet")
        } catch (e: IllegalArgumentException) { assertEquals("frame_too_large", e.message) }
    }

    @Test fun budgetResetsBetweenPacketsInsteadOfLimitingTheConnectionLifetime() = runBlocking {
        val source = (1..100).joinToString("\n") { "{\"id\":\"$it\",\"text\":\"${"x".repeat(1400)}\"}" }
        val packets = JsonPackets(StringReader(source), 2048)
        repeat(100) { assertEquals("${it + 1}", packets.next()!!.getString("id")) }
        assertNull(packets.next())
    }

    @Test fun hugeHistoryAndFollowingReplyParseWithoutAPacketSizedStringCopy() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("large-packet-", ".jsonl", context.cacheDir)
        val text = "日本語😀\"\\\n".repeat(65536)
        try {
            file.outputStream().bufferedWriter().use { output ->
                val writer = JsonWriter(output)
                writer.beginObject().name("id").value("history").name("result").beginObject()
                    .name("entries").beginArray()
                repeat(96) { n -> writer.beginObject().name("entryId").value("entry-$n")
                    .name("text").value(text).endObject() }
                writer.endArray().name("leafId").value("last").name("seq").value(42).endObject().endObject()
                writer.flush()
                output.write("\n{\"id\":\"after\",\"result\":{\"pong\":true}}\n")
            }
            assertTrue(file.length() > 80L * 1024 * 1024)
            file.inputStream().reader().use { input ->
                val packets = JsonPackets(input)
                val history = packets.next()!!
                assertEquals("history", history.getString("id"))
                val result = history.getJSONObject("result")
                val entries = result.getJSONArray("entries")
                assertEquals(96, entries.length())
                repeat(96) { n ->
                    assertEquals("entry-$n", entries.getJSONObject(n).getString("entryId"))
                    assertEquals(text, entries.getJSONObject(n).getString("text"))
                }
                assertEquals("last", result.getString("leafId")); assertEquals(42L, result.getLong("seq"))
                assertEquals("after", packets.next()!!.getString("id")); assertNull(packets.next())
            }
        } finally { file.delete() }
    }
}
