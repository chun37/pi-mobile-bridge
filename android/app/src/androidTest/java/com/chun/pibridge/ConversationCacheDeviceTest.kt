package com.chun.pibridge

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic history only. Never reads user profiles, keys or conversation contents. */
@RunWith(AndroidJUnit4::class)
class ConversationCacheDeviceTest {
    private fun fixture(block: suspend (ConversationCache, CacheDao, File) -> Unit) = runBlocking {
        withContext(Dispatchers.IO) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val directory = File(context.cacheDir, "conversation-test-${java.util.UUID.randomUUID()}")
            val db = Room.inMemoryDatabaseBuilder(context, CacheDb::class.java).build()
            try { block(ConversationCache(directory, db.cache()), db.cache(), directory) }
            finally { db.close(); directory.deleteRecursively() }
        }
    }
    private fun chat(text: String) = Conversation(
        entries = listOf(JSONObject().put("entryId", "entry").put("message", JSONObject()
            .put("role", "toolResult").put("content", text)
            .put("values", JSONArray().put(JSONObject.NULL).put(true).put(9223372036854775806L)
                .put(1.25).put(JSONObject().put("nested", "value"))))),
        leaf = "leaf", seq = 42, sessionId = "session", instanceId = "instance")

    private fun same(expected: Conversation, actual: Conversation?) {
        assertNotNull(actual)
        assertEquals(expected.json(), actual!!.json())
    }

    @Test fun stringsNumbersNullsAndIdentityRoundTripWithoutTruncation() = fixture { cache, _, _ ->
        val original = chat("日本語😀\n\t\r\b\u0000\"\\/".repeat(2000))
        cache.write("host", "key", original)
        same(original, cache.read("host", "key"))
    }

    @Test fun oldRoomRowsMigrateInUtf8ByteChunksAndRemainOfflineReadable() = fixture { cache, dao, _ ->
        val original = chat("日本語😀\"\\\n".repeat(160000))
        dao.put(CacheRow("host", "key", original.json()))
        same(original, cache.read("host", "key"))
        // The atomic file now takes precedence, even if the legacy row is stale.
        dao.put(CacheRow("host", "key", "not JSON"))
        same(original, cache.read("host", "key"))
    }

    @Test fun missingAndEmptyHistoriesAreDistinct() = fixture { cache, _, _ ->
        assertNull(cache.read("host", "missing"))
        cache.write("host", "empty", Conversation())
        same(Conversation(), cache.read("host", "empty"))
    }

    @Test fun profilesAndPaneNamesCannotCollideOrEscapeTheCacheDirectory() = fixture { cache, _, dir ->
        cache.write("ab", "c", chat("first"))
        cache.write("a", "bc", chat("second"))
        cache.write("../", "../../x", chat("third"))
        same(chat("first"), cache.read("ab", "c"))
        same(chat("second"), cache.read("a", "bc"))
        same(chat("third"), cache.read("../", "../../x"))
        assertEquals(3, dir.listFiles()!!.size)
    }

    @Test fun interruptedAtomicWriteRestoresThePreviousSnapshot() = fixture { cache, _, dir ->
        cache.write("host", "key", chat("saved"))
        val atomic = android.util.AtomicFile(dir.listFiles()!!.single())
        val stream = atomic.startWrite()
        stream.write("{broken".toByteArray()); stream.close()
        same(chat("saved"), cache.read("host", "key"))
    }

    @Test fun cancellationKeepsThePreviousSnapshotAndReleasesTheWriter() = fixture { cache, _, _ ->
        cache.write("host", "key", chat("saved"))
        coroutineScope {
            val job = launch(start = CoroutineStart.LAZY) { cache.write("host", "key", chat("lost")) }
            job.cancel(); job.join()
        }
        same(chat("saved"), cache.read("host", "key"))
        cache.write("host", "key", chat("next"))
        same(chat("next"), cache.read("host", "key"))
    }

    @Test fun cancellingAnInFlightWriteDoesNotReplaceTheSavedSnapshot() = fixture { cache, _, dir ->
        cache.write("host", "key", chat("saved"))
        val text = "cancelled write\n".repeat(65536)
        val large = Conversation(entries = (1..256).map {
            JSONObject().put("entryId", "$it").put("text", text)
        })
        coroutineScope {
            val job = launch(Dispatchers.Default) { cache.write("host", "key", large) }
            withTimeout(10000) {
                while (dir.listFiles()!!.none { it.name.endsWith(".new") && it.length() > 8192 }) delay(1)
            }
            job.cancelAndJoin()
        }
        same(chat("saved"), cache.read("host", "key"))
        cache.write("host", "key", chat("next"))
        same(chat("next"), cache.read("host", "key"))
    }

    @Test fun concurrentSnapshotsLeaveOneCompleteReadableFile() = fixture { cache, _, _ ->
        coroutineScope {
            (1..8).map { n -> async { cache.write("host", "key", chat("snapshot-$n".repeat(10000))) } }.awaitAll()
        }
        val restored = cache.read("host", "key")!!
        val text = restored.entries.single().getJSONObject("message").getString("content")
        assertTrue((1..8).any { text == "snapshot-$it".repeat(10000) })
    }

    @Test fun hugeEscapedHistorySavesAndRestoresOnTheNormal256MiBHeap() = fixture { cache, _, dir ->
        // About 100 MiB on disk. The old stringify needs both a giant growing char array
        // and its final String. Only one entry's String is needed by the new writer.
        val text = "日本語😀\"\\\n".repeat(65536)
        val original = Conversation(entries = (0 until 96).map { n ->
            JSONObject().put("entryId", "long-$n").put("message", JSONObject()
                .put("role", "toolResult").put("content", text))
        }, leaf = "last", seq = 999)
        cache.write("host", "key", original)
        val bytes = dir.listFiles()!!.single().length()
        assertTrue("stress file is only $bytes bytes", bytes > 80L * 1024 * 1024)
        val restored = cache.read("host", "key")!!
        assertEquals(96, restored.entries.size)
        restored.entries.forEachIndexed { n, entry ->
            assertEquals("long-$n", entry.getString("entryId"))
            assertEquals(text, entry.getJSONObject("message").getString("content"))
        }
        assertEquals("last", restored.leaf); assertEquals(999L, restored.seq)
        println("STREAM_CACHE_STRESS bytes=$bytes entries=96 maxHeap=${Runtime.getRuntime().maxMemory()}")
    }
}
