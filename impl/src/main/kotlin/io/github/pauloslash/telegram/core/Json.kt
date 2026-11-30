package io.github.pauloslash.telegram.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

class TdError(val code: Int, message: String) : Exception(message)

/** A TDLib request: `td("getChat", "chat_id" to 1L)`. */
fun td(type: String, vararg fields: Pair<String, Any?>): JsonObject =
    JsonObject(mapOf("@type" to JsonPrimitive(type)) + fields.associate { (k, v) -> k to toJson(v) })

private fun toJson(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is String -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is List<*> -> JsonArray(v.map { toJson(it) })
    else -> JsonPrimitive(v.toString())
}

// Reading TDLib objects (int64 fields come as strings, int53 as numbers)
val JsonObject.type: String get() = str("@type")
fun JsonObject.str(k: String): String = (this[k] as? JsonPrimitive)?.contentOrNull ?: ""
fun JsonObject.long(k: String): Long = (this[k] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
fun JsonObject.int(k: String): Int = long(k).toInt()
fun JsonObject.bool(k: String): Boolean = (this[k] as? JsonPrimitive)?.contentOrNull == "true"
fun JsonObject.obj(k: String): JsonObject? = this[k] as? JsonObject
fun JsonObject.arr(k: String): List<JsonObject> = (this[k] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

/** Portuguese or English, by the device language. */
fun t(pt: String, en: String): String = if (Locale.getDefault().language == "pt") pt else en
