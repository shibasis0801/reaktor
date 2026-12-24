package dev.shibasis.reaktor.telemetry.export

import dev.shibasis.reaktor.telemetry.spool.DrainResult
import dev.shibasis.reaktor.telemetry.spool.SpoolDedupStore
import dev.shibasis.reaktor.telemetry.spool.SpoolPolicy
import dev.shibasis.reaktor.telemetry.spool.SpoolSegmentStore
import dev.shibasis.reaktor.telemetry.spool.SpoolStatus
import dev.shibasis.reaktor.telemetry.spool.SpooledTransport
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.createOpenTelemetry
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/** Standard OTel resource keys, plus the Reaktor identities that belong on the resource. */
object ResourceKeys {
    const val ServiceName = "service.name"
    const val ServiceVersion = "service.version"
    const val DeploymentEnvironment = "deployment.environment"

    /** Stable across a release, so it is safe here and safe as a metric dimension. */
    const val ReaktorSnapshotId = "reaktor.snapshot.id"

    /** One running instance. On the resource, never a metric dimension. */
    const val ReaktorActivationId = "reaktor.activation.id"
}

/** Resource attributes describing a telemetry installation. */
data class TelemetryResourceSpec(
    val serviceName: String,
    val serviceVersion: String? = null,
    val environment: String? = null,
    val snapshotId: String? = null,
    val activationId: String? = null,
    val attributes: Map<String, Any> = emptyMap(),
) {
    init {
        require(serviceName.isNotBlank()) { "A telemetry resource needs a service.name" }
    }

    internal fun toResourceMap(): Map<String, Any> = buildMap {
        put(ResourceKeys.ServiceName, serviceName)
        serviceVersion?.let { put(ResourceKeys.ServiceVersion, it) }
        environment?.let { put(ResourceKeys.DeploymentEnvironment, it) }
        snapshotId?.let { put(ResourceKeys.ReaktorSnapshotId, it) }
        activationId?.let { put(ResourceKeys.ReaktorActivationId, it) }
        putAll(attributes)
    }
}

/** Durable spool options for [createSpooledOpenTelemetry]. */
data class DurableSpoolConfig(
    val store: SpoolSegmentStore,
    val policy: SpoolPolicy = SpoolPolicy(),
    val dedupStore: SpoolDedupStore? = null,
    val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
)

/**
 * A live telemetry installation: the OpenTelemetry instance to hand to [dev.shibasis.reaktor.telemetry.TelemetryAdapter],
 * the processor whose [ReaktorSpanProcessor.health] answers whether anything is actually leaving,
 * and the optional durable [spool] backing offline retention and replay.
 */
@OptIn(ExperimentalApi::class)
class ReaktorTelemetryInstallation internal constructor(
    val openTelemetry: OpenTelemetry,
    val processor: ReaktorSpanProcessor,
    val spool: SpooledTransport? = null,
) {
    val health: SpanPipelineHealth get() = processor.health
    val readiness: ExportReadiness get() = health.readiness
    val spoolStatus: SpoolStatus? get() = spool?.status

    suspend fun drain(force: Boolean = false): DrainResult? = spool?.drain(force)

    suspend fun flush(): OperationResultCode = processor.forceFlush()

    suspend fun shutdown(): OperationResultCode = processor.shutdown()
}

/**
 * D2 — replaces the noop default with a real SDK.
 *
 * The resource carries `service.name`, the environment, and the stable snapshot identity, so
 * every span is attributable to a release without those becoming per-span attributes.
 */
@OptIn(ExperimentalApi::class)
fun createReaktorOpenTelemetry(
    serviceName: String,
    exporter: SpanExporter,
    scope: CoroutineScope,
    serviceVersion: String? = null,
    environment: String? = null,
    snapshotId: String? = null,
    activationId: String? = null,
    resourceAttributes: Map<String, Any> = emptyMap(),
    maxBatchSize: Int = 50,
    maxQueuedSpans: Int = 2048,
): ReaktorTelemetryInstallation = buildInstallation(
    spec = TelemetryResourceSpec(serviceName, serviceVersion, environment, snapshotId, activationId, resourceAttributes),
    exporter = exporter,
    scope = scope,
    spool = null,
    maxBatchSize = maxBatchSize,
    maxQueuedSpans = maxQueuedSpans,
)

/** The common case: OTLP over an injected transport (retaining [SpooledTransport] when provided). */
@OptIn(ExperimentalApi::class)
fun createReaktorOpenTelemetry(
    serviceName: String,
    transport: SpanBatchTransport,
    scope: CoroutineScope,
    serviceVersion: String? = null,
    environment: String? = null,
    snapshotId: String? = null,
    activationId: String? = null,
    resourceAttributes: Map<String, Any> = emptyMap(),
): ReaktorTelemetryInstallation = buildInstallation(
    spec = TelemetryResourceSpec(serviceName, serviceVersion, environment, snapshotId, activationId, resourceAttributes),
    exporter = OtlpSpanExporter(transport),
    scope = scope,
    spool = transport as? SpooledTransport,
)

/** Builds an OpenTelemetry installation backed by a bounded durable [SpooledTransport]. */
@OptIn(ExperimentalApi::class)
fun createSpooledOpenTelemetry(
    resource: TelemetryResourceSpec,
    downstream: SpanBatchTransport,
    spoolConfig: DurableSpoolConfig,
    scope: CoroutineScope,
    maxBatchSize: Int = 50,
    maxQueuedSpans: Int = 2048,
): ReaktorTelemetryInstallation {
    val spooled = SpooledTransport(
        downstream = downstream,
        store = spoolConfig.store,
        policy = spoolConfig.policy,
        clockMillis = spoolConfig.clockMillis,
        dedupStore = spoolConfig.dedupStore,
    )
    return buildInstallation(
        spec = resource,
        exporter = OtlpSpanExporter(spooled),
        scope = scope,
        spool = spooled,
        maxBatchSize = maxBatchSize,
        maxQueuedSpans = maxQueuedSpans,
    )
}

@OptIn(ExperimentalApi::class)
private fun buildInstallation(
    spec: TelemetryResourceSpec,
    exporter: SpanExporter,
    scope: CoroutineScope,
    spool: SpooledTransport?,
    maxBatchSize: Int = 50,
    maxQueuedSpans: Int = 2048,
): ReaktorTelemetryInstallation {
    lateinit var processor: ReaktorSpanProcessor
    val otel = createOpenTelemetry {
        tracerProvider {
            resource(spec.toResourceMap())
            sampler { alwaysOn() }
            export {
                ReaktorSpanProcessor(
                    exporter = exporter,
                    scope = scope,
                    maxBatchSize = maxBatchSize,
                    maxQueuedSpans = maxQueuedSpans,
                    batchWindow = 2.seconds,
                ).also { processor = it }
            }
        }
    }
    return ReaktorTelemetryInstallation(otel, processor, spool)
}
