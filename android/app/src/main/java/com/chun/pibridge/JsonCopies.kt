package com.chun.pibridge

import org.json.JSONArray
import org.json.JSONObject

/** Reducers replace changed containers and treat nested JSON as immutable.
 * Do not serialize and reparse every accumulated message on each token.
 */
internal fun JSONObject.shallowCopy(): JSONObject = JSONObject().also { copy ->
    keys().forEach { key -> copy.put(key, get(key)) }
}

internal fun JSONArray?.shallowCopy(): JSONArray = JSONArray().also { copy ->
    if (this != null) for (i in 0 until length()) copy.put(get(i))
}
