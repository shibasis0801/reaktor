package dev.shibasis.reaktor.analytics

import kotlinx.serialization.json.JsonElement

class AnalyticsApp(
    val name: String,
    val contracts: Set<String>,
    val properties: Set<String>,
    val preAuthEvents: Set<String>,
    val anonymousProperties: Set<String>,
    val propertyClasses: Map<String, DataClass> = emptyMap(),
) {
    init {
        val piiAnonymous = anonymousProperties.filter { property -> dataClassOf(property).isPii }
        require(piiAnonymous.isEmpty()) {
            "Anonymous analytics properties cannot carry PII DataClass: $piiAnonymous"
        }
    }

    fun declares(property: String): Boolean =
        property in properties || property in anonymousProperties || property in propertyClasses

    /** A declared property's class; a property the app never declared is [DataClass.Unclassified]. */
    fun dataClassOf(property: String): DataClass =
        propertyClasses[property] ?: if (declares(property)) DataClass.Internal else DataClass.Unclassified

    /** Keeps only declared, agent-readable properties: personal, sensitive and unknown keys never leave. */
    fun scrubForAgent(props: Map<String, JsonElement>): Map<String, JsonElement> =
        props.filterKeys { key -> dataClassOf(key).agentReadable }

    /**
     * An event an agent may read: no person, install, session, location or span identity, and only the properties
     * [scrubForAgent] keeps.
     */
    fun scrubEventForAgent(event: AnalyticsEvent): AnalyticsEvent =
        event.copy(
            props = scrubForAgent(event.props),
            userId = null,
            anonymous = null,
            sessionId = "",
            geoCell = null,
            span = null,
        )

    /** An event for the warehouse: the person and the install are pseudonymous and unknown properties are gone. */
    fun pseudonymizeForWarehouse(
        event: AnalyticsEvent,
        pseudonymizer: RotatingKeyPseudonymizer,
    ): AnalyticsEvent =
        event.copy(
            userId = pseudonymizer.pseudonymizeOrNull(event.userId),
            anonymous = event.anonymous?.let { identity -> pseudonymizer.pseudonymize(identity) },
            props = scrubForAgent(event.props),
        )
}

interface AnalyticsAccount {
    val id: String
    suspend fun headers(): Map<String, String>
}

object AnalyticsEvents {
    const val FIRST_OPEN = "first_open"
    const val IDENTITY_LINK = "identity_link"
    const val CLIENT_SERVICE_SPAN = "client_service_span"
    const val SIGNED_OUT = "signed_out"
    const val ACCOUNT_DELETED = "account_deleted"
    const val SCREEN_VIEW = "screen_view"
}

object AnalyticsKeys {
    const val SCREEN = "screen"
}
