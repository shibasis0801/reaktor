package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.graph.core.GraphShape
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("reaktor.analytics.EventBatch")
data class EventBatch(
    val events: List<AnalyticsEvent> = emptyList(),
    val graphDefinition: GraphShape? = null,
    val anonymous: AnonymousAnalyticsBatch? = null,
)

@Serializable
@SerialName("reaktor.analytics.AnonymousAnalyticsEvent")
data class AnonymousAnalyticsEvent(
    val id: String,
    val name: String,
    val ts: Long,
    val sessionId: String,
    val screen: String? = null,
    val appVersion: String? = null,
    val platform: String? = null,
    val props: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
)

@Serializable
@SerialName("reaktor.analytics.AnonymousAnalyticsBatch")
data class AnonymousAnalyticsBatch(
    val anonymousId: String,
    val firstOpenMillis: Long,
    val events: List<AnonymousAnalyticsEvent>,
)

@Serializable
@SerialName("reaktor.analytics.AnonymousAnalyticsLink")
data class AnonymousAnalyticsLink(val anonymousId: String, val id: String)

@Serializable
@SerialName("reaktor.analytics.EventsAccepted")
data class EventsAccepted(val accepted: Int = 0, val retryDeduplicationBlocks: Int = 0, val graphDefinitionDigest: String? = null)
