package dev.shibasis.reaktor.work.store

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.structs.ConcurrentHashMap
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.DatabaseEvent
import dev.shibasis.reaktor.db.ObjectChange
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.UnreadableObjectException
import dev.shibasis.reaktor.db.WatchPage
import dev.shibasis.reaktor.io.serialization.TextSerializer
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.WorkScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

class ObjectWorkStore(
    private val database: ObjectDatabase,
    private val retention: Duration = 7.days,
    private val clock: Clock = Clock.System,
) : WorkStore {
    private val codec = database.objectSerializer as? TextSerializer
        ?: throw IllegalArgumentException("ObjectWorkStore needs a text database with conditional writes")
    private val consumers = JournalConsumers(database, clock)
    private val wakes = WakeIndex(database, ::indexedRun)
    private val cachedVersions = ConcurrentHashMap<Pair<WorkScope, String>, CachedRun>()

    init {
        require(!retention.isNegative()) { "Journal retention cannot be negative" }
    }

    override suspend fun admit(record: RunRecord): Admission {
        if (database.insertRow(runStore(record.scope), record.id, record, RunRecord.serializer())) {
            cachedVersions.remove(record.scope to record.id)
            return Admission.Accepted(record, existing = false)
        }
        val existing = get(record.scope, record.id) ?: error("Admitted run '${record.id}' disappeared")
        return if (existing.sameWork(record)) {
            Admission.Accepted(existing, existing = true)
        } else {
            Admission.Conflict(record.id)
        }
    }

    override suspend fun get(scope: WorkScope, id: String): RunRecord? {
        val row = database.readStamped(runStore(scope), id, RunRecord::class, RunRecord.serializer())
        val record = row.value ?: run {
            cachedVersions.remove(scope to id)
            return null
        }
        if (record.scope != scope || record.id != id) {
            throw UnreadableObjectException(runStore(scope), id, IllegalStateException("Run scope or key mismatch"))
        }
        val version = (row.stamp as? RowStamp.Version)?.number
        if (version != null) rememberVersion(scope, id, record, version)
        return record
    }

    override suspend fun replace(before: RunRecord, after: RunRecord): Boolean {
        require(after.scope == before.scope && after.id == before.id && after.revision == before.revision + 1) {
            "A replacement must keep the run's scope and id and advance its revision by one"
        }
        val key = before.scope to before.id
        val cached = cachedVersions[key]?.takeIf { it.record == before }
        if (cached != null) {
            val replaced = database.replace(
                runStore(before.scope), before.id, cached.version, after, RunRecord.serializer(),
            )
            if (replaced) {
                rememberVersion(before.scope, before.id, after, cached.version + 1)
            } else {
                cachedVersions.remove(key)
            }
            return replaced
        }
        cachedVersions.remove(key)
        return database.compareAndSet(runStore(before.scope), before.id, before, after, RunRecord.serializer())
    }

    private fun rememberVersion(scope: WorkScope, id: String, record: RunRecord, version: Long) {
        if (cachedVersions.size >= MAX_CACHED_VERSIONS) cachedVersions.keys().forEach(cachedVersions::remove)
        cachedVersions[scope to id] = CachedRun(record, version)
    }

    override suspend fun due(scope: WorkScope, nowMillis: Long, limit: Int): List<RunRecord> {
        require(limit in 1..256)
        project(scope)
        return wakes.read(scope, nowMillis, limit)
    }

    override suspend fun nextWake(scope: WorkScope): Long? {
        project(scope)
        return wakes.read(scope, Long.MAX_VALUE, 1).firstOrNull()?.nextWakeAtMillis
    }

    private suspend fun indexedRun(scope: WorkScope, id: String): RunRecord? = try {
        get(scope, id)
    } catch (failure: Exception) {
        if (failure !is UnreadableObjectException && failure !is IllegalArgumentException) throw failure
        Logger.w("ReaktorWork") { "Cannot index unreadable run '$id' until its stored row is repaired" }
        null
    }

    /** Re-seed missing deadlines even after journal pruning. Never overwrite an unreadable run. */
    suspend fun recoverIndex(scope: WorkScope): List<String> {
        val unreadable = mutableListOf<String>()
        scan(scope, null, unreadable) { record ->
            wakes.offer(record)
            true
        }
        wakes.markReady(scope)
        return unreadable
    }

    override suspend fun page(scope: WorkScope, after: String?, limit: Int, include: (RunRecord) -> Boolean): RunPage {
        require(limit in 1..256)
        val unreadable = mutableListOf<String>()
        val runs = mutableListOf<RunRecord>()
        val more = scan(scope, after, unreadable) { record ->
            if (include(record)) runs += record
            runs.size < limit
        }
        return RunPage(runs, unreadable, runs.lastOrNull()?.id?.takeIf { more })
    }

    private suspend fun scan(
        scope: WorkScope,
        after: String?,
        unreadable: MutableList<String>,
        visit: suspend (RunRecord) -> Boolean,
    ): Boolean {
        val store = runStore(scope)
        val keys = database.keysOrNull(store)
        val fallback = if (keys == null) database.exportRaw(store).associateBy { it.key } else null
        val ordered = (keys ?: checkNotNull(fallback).keys).filter { after == null || it > after }.sorted()
        for ((index, id) in ordered.withIndex()) {
            val row = fallback?.get(id) ?: database.exportOne(store, id) ?: continue
            val record = decode(scope, id, row.payload)
            if (record == null) {
                unreadable += id
            } else if (!visit(record)) {
                return index < ordered.lastIndex
            }
        }
        return false
    }

    override fun observe(scope: WorkScope, id: String): Flow<RunRecord?> = touches(runStore(scope), id).map {
        get(scope, id)
    }

    override fun changes(scope: WorkScope): Flow<Unit> = touches(runStore(scope), null)

    private fun touches(store: String, key: String?): Flow<Unit> = flow {
        while (true) {
            val at = database.watchRevision
            emit(Unit)
            database.watch(at).collect { page ->
                if (page is WatchPage.Events && page.records.any { it.value.touches(store, key) }) emit(Unit)
            }
        }
    }

    private fun DatabaseEvent.touches(store: String, id: String?): Boolean {
        fun matches(name: String, key: String) = name == store && (id == null || key == id)
        return when (this) {
            is DatabaseEvent.Invalidated -> matches(storeName, key)
            is DatabaseEvent.Put<*> -> matches(storeName, key)
            is DatabaseEvent.Delete -> matches(storeName, key)
            is DatabaseEvent.Clear -> storeName == store
            is DatabaseEvent.ClearAll -> true
            else -> false
        }
    }

    override suspend fun history(scope: WorkScope, afterSequence: Long, limit: Int): List<JournalEvent> =
        journal(scope, afterSequence, limit).map { change ->
            val record = change.payload?.let { decode(scope, change.key, it) }
            JournalEvent(
                change.sequence, change.key, record, change.atMillis,
                unreadable = change.payload != null && record == null,
            )
        }

    override suspend fun recoverConsumer(
        scope: WorkScope,
        expired: ConsumerExpired,
        lease: ConsumerLease,
        snapshot: suspend (RunPage) -> Unit,
    ): Boolean = consumers.recover(scope, expired, lease) {
        var after: String? = null
        do {
            val page = page(scope, after, PROJECTION_PAGE)
            snapshot(page)
            after = page.next
        } while (after != null)
    }

    override suspend fun events(scope: WorkScope, consumer: String, limit: Int): JournalBatch =
        events(scope, consumer, ConsumerLease(), limit)

    override suspend fun events(scope: WorkScope, consumer: String, lease: ConsumerLease, limit: Int): JournalBatch {
        require(limit in 1..256)
        val renewed = consumers.renew(scope, consumer, lease)
        val cursor = checkNotNull(renewed.value)
        return JournalBatch(this, scope, consumer, cursor, history(scope, cursor.sequence, limit), renewed.stamp)
    }

    override suspend fun acknowledge(batch: JournalBatch): Boolean {
        require(batch.owner === this) { "This journal batch belongs to another store" }
        return consumers.acknowledge(batch).also { moved -> if (moved) prune(batch.scope) }
    }

    private suspend fun project(scope: WorkScope) {
        var advanced = false
        if (!wakes.ready(scope)) {
            val unreadable = recoverIndex(scope)
            if (unreadable.isNotEmpty()) {
                Logger.w("ReaktorWork") { "Wake index rebuild found ${unreadable.size} unreadable runs" }
            }
        }
        while (true) {
            val cursor = consumers.readStamped(scope, DUE_CONSUMER)
            val sequence = cursor.value?.sequence ?: 0
            val changes = journal(scope, sequence, PROJECTION_PAGE)
            if (changes.isEmpty()) break
            for (change in changes.associateBy { it.key }.values) projectChange(scope, change)
            val next = JournalCursor(changes.last().sequence)
            if (!consumers.replace(scope, DUE_CONSUMER, cursor, next)) continue
            advanced = true
            if (changes.size < PROJECTION_PAGE) break
        }
        if (advanced) prune(scope)
    }

    private suspend fun projectChange(scope: WorkScope, change: ObjectChange) {
        val payload = change.payload ?: return
        val record = decode(scope, change.key, payload)
        if (record != null) {
            wakes.offer(record)
        } else {
            Logger.w("ReaktorWork") { "Unreadable journal row for run '${change.key}' at ${change.sequence}" }
        }
    }

    private suspend fun prune(scope: WorkScope) {
        if (retention.isInfinite()) return
        runCatchingCancellable {
            val slowest = consumers.floorAndSweep(scope) ?: return
            database.pruneChanges(
                runStore(scope), slowest,
                clock.now().toEpochMilliseconds() - retention.inWholeMilliseconds,
            )
        }.onFailure { failure ->
            if (failure !is Exception) throw failure
            Logger.w("ReaktorWork") { "The journal kept its old changes; pruning failed: ${failure.message}" }
        }
    }

    private suspend fun journal(scope: WorkScope, after: Long, limit: Int): List<ObjectChange> = try {
        database.readChanges(runStore(scope), after, limit)
    } catch (unsupported: UnsupportedOperationException) {
        throw IllegalStateException(JOURNAL_REQUIRED, unsupported)
    } catch (unjournaled: IllegalArgumentException) {
        throw IllegalStateException(JOURNAL_REQUIRED, unjournaled)
    }

    private fun decode(scope: WorkScope, id: String, payload: String): RunRecord? = readable {
        codec.deserialize(RunRecord.serializer(), payload).takeIf { it.scope == scope && it.id == id }
    }

    private inline fun <T : Any> readable(read: () -> T?): T? = runCatchingCancellable(read).getOrElse { failure ->
        if (failure !is Exception) throw failure
        null
    }

    private fun runStore(scope: WorkScope) = "${JOURNAL_PREFIX}runs:${scope.key}"

    companion object {
        const val JOURNAL_PREFIX: String = "__reaktor_work:"
    }
}

private data class CachedRun(val record: RunRecord, val version: Long)

private const val MAX_CACHED_VERSIONS = 512
private const val PROJECTION_PAGE = 256
private const val JOURNAL_REQUIRED =
    "ObjectWorkStore needs a database that journals the stores starting with '__reaktor_work:'"
