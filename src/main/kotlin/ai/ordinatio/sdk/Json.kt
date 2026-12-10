package ai.ordinatio.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** How answers are read: a field the kit does not know is ignored. */
internal val wireJson: Json = Json {
    ignoreUnknownKeys = true
}

/** The JSON bytes of a value with its keys sorted, so the same body always gives the same bytes. */
internal fun canonicalJson(value: JsonElement): String = sortKeys(value).toString()

private fun sortKeys(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.entries.sortedBy { it.key }.associate { it.key to sortKeys(it.value) })
    is JsonArray -> JsonArray(value.map(::sortKeys))
    is JsonPrimitive -> value
}
