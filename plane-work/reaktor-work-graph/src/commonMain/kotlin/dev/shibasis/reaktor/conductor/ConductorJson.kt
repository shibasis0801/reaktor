package dev.shibasis.reaktor.conductor

import kotlinx.serialization.json.Json

/** Forward-compatible on read, compact on write: the convention `GraphDocument` already uses. */
val ConductorJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
}
