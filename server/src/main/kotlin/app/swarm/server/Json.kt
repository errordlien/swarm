package app.swarm.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

internal val json = Json { ignoreUnknownKeys = true }

internal fun parseObject(text: String): JsonObject? = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
internal fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
internal fun JsonObject.number(name: String): Long? = (get(name) as? JsonPrimitive)?.longOrNull
internal fun JsonObject.flag(name: String): Boolean? = (get(name) as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.child(name: String): JsonObject? = get(name) as? JsonObject
internal fun JsonObject.list(name: String): JsonArray? = get(name) as? JsonArray
