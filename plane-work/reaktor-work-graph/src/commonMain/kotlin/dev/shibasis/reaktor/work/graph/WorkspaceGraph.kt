@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.ObjectDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

class WorkspaceWriteConflict :
    IllegalStateException("The workspace graph changed in another writer. Read it again before retrying.")

data class WorkspaceScope(val key: String, val id: WorkId)

class WorkspaceGraph private constructor(
    private val journal: DatabaseJournal.Transactions,
    initial: DatabaseJournal.Restored,
    private val options: WorkspaceOptions,
    private val checkpointEvery: Int,
    private val checkpointFailure: (Exception) -> Unit,
    private val readers: Store.Publications? = null,
    checkpointScope: CoroutineScope? = null,
) {
    private val writer = Mutex()
    private val waiting = Channel<PendingEdit<*>>(Channel.UNLIMITED)
    private val checkpointing = Mutex()
    private val schedule = MutableStateFlow(WorkGraph(store(initial.snapshot)).schedule())
    private val published = MutableStateFlow(initial.snapshot)
    val changes: StateFlow<Snapshot> = published.asStateFlow()
    private val checkpointed = MutableStateFlow(initial.checkpointed)
    private val checkpointError = MutableStateFlow<Exception?>(null)
    val lastCheckpointFailure: Exception? get() = checkpointError.value
    private val checkpointRequests: Channel<Unit>? = checkpointScope?.let { Channel(Channel.CONFLATED) }
    private val checkpointWorker: Job? = checkpointScope?.launch {
        val requests = requireNotNull(checkpointRequests)
        for (signal in requests) {
            runCheckpointIfDue()
        }
    }

    private fun failedCheckpoint(error: Exception) {
        checkpointError.value = error
        checkpointFailure(error)
    }

    fun snapshot(): Snapshot = schedule.value.snapshot

    fun nextDue(now: Long): Long? = schedule.value.nextDue(now)

    internal suspend fun atRevision(revision: Long): Snapshot? = journal.at(revision)

    internal suspend fun replayPublications(base: Snapshot, through: Long, visit: (Snapshot) -> Boolean): Snapshot? =
        journal.replay(base, through, visit)

    suspend fun scope(key: String): WorkspaceScope {
        require(key.isNotBlank() && key.length <= 128 && key.none(Char::isISOControl)) { "Invalid workspace scope key" }
        return editInTransaction { graph ->
            val at = graph.store.snapshot()
            val id = at.childScope(ROOT, key)
                ?: graph.engine.add(Scope(key, ROOT), options.clock()).let { (id, outcome) ->
                    outcome.requireAdmitted()
                    id
                }
            WorkspaceScope(key, id)
        }
    }

    /** Public callbacks can own external resources. A concurrent winner never causes an implicit second call. */
    suspend fun <T> edit(block: (WorkGraph) -> T): T = editOnce { block(it) }

    @InternalV3Api
    val readGraph: WorkGraph get() = requireNotNull(readers).graph

    @InternalV3Api
    suspend fun <T> editOnce(block: suspend (WorkGraph) -> T): T {
        val result = editBeforeCheckpoint(block)
        withContext(NonCancellable) { checkpointIfDue() }
        return result
    }

    /** A host with an outer transition lock runs [checkpointIfDue] after releasing it. */
    @InternalV3Api
    suspend fun <T> editBeforeCheckpoint(block: suspend (WorkGraph) -> T): T = writer.withLock {
        if (journal.advanced(snapshot().revision)) refresh()
        write(1, block)
    }

    /** Deterministic builders queued behind a writer share a publication, including on conflict retry. */
    internal suspend fun <T> editInTransaction(block: TxScope.(WorkGraph) -> T): T {
        val edit = PendingEdit(currentCoroutineContext()[Job], block)
        waiting.send(edit)
        while (!edit.result.isCompleted) {
            currentCoroutineContext().ensureActive()
            writer.withLock {
                if (!edit.result.isCompleted) withContext(NonCancellable) { drainEdits() }
            }
        }
        withContext(NonCancellable) { checkpointIfDue() }
        return edit.result.await()
    }

    private suspend fun drainEdits() {
        val group = buildList {
            while (size < MaxGroup) {
                val edit = waiting.tryReceive().getOrNull() ?: break
                if (edit.active) add(edit) else edit.result.cancel()
            }
        }
        if (group.isEmpty()) return
        try {
            if (journal.advanced(snapshot().revision)) refresh()
            val receipts = write(8) { staged ->
                group.map { edit -> edit.stage(staged, options) }
            }
            receipts.forEach { it() }
        } catch (failure: Throwable) {
            group.forEach { it.result.completeExceptionally(failure) }
            if (failure !is Exception) throw failure
        }
    }

    private suspend fun <T> write(attempts: Int, block: suspend (WorkGraph) -> T): T {
        repeat(attempts) {
            currentCoroutineContext().ensureActive()
            when (val attempt = attempt(block)) {
                is WriteAttempt.Committed -> return attempt.value
                WriteAttempt.Conflict -> refresh()
            }
        }
        throw WorkspaceWriteConflict()
    }

    private suspend fun <T> attempt(block: suspend (WorkGraph) -> T): WriteAttempt<T> {
        val base = snapshot()
        val journaled = StagedJournal(base.revision + 1)
        val staged = schedule.value.stage(store(base, journaled))
        val commits = mutableMapOf<Long, Committed>()
        if (readers != null) staged.store.listen { _, commit -> commits[commit.entry.revision] = commit }
        val result = block(staged)
        journaled.refusal?.let { throw Refusal(it) }
        currentCoroutineContext().ensureActive()
        val entries = journaled.entries.toList()
        if (entries.isEmpty()) {
            if (journal.advanced(base.revision)) return WriteAttempt.Conflict
            return WriteAttempt.Committed(result)
        }
        val after = staged.store.snapshot()
        check(after.sequence == entries.last().revision && after.journalDigest == entries.last().digest)
        val next = if (staged.store.observerFailureCount == 0L) {
            staged.schedule()
        } else {
            WorkGraph(store(after)).schedule()
        }
        val notifications = entries.mapNotNull { entry -> commits[entry.revision]?.takeIf { it.entry == entry } }
        return withContext(NonCancellable) {
            if (!journal.append(base, entries)) return@withContext WriteAttempt.Conflict
            publish(next, notifications)
            WriteAttempt.Committed(result)
        }
    }

    private suspend fun refresh() {
        val restored = journal.restore(from = snapshot())
        checkpointed.update { maxOf(it, restored.checkpointed) }
        publish(WorkGraph(store(restored.snapshot)).schedule(), emptyList())
    }

    private fun publish(next: WorkGraph.Schedule, commits: List<Committed>) {
        val after = next.snapshot
        if (after.revision <= snapshot().revision) return
        schedule.value = next
        published.value = after
        readers?.publish(after, commits, next)
        val timer = options.timer ?: return
        runCatching { timer.arm(nextDue(options.clock())) }.onFailure { reportFailure(it, ::failedCheckpoint) }
    }

    @InternalV3Api
    suspend fun checkpointIfDue() {
        val requests = checkpointRequests
        if (requests != null && checkpointWorker?.isActive == true) {
            if (snapshot().revision - checkpointed.value >= checkpointEvery) {
                requests.trySend(Unit)
            }
            return
        }
        runCheckpointIfDue()
    }

    private suspend fun runCheckpointIfDue() {
        if (!checkpointing.tryLock()) return
        try {
            runCatchingCancellable {
                var next = snapshot()
                while (next.revision - checkpointed.value >= checkpointEvery) {
                    val revision = journal.checkpoint(next)
                    checkpointed.update { maxOf(it, revision) }
                    journal.pruneCheckpoints()
                    checkpointError.value = null
                    next = snapshot()
                }
            }.onFailure { reportFailure(it, ::failedCheckpoint) }
        } finally {
            checkpointing.unlock()
        }
    }

    /** Drains any queued or in-flight background checkpoints cleanly before closing the backing store. */
    suspend fun flushCheckpoints() {
        checkpointRequests?.close()
        checkpointWorker?.join()
        if (snapshot().revision - checkpointed.value >= checkpointEvery) {
            runCheckpointIfDue()
        }
    }

    suspend fun retire(ids: Set<WorkId>, now: Long = options.clock()) {
        if (ids.isNotEmpty()) edit { it.engine.retire(ids, now).requireAdmitted() }
    }

    suspend fun archived(after: Long = 0, limit: Int = 128): List<JournalEntry> =
        journal.archived(after, limit)

    suspend fun tick(now: Long = options.clock()) = edit { it.tick(now) }

    suspend fun checkpoint() = checkpointing.withLock {
        runCatchingCancellable {
            val revision = journal.checkpoint(snapshot())
            checkpointed.update { maxOf(it, revision) }
            checkpointError.value = null
        }.onFailure { reportFailure(it, ::failedCheckpoint) }.getOrThrow()
    }

    suspend fun pruneCheckpoints(keepLatest: Int = 2): Int = checkpointing.withLock {
        journal.pruneCheckpoints(keepLatest)
    }

    private fun store(at: Snapshot, sink: Journal? = null) =
        Store(options.checks, options.budget, at, options.rules, sink, options.lawSet.laws)

    companion object {
        private const val MaxGroup = 64

        /** Resume the transition journal once, then use exactly the workspace frame protocol. */
        @InternalV3Api
        suspend fun openHosted(database: ObjectDatabase, name: String, clock: () -> Long): WorkspaceGraph =
            openHosted(database, name, 256, clock)

        @InternalV3Api
        suspend fun openHosted(
            database: ObjectDatabase,
            name: String,
            checkpointEvery: Int,
            clock: () -> Long,
        ): WorkspaceGraph {
            require(checkpointEvery > 0)
            val journal = DatabaseJournal.Transactions(database, name)
            journal.importTransitions()
            val initial = journal.restore()
            val options = WorkspaceOptions(emptyList(), Rules.NONE, 10_000, clock, null)
            return WorkspaceGraph(journal, initial, options, checkpointEvery, {}, Store.Publications(initial.snapshot))
        }

        suspend fun open(
            database: ObjectDatabase,
            name: String = "workspace",
            checks: List<Check> = emptyList(),
            rules: Rules = Rules.NONE,
            budget: Int = 10_000,
            checkpointEvery: Int = 256,
            clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
            timer: WakeTimer? = null,
            lawSet: LawSet = LawSet.Workspace,
            checkpointFailure: (Exception) -> Unit = {},
            checkpointScope: CoroutineScope? = null,
        ): WorkspaceGraph {
            require(checkpointEvery > 0)
            val journal = DatabaseJournal.Transactions(database, name, rules)
            val initial = journal.restore()
            val options = WorkspaceOptions(checks, rules, budget, clock, timer, lawSet)
            return WorkspaceGraph(journal, initial, options, checkpointEvery, checkpointFailure, checkpointScope = checkpointScope).also {
                timer?.arm(it.nextDue(clock()))
            }
        }
    }
}

private fun reportFailure(error: Throwable, handler: (Exception) -> Unit) {
    if (error !is Exception) throw error
    handler(error)
}

private sealed interface WriteAttempt<out T> {
    data class Committed<T>(val value: T) : WriteAttempt<T>
    data object Conflict : WriteAttempt<Nothing>
}

private class WorkspaceOptions(
    val checks: List<Check>,
    val rules: Rules,
    val budget: Int,
    val clock: () -> Long,
    val timer: WakeTimer?,
    val lawSet: LawSet = LawSet.Workspace,
)

/** Complete receipts only after the frame wins its compare-and-set. Failed branches restore the staged store. */
private class PendingEdit<T>(private val owner: Job?, private val block: TxScope.(WorkGraph) -> T) {
    val result = CompletableDeferred<T>()
    val active get() = owner?.isActive != false

    fun stage(graph: WorkGraph, options: WorkspaceOptions): () -> Unit {
        val value = try {
            graph.savepoint {
                owner?.ensureActive()
                val transaction = TxScope(
                    graph.engine, graph.store.snapshot(), options.clock(), options.budget, options.rules,
                    workspace = true,
                )
                transaction.edit(block).also { owner?.ensureActive() }
            }
        } catch (failure: Exception) {
            return { result.completeExceptionally(failure) }
        }
        return { result.complete(value) }
    }
}
