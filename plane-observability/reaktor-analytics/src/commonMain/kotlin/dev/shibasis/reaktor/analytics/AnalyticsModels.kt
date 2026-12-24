package dev.shibasis.reaktor.analytics

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.js.JsExport
import kotlin.uuid.Uuid
import dev.shibasis.reaktor.service.ServiceSpan

@JsExport
@Serializable
@SerialName("reaktor.analytics.AnalyticsEvent")
data class AnalyticsEvent(
    val name: String,
    val ts: Long,
    val sessionId: String,
    val screen: String? = null,
    val appVersion: String? = null,
    val platform: String? = null,
    val geoCell: String? = null,
    val props: Map<String, JsonElement> = emptyMap(),
    val id: String = Uuid.random().toString(),
    val userId: String? = null,
    val environment: String = "",
    val span: ServiceSpan? = null,
    val anonymous: AnonymousEventIdentity? = null,
)

@Serializable
@SerialName("reaktor.analytics.AnonymousEventIdentity")
data class AnonymousEventIdentity(val id: String, val firstOpenMillis: Long, val firstOpenEventId: String)


@Serializable
@SerialName("reaktor.analytics.AnonymousInstallIdentity")
data class AnonymousInstallIdentity(
    val id: String,
    val firstOpenMillis: Long,
    val firstOpenEventId: String,
    val linkEventId: String,
    val firstOpenAccepted: Boolean = false,
    val linkedPerson: String? = null,
) {
    fun valid(now: Long): Boolean = firstOpenMillis in 1..now &&
        listOf(id, firstOpenEventId, linkEventId).all(::validAnonymousInstallId)

    fun firstOpenDeliverable(now: Long): Boolean = !firstOpenAccepted && firstOpenMillis >= now - AnonymousDeliveryWindowMillis

    fun pendingLink(person: String): AnonymousAnalyticsLink? {
        require(person.isNotBlank() && (linkedPerson == null || linkedPerson == person))
        return if (linkedPerson == null) AnonymousAnalyticsLink(id, linkEventId) else null
    }

    companion object {
        fun create(now: Long) = AnonymousInstallIdentity(Uuid.random().toString(), now,
            Uuid.random().toString(), Uuid.random().toString())
    }
}

