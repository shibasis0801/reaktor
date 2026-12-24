package dev.shibasis.reaktor.mcp

import dev.shibasis.reaktor.service.contract.OperationMetadata
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

fun suspendingMcpTool(
    name: String,
    description: String,
    inputSchema: JsonObject,
    readOnly: Boolean,
    idempotent: Boolean,
    destructive: Boolean = false,
    openWorld: Boolean = false,
    raw: Boolean = false,
    effect: String? = null,
    metadata: OperationMetadata? = null,
    title: String? = null,
    outputSchema: JsonObject? = null,
    isMutatingCall: ((JsonObject) -> Boolean)? = null,
    execute: suspend (JsonObject) -> JsonElement,
): McpTool = McpTool(
    name = name,
    description = description,
    inputSchema = inputSchema,
    readOnly = readOnly,
    idempotent = idempotent,
    destructive = destructive,
    openWorld = openWorld,
    raw = raw,
    effect = effect,
    title = title,
    outputSchema = outputSchema,
    executeSuspending = execute,
    metadata = metadata,
    isMutatingCall = isMutatingCall,
) { arguments -> runBlocking { execute(arguments) } }

fun suspendingMcpToolWithMeta(
    name: String,
    description: String,
    inputSchema: JsonObject,
    readOnly: Boolean,
    idempotent: Boolean,
    destructive: Boolean = false,
    openWorld: Boolean = false,
    raw: Boolean = false,
    effect: String? = null,
    metadata: OperationMetadata? = null,
    title: String? = null,
    outputSchema: JsonObject? = null,
    isMutatingCall: ((JsonObject) -> Boolean)? = null,
    execute: suspend (JsonObject, JsonObject) -> JsonElement,
): McpTool = McpTool(
    name = name,
    description = description,
    inputSchema = inputSchema,
    readOnly = readOnly,
    idempotent = idempotent,
    destructive = destructive,
    openWorld = openWorld,
    raw = raw,
    effect = effect,
    executeWithMeta = { arguments, meta -> runBlocking { execute(arguments, meta) } },
    title = title,
    outputSchema = outputSchema,
    metadata = metadata,
    isMutatingCall = isMutatingCall,
    executeWithMetaSuspending = execute,
) { arguments -> runBlocking { execute(arguments, JsonObject(emptyMap())) } }
