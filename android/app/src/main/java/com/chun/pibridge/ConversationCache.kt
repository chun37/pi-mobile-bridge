package com.chun.pibridge

import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Stream display snapshots to private atomic files, never a conversation-sized JSON string.
 * One IO writer at a time also bounds overlapping, cancelled debounce jobs.
 * Legacy Room rows are copied in byte chunks before parsing, not materialized as a String.
 */
internal class ConversationCache(private val directory: File, private val legacy: CacheDao) {
    private val gate = Mutex()

    private fun file(host: String, key: String): AtomicFile {
        check(directory.isDirectory || directory.mkdirs()) { "会話キャッシュを作成できません" }
        val id = MessageDigest.getInstance("SHA-256")
            .digest("${host.length}:$host$key".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(File(directory, "$id.json"))
    }

    suspend fun read(host: String, key: String): Conversation? = gate.withLock {
        val target = file(host, key)
        if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) {
            val length = legacy.jsonLength(host, key) ?: return@withLock null
            val stream = target.startWrite()
            try {
                var offset = 1
                while (offset <= length) {
                    currentCoroutineContext().ensureActive()
                    stream.write(legacy.jsonChunk(host, key, offset, 262144)
                        ?: error("Missing cache chunk"))
                    offset += 262144
                }
                currentCoroutineContext().ensureActive()
                target.finishWrite(stream)
            } catch (e: Throwable) {
                target.failWrite(stream)
                throw e
            }
        }
        JsonReader(InputStreamReader(target.openRead(), Charsets.UTF_8).buffered()).use { reader ->
            val p = readJsonValue(reader) as? JSONObject ?: error("Invalid conversation cache")
            check(reader.peek() == JsonToken.END_DOCUMENT)
            Conversation(p.optJSONArray("entries").objects(), p.optString("leaf"), p.optLong("seq"),
                sessionId = p.optString("sessionId"), instanceId = p.optString("instanceId"))
        }
    }

    suspend fun write(host: String, key: String, chat: Conversation) = gate.withLock {
        currentCoroutineContext().ensureActive()
        val target = file(host, key)
        val stream = target.startWrite()
        try {
            val writer = JsonWriter(OutputStreamWriter(stream, Charsets.UTF_8).buffered())
            writer.beginObject().name("entries").beginArray()
            for (entry in chat.entries) writeValue(writer, entry)
            writer.endArray().name("leaf").value(chat.leaf).name("seq").value(chat.seq)
                .name("sessionId").value(chat.sessionId).name("instanceId").value(chat.instanceId)
                .endObject()
            writer.flush()
            currentCoroutineContext().ensureActive()
            target.finishWrite(stream)
        } catch (e: Throwable) {
            target.failWrite(stream)
            throw e
        }
    }

    private suspend fun writeValue(writer: JsonWriter, value: Any?) {
        currentCoroutineContext().ensureActive()
        when (value) {
            null, JSONObject.NULL -> writer.nullValue()
            is JSONObject -> {
                writer.beginObject()
                value.keys().forEach { name -> writer.name(name); writeValue(writer, value.get(name)) }
                writer.endObject()
            }
            is JSONArray -> {
                writer.beginArray()
                for (i in 0 until value.length()) writeValue(writer, value.get(i))
                writer.endArray()
            }
            is Boolean -> writer.value(value)
            is Number -> writer.value(value)
            else -> writer.value(value.toString())
        }
    }

}
