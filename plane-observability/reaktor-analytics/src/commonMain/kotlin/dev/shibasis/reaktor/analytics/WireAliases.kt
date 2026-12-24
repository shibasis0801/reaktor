package dev.shibasis.reaktor.analytics

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object WireAliases {
    const val CANONICAL_PREFIX: String = "reaktor.analytics."

    private val legacyTypeRegex = Regex(
        "^[a-z0-9._-]+\\.analytics\\.(AnalyticsResponse\\.Accepted|[A-Za-z0-9_]+)$",
    )

    private val knownSimpleNames: Set<String> = setOf(
        "AnalyticsEvent",
        "AnonymousEventIdentity",
        "AnonymousInstallIdentity",
        "AnalyticsQueueSnapshot",
        "EventBatch",
        "AnonymousAnalyticsEvent",
        "AnonymousAnalyticsBatch",
        "AnonymousAnalyticsLink",
        "EventsAccepted",
        "StoredSession",
        "TelemetryOverheadSample",
        "TelemetryOverheadReport",
    )

    private val wireJson = Json { ignoreUnknownKeys = true }

    fun canonicalTypeName(wireName: String): String {
        val trimmed = wireName.trim()
        if (trimmed.startsWith(CANONICAL_PREFIX)) return trimmed
        val match = legacyTypeRegex.matchEntire(trimmed) ?: return trimmed
        val suffix = match.groupValues[1]
        val canonicalSuffix = if (suffix == "AnalyticsResponse.Accepted") "EventsAccepted" else suffix
        return if (canonicalSuffix in knownSimpleNames) CANONICAL_PREFIX + canonicalSuffix else trimmed
    }

    fun normalizeElement(element: JsonElement, discriminator: String = "type"): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            element.entries.associate { (key, value) ->
                if (key == discriminator && value is JsonPrimitive && value.isString) {
                    key to JsonPrimitive(canonicalTypeName(value.content))
                } else {
                    key to normalizeElement(value, discriminator)
                }
            },
        )

        is JsonArray -> JsonArray(element.map { item -> normalizeElement(item, discriminator) })

        is JsonPrimitive -> element
    }

    fun <T> decodeWithAliases(
        deserializer: DeserializationStrategy<T>,
        payload: String,
        codec: Json = wireJson,
    ): T {
        val parsed = codec.parseToJsonElement(payload)
        val normalized = normalizeElement(parsed, codec.configuration.classDiscriminator)
        return codec.decodeFromJsonElement(deserializer, normalized)
    }
}
