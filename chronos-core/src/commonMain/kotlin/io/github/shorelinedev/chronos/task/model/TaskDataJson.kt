package io.github.shorelinedev.chronos.task.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Serializes [TaskData] key-value pairs into a standardized JSON string representation.
 *
 * Supported values: [String], [Number], [Boolean], and flat lists/arrays of those primitive types.
 * Complex unsupported types serialize to null.
 */
internal fun TaskData.toJson(): String {
    val jsonMap = values.mapValues { (_, value) -> value.toJsonElement() }
    return Json.encodeToString(serializer = JsonObject.serializer(), value = JsonObject(content = jsonMap))
}

private fun Any?.toJsonElement(): JsonElement = when (this) {
    is String -> JsonPrimitive(value = this)
    is Number -> JsonPrimitive(value = this)
    is Boolean -> JsonPrimitive(value = this)
    is List<*> -> JsonArray(content = map { it.toJsonPrimitiveOrNull() })
    is Array<*> -> JsonArray(content = map { it.toJsonPrimitiveOrNull() })
    is IntArray -> JsonArray(content = map { JsonPrimitive(value = it) })
    is LongArray -> JsonArray(content = map { JsonPrimitive(value = it) })
    is DoubleArray -> JsonArray(content = map { JsonPrimitive(value = it) })
    is FloatArray -> JsonArray(content = map { JsonPrimitive(value = it) })
    is BooleanArray -> JsonArray(content = map { JsonPrimitive(value = it) })
    else -> JsonNull
}

private fun Any?.toJsonPrimitiveOrNull(): JsonElement = when (this) {
    is String -> JsonPrimitive(value = this)
    is Number -> JsonPrimitive(value = this)
    is Boolean -> JsonPrimitive(value = this)
    else -> JsonNull
}

/**
 * Deserializes a JSON string back into a [TaskData] instance.
 *
 * Silently ignores malformed or unsupported nested object structures to prevent deserialization crashes.
 */
internal fun TaskData.Companion.fromJson(json: String): TaskData {
    if (json.isBlank()) return TaskData()

    return try {
        val jsonObject = Json.decodeFromString(deserializer = JsonObject.serializer(), string = json)
        val map = buildMap {
            jsonObject.forEach { (key, jsonElement) ->
                when (jsonElement) {
                    is JsonPrimitive -> {
                        if (jsonElement !is JsonNull) {
                            put(key, jsonElement.toTaskDataScalar())
                        }
                    }

                    is JsonArray -> {
                        if (jsonElement.all { it is JsonPrimitive && it !is JsonNull }) {
                            put(
                                key,
                                jsonElement.map { (it as JsonPrimitive).toTaskDataScalar() },
                            )
                        }
                    }

                    else -> Unit
                }
            }
        }

        TaskData(values = map)
    } catch (e: Exception) {
        TaskData()
    }
}

private fun JsonPrimitive.toTaskDataScalar(): Any =
    if (isString) {
        content
    } else {
        booleanOrNull
            ?: longOrNull
            ?: doubleOrNull
            ?: content
    }
