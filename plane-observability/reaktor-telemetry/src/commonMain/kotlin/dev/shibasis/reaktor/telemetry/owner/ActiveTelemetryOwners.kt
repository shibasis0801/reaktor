package dev.shibasis.reaktor.telemetry.owner

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.telemetry.export.ExportReadiness
import dev.shibasis.reaktor.telemetry.export.ReaktorTelemetryInstallation
import dev.shibasis.reaktor.telemetry.export.SpanPipelineHealth
import dev.shibasis.reaktor.telemetry.spool.DrainResult
import dev.shibasis.reaktor.telemetry.spool.SpoolStatus
import dev.shibasis.reaktor.telemetry.spool.SpooledTransport
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.export.OperationResultCode
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TelemetryOwnerMeta(
    val ownerId: String,
    val serviceName: String,
    val snapshotId: String? = null,
    val activationId: String? = null,
) {
    init {
        require(ownerId.isNotBlank()) { "ownerId must not be blank" }
        require(serviceName.isNotBlank()) { "serviceName must not be blank" }
    }
}

data class TelemetryOwnerRecord(
    val meta: TelemetryOwnerMeta,
    val health: SpanPipelineHealth,
    val spoolStatus: SpoolStatus?,
)

data class ActiveTelemetrySnapshot(
    val owners: List<TelemetryOwnerRecord>,
    val totalAccepted: Long,
    val totalExported: Long,
    val totalDropped: Long,
    val totalFailed: Long,
    val totalUnconfigured: Long,
    val totalPendingSegments: Int,
    val totalPendingBytes: Long,
    val totalSpooledBatches: Long,
    val totalDeduplicatedBatches: Long,
    val totalEvictedSegments: Long,
) {
    val healthy: Boolean get() = totalDropped == 0L && totalFailed == 0L
    val allConfigured: Boolean get() = owners.all { it.health.readiness is ExportReadiness.Ready }
}

/**
 * Unifies all active telemetry owners in a process (workbench, host, client, AI gateway) under
 * one lifecycle and health view. Multiple owners may share one [SpooledTransport] without double-counting
 * spool depth or double-draining segments; replacing an owner shuts down the superseded instance cleanly.
 */
@OptIn(ExperimentalApi::class)
class ActiveTelemetryOwners {
    private val stateLock = SynchronizedObject()
    private val lifecycleLock = Mutex()
    private val registered = linkedMapOf<String, RegisteredOwner>()

    val ownerIds: Set<String>
        get() = synchronized(stateLock) { registered.keys.toSet() }

    operator fun get(ownerId: String): ReaktorTelemetryInstallation? =
        synchronized(stateLock) { registered[ownerId]?.installation }

    suspend fun register(
        meta: TelemetryOwnerMeta,
        installation: ReaktorTelemetryInstallation,
    ): ReaktorTelemetryInstallation = lifecycleLock.withLock {
        val replaced = synchronized(stateLock) {
            val previous = registered[meta.ownerId]
            registered[meta.ownerId] = RegisteredOwner(meta, installation)
            previous?.takeIf { it.installation !== installation }
        }
        if (replaced != null) {
            runCatchingCancellable { replaced.installation.shutdown() }
        }
        installation
    }

    suspend fun unregister(ownerId: String, shutdown: Boolean = true): Boolean = lifecycleLock.withLock {
        val removed = synchronized(stateLock) { registered.remove(ownerId) } ?: return@withLock false
        if (shutdown) {
            runCatchingCancellable { removed.installation.shutdown() }
        }
        true
    }

    fun snapshot(): ActiveTelemetrySnapshot {
        val entries = synchronized(stateLock) { registered.values.toList() }
        val records = entries.map { entry ->
            TelemetryOwnerRecord(
                meta = entry.meta,
                health = entry.installation.health,
                spoolStatus = entry.installation.spoolStatus,
            )
        }
        val uniqueSpools = uniqueSpools(entries).map { it.second.status }
        return ActiveTelemetrySnapshot(
            owners = records,
            totalAccepted = records.sumOf { it.health.accepted },
            totalExported = records.sumOf { it.health.exported },
            totalDropped = records.sumOf { it.health.dropped },
            totalFailed = records.sumOf { it.health.failed },
            totalUnconfigured = records.sumOf { it.health.unconfigured },
            totalPendingSegments = uniqueSpools.sumOf { it.pendingSegments },
            totalPendingBytes = uniqueSpools.sumOf { it.pendingBytes },
            totalSpooledBatches = uniqueSpools.sumOf { it.spooledBatches },
            totalDeduplicatedBatches = uniqueSpools.sumOf { it.deduplicatedBatches },
            totalEvictedSegments = uniqueSpools.sumOf { it.evictedSegments },
        )
    }

    suspend fun drainAll(force: Boolean = false): Map<String, DrainResult> = lifecycleLock.withLock {
        val entries = synchronized(stateLock) { registered.values.toList() }
        val results = linkedMapOf<String, DrainResult>()
        for ((ownerId, spool) in uniqueSpools(entries)) {
            results[ownerId] = spool.drain(force)
        }
        results
    }

    suspend fun flushAll(): Boolean = lifecycleLock.withLock {
        val entries = synchronized(stateLock) { registered.values.toList() }
        var allSucceeded = true
        for (entry in entries) {
            val result = runCatchingCancellable { entry.installation.flush() }.getOrNull()
            if (result !is OperationResultCode.Success) allSucceeded = false
        }
        allSucceeded
    }

    suspend fun shutdownAll(): Boolean = lifecycleLock.withLock {
        val entries = synchronized(stateLock) {
            val copy = registered.values.toList()
            registered.clear()
            copy
        }
        var allSucceeded = true
        for (entry in entries) {
            val result = runCatchingCancellable { entry.installation.shutdown() }.getOrNull()
            if (result !is OperationResultCode.Success) allSucceeded = false
        }
        allSucceeded
    }

    private fun uniqueSpools(entries: List<RegisteredOwner>): List<Pair<String, SpooledTransport>> {
        val seen = mutableListOf<SpooledTransport>()
        val result = mutableListOf<Pair<String, SpooledTransport>>()
        for (entry in entries) {
            val spool = entry.installation.spool ?: continue
            if (seen.none { it === spool }) {
                seen += spool
                result += entry.meta.ownerId to spool
            }
        }
        return result
    }

    private data class RegisteredOwner(
        val meta: TelemetryOwnerMeta,
        val installation: ReaktorTelemetryInstallation,
    )
}
