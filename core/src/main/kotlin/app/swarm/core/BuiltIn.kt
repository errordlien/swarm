package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

/**
 * A service with no MCP server Swarm can use, so Swarm brings the tools itself.
 * It's kept, switched off and asked about like any other [ToolServer], and
 * known by its exact address.
 */
internal interface BuiltIn {
    /** Checks it answers, and returns its tools. */
    suspend fun open(access: String?): List<ServerTool>

    suspend fun call(access: String?, tool: String, args: JsonObject): ToolResult
}

internal fun builtIns(http: OkHttpClient): Map<String, BuiltIn> = mapOf(Microsoft365.URL to Microsoft365(http), TerraformRegistry.URL to TerraformRegistry(http))

/** An argument the tool can't do without. */
internal fun JsonObject.need(name: String): String = text(name)?.trim()?.ifEmpty { null } ?: throw ChatException("It needs \"$name\".")
internal fun JsonObject.optional(name: String): String? = text(name)?.trim()?.ifEmpty { null }
internal fun JsonObject.obj(name: String): JsonObject? = get(name) as? JsonObject
internal fun JsonObject.all(name: String): List<JsonObject> = (get(name) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
