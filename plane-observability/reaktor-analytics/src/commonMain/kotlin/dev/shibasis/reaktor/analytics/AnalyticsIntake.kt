package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.service.ServiceExecutionPhase
import dev.shibasis.reaktor.graph.core.definitionArtifact
import dev.shibasis.reaktor.service.ServiceSpan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import dev.shibasis.reaktor.graph.core.GraphShape

private val OwnerRegex = Regex("[A-Za-z0-9_-]{1,64}")
private val TraceIdRegex = Regex("[0-9a-f]{32}")
private val SpanIdRegex = Regex("[0-9a-f]{16}")
private val IslandRegex = Regex("[A-Za-z0-9_.:-]{1,96}")
private val ContractOrBuildRegex = Regex("[A-Za-z0-9_.:-]{1,128}")
private val OperationRegex = Regex("[A-Za-z0-9_./{}:-]{1,128}")
private val GraphIdentityRegex = Regex("[A-Za-z0-9_.:/-]+")
private val GraphDigestRegex = Regex("[0-9a-f]{64}")
private val InstallationRegex = Regex("[A-Za-z0-9_-]{1,96}")

fun AnalyticsApp.validatedEvents(events: List<AnalyticsEvent>, environment: String, owner: String, now: Long): List<AnalyticsEvent> {
    require(environment == "dev" || environment == "prod")
    require(owner.matches(OwnerRegex))
    require(events.size <= 50 && events.map { it.id }.distinct().size == events.size)
    require(events.none { it.name == AnalyticsEvents.IDENTITY_LINK || it.props.keys.any { key -> key in setOf(AnonymousIdProperty, FirstOpenProperty, ReceivedAtProperty, "_link_principal") } })
    require(events.all { event -> event.environment == environment && event.userId == owner || event.environment.isEmpty() && event.userId == null && event.span == null })
    return events.filter { event -> runCatching { requireValid(event, environment, now) }.isSuccess }
        .map { event -> event.scrubbed(now, properties).copy(environment = environment, userId = owner) }
}

fun EventBatch.validatedGraphDefinition(authenticated: Boolean): GraphShape? = graphDefinition?.let { shape ->
    require(authenticated) { "Graph definitions require an account" }
    require(shape.nodes.size <= 2_000 && shape.scopes.size <= 256 && shape.wires.size <= 10_000 && shape.routes.size <= 10_000)
    require(json.encodeToString(GraphShape.serializer(), shape).encodeToByteArray().size <= 524_288)
    val canonical = shape.definitionArtifact()
    require(canonical == shape) { "Only canonical definitions may be uploaded" }
    require(events.any { it.span?.graphDigest == canonical.definitionDigest }) { "Definition must belong to this span batch" }
    canonical
}

fun AnalyticsApp.validatedPreSignInEvents(events: List<AnalyticsEvent>, environment: String, now: Long): List<AnalyticsEvent> {
    require(environment == "dev" || environment == "prod")
    require(events.size <= 50 && events.map { it.id }.distinct().size == events.size)
    return events.filter { event ->
        event.environment == environment && event.userId == null && event.span == null && event.name in preAuthEvents &&
            runCatching { requireValid(event, environment, now) }.isSuccess
    }.map { event -> event.scrubbed(now, properties) }
}

private fun AnalyticsEvent.scrubbed(now: Long, properties: Set<String>): AnalyticsEvent = copy(ts = if (span == null) minOf(ts, now) else ts, props = props.filter { (key, value) ->
    key in properties && value is JsonPrimitive &&
        (if (value.isString) value.content.boundedIdentity() != null else value.booleanOrNull != null || value.doubleOrNull?.isFinite() == true)
}.entries.take(24).associate { it.toPair() })

private fun AnalyticsApp.requireValid(event: AnalyticsEvent, environment: String, now: Long) {
    require(event.id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
    require(event.name.matches(Regex("[a-z][a-z0-9_]{0,63}")))
    require(event.sessionId.matches(Regex("[A-Za-z0-9_:-]{1,96}")))
    require(event.ts >= now - 86_400_000 && (event.span == null || event.ts <= now + 60_000))
    require(listOfNotNull(event.screen, event.platform, event.geoCell).all { it.isEmpty() || it.boundedIdentity() != null })
    require(event.appVersion == null || event.appVersion.matches(Regex("[A-Za-z0-9_.:() -]{1,96}")))
    require(event.props.size <= 64 && json.encodeToString(AnalyticsEvent.serializer(), event).encodeToByteArray().size <= 2048)
    if (event.span != null) require(event.name == AnalyticsEvents.CLIENT_SERVICE_SPAN && event.ts == event.span.startedMillis && acceptsClientSpan(event.span, environment, event.sessionId))
    else require(event.name != AnalyticsEvents.CLIENT_SERVICE_SPAN)
}

fun AnalyticsApp.acceptsClientSpan(span: ServiceSpan, environment: String, session: String): Boolean =
    span.decisions.size <= 16 && span.decisions.all { (key, value) -> key.matches(Regex("[A-Za-z0-9_.:-]{1,64}")) && value.length <= 256 } &&
        span.phase == ServiceExecutionPhase.CLIENT && span.environment == environment && span.applicationSession == session &&
        session.matches(InstallationRegex) &&
        span.traceId.matches(TraceIdRegex) && span.traceId.any { it != '0' } &&
        span.spanId.matches(SpanIdRegex) && span.spanId.any { it != '0' } &&
        (span.parentId.isEmpty() || span.parentId.matches(SpanIdRegex) && span.parentId.any { it != '0' }) &&
        span.island.matches(IslandRegex) && span.contract.matches(ContractOrBuildRegex) &&
        span.operation.matches(OperationRegex) &&
        span.build.matches(ContractOrBuildRegex) && span.node.length <= 128 && span.graphDigest.length <= 128 &&
        (span.node.isEmpty() || span.node.matches(GraphIdentityRegex)) &&
        (span.graphDigest.isEmpty() || span.graphDigest.matches(GraphDigestRegex)) &&
        (span.application.isEmpty() || span.application == name) &&
        (span.installation.isEmpty() || span.installation.matches(InstallationRegex)) &&
        span.platform in setOf("", "android", "ios", "web", "jvm", "unknown") &&
        listOf(span.port, span.edge, span.activation).all { it.length <= 128 && (it.isEmpty() || it.matches(GraphIdentityRegex)) } &&
        span.startedMillis > 0 && span.durationMillis.isFinite() && span.durationMillis >= 0 && span.status in 100..599

const val AnonymousBodyLimit = 65_536
const val AnonymousDeliveryWindowMillis = 86_400_000L
internal const val AnonymousRetentionMillis = 30L * 24 * 60 * 60 * 1000
const val AnonymousIdProperty = "_anonymous_id"
internal const val FirstOpenProperty = "_first_open_ms"
const val ReceivedAtProperty = "_received_ms"
private val installUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private val anonymousJson = Json { ignoreUnknownKeys = false; isLenient = false; coerceInputValues = false }

fun validAnonymousInstallId(value: String): Boolean = installUuid.matches(value)

fun AnalyticsApp.decodeAnonymousBatch(payload: String, environment: String, now: Long): AnonymousAnalyticsBatch {
    require(payload.encodeToByteArray().size <= AnonymousBodyLimit)
    return anonymousJson.decodeFromString<AnonymousAnalyticsBatch>(payload).also { validatedAnonymousEvents(it, environment, now) }
}

fun AnalyticsApp.validatedAnonymousEvents(batch: AnonymousAnalyticsBatch, environment: String, now: Long): List<AnalyticsEvent> {
    require(environment == "dev" || environment == "prod")
    require(validAnonymousInstallId(batch.anonymousId))
    require(batch.firstOpenMillis in 1..now)
    require(batch.events.size in 1..50 && batch.events.map { it.id }.distinct().size == batch.events.size)
    require(anonymousJson.encodeToString(AnonymousAnalyticsBatch.serializer(), batch).encodeToByteArray().size <= AnonymousBodyLimit)
    return batch.events.map { input ->
        require(input.name in preAuthEvents)
        require(input.ts in maxOf(batch.firstOpenMillis, now - AnonymousDeliveryWindowMillis)..now)
        require(input.name != AnalyticsEvents.FIRST_OPEN || input.ts == batch.firstOpenMillis)
        require(input.platform in setOf(null, "android", "ios", "web", "jvm", "unknown"))
        require(input.props.keys.all { it in anonymousProperties })
        val event = AnalyticsEvent(input.name, input.ts, input.sessionId, input.screen, input.appVersion, input.platform,
            props = input.props, id = input.id, environment = environment)
        requireValid(event, environment, now)
        val scrubbed = event.scrubbed(now, properties)
        require(scrubbed.props.size == event.props.size)
        scrubbed.copy(props = scrubbed.props + mapOf(
            AnonymousIdProperty to JsonPrimitive(batch.anonymousId),
            FirstOpenProperty to JsonPrimitive(batch.firstOpenMillis),
            ReceivedAtProperty to JsonPrimitive(now),
        ))
    }
}

fun anonymousIdentityLinkEvent(
    link: AnonymousAnalyticsLink,
    authenticatedPrincipal: String?,
    dataPerson: String?,
    environment: String,
    now: Long,
    associatedPeople: Set<String>,
): AnalyticsEvent {
    require(!authenticatedPrincipal.isNullOrBlank() && !dataPerson.isNullOrBlank())
    require(environment == "dev" || environment == "prod")
    require(validAnonymousInstallId(link.anonymousId) && validAnonymousInstallId(link.id))
    require(associatedPeople.isEmpty() || associatedPeople == setOf(dataPerson))
    return AnalyticsEvent(AnalyticsEvents.IDENTITY_LINK, now, link.anonymousId, id = link.id,
        userId = authenticatedPrincipal, environment = environment,
        props = mapOf(AnonymousIdProperty to JsonPrimitive(link.anonymousId), ReceivedAtProperty to JsonPrimitive(now)))
}

