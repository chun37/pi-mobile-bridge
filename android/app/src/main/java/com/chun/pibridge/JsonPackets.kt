package com.chun.pibridge

import android.util.JsonReader
import android.util.JsonToken
import java.io.EOFException
import java.io.Reader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Parse adjacent JSON packets without keeping a packet-sized intermediate String.
 * JsonReader's lenient mode is needed for multiple top-level NDJSON values.
 * The SSH peer is authenticated; still keep a bounded per-packet input budget.
 */
internal class JsonPackets(input: Reader, private val maxCharacters: Long = 128L * 1024 * 1024) {
    private val bounded = object : Reader() {
        var consumed = 0L
        override fun read(buffer: CharArray, offset: Int, length: Int): Int {
            val count = input.read(buffer, offset, length)
            if (count > 0) {
                consumed += count
                // JsonReader can look ahead into the next packet with its 1024-char buffer.
                require(consumed <= maxCharacters + 1024) { "frame_too_large" }
            }
            return count
        }
        override fun close() = input.close()
    }
    private val reader = JsonReader(bounded).apply { isLenient = true }

    suspend fun next(): JSONObject? {
        bounded.consumed = 0
        // Android's JsonReader throws on an empty initial stream, but returns
        // END_DOCUMENT after the first complete value. EOF inside a value still fails.
        val token = try { reader.peek() } catch (_: EOFException) { return null }
        if (token == JsonToken.END_DOCUMENT) return null
        require(token == JsonToken.BEGIN_OBJECT) { "invalid_json_packet" }
        return readJsonValue(reader) as JSONObject
    }
}

/** Provider continuation signatures are not display data. Skip them before allocation,
 * but only inside wire-message content parts (never inside tool arguments/results).
 * Both SSH and legacy snapshots pass through this projection; PC sessions are untouched.
 */
internal enum class JsonScope { WIRE, PAYLOAD, ENTRIES, ENTRY, MESSAGE, CONTENT, PART, MESSAGE_EVENT, OTHER }

private fun childScope(scope: JsonScope, key: String): JsonScope = when (scope) {
    JsonScope.WIRE -> when (key) {
        "entries" -> JsonScope.ENTRIES
        "result", "history" -> JsonScope.WIRE
        "payload" -> JsonScope.PAYLOAD
        else -> JsonScope.OTHER
    }
    JsonScope.PAYLOAD -> when (key) {
        "message" -> JsonScope.MESSAGE
        "assistantMessageEvent" -> JsonScope.MESSAGE_EVENT
        "history" -> JsonScope.WIRE
        "entries" -> JsonScope.ENTRIES
        else -> JsonScope.OTHER
    }
    JsonScope.MESSAGE_EVENT -> if (key == "partial") JsonScope.MESSAGE else JsonScope.OTHER
    JsonScope.ENTRY -> if (key == "message") JsonScope.MESSAGE else JsonScope.OTHER
    JsonScope.MESSAGE -> if (key == "content") JsonScope.CONTENT else JsonScope.OTHER
    else -> JsonScope.OTHER
}

/** Large arrays are built one value at a time; provider-only signatures are not retained. */
internal suspend fun readJsonValue(reader: JsonReader, scope: JsonScope = JsonScope.WIRE): Any {
    currentCoroutineContext().ensureActive()
    return when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().also { obj ->
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                if (scope == JsonScope.PART && key == "thinkingSignature") reader.skipValue()
                else obj.put(key, readJsonValue(reader, childScope(scope, key)))
            }
            reader.endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().also { array ->
            reader.beginArray()
            val elementScope = when (scope) {
                JsonScope.ENTRIES -> JsonScope.ENTRY
                JsonScope.CONTENT -> JsonScope.PART
                else -> JsonScope.OTHER
            }
            while (reader.hasNext()) array.put(readJsonValue(reader, elementScope))
            reader.endArray()
        }
        JsonToken.STRING -> reader.nextString()
        JsonToken.NUMBER -> JSONTokener(reader.nextString()).nextValue()
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        else -> error("Invalid JSON token")
    }
}
