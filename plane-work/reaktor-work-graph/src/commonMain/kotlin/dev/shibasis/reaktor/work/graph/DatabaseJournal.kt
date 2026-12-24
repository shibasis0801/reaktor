@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.StoredObject
import dev.shibasis.reaktor.db.VersionedWrite
import dev.shibasis.reaktor.db.WriteBatch
import dev.shibasis.reaktor.work.graph.journal.Frame
import dev.shibasis.reaktor.work.graph.journal.PublicationBodies
import dev.shibasis.reaktor.work.graph.journal.SnapshotColumns
import dev.shibasis.reaktor.work.graph.journal.insert
import dev.shibasis.reaktor.work.graph.journal.stamped
import dev.shibasis.reaktor.work.graph.journal.write
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class JournalFailure(cause: Throwable) : RuntimeException("the work graph journal stopped writing", cause)

/** Compatibility writer for transition journals. Its local store is a staging view.
 * Authoritative readers and writers use [WorkspaceGraph] publication frames.
 */
class DatabaseJournal(
    private val database: ObjectDatabase,
    name: String,
    scope: CoroutineScope,
    capacity: Int = 8192,
) : Journal {
    init {
        require(capacity in 1 until Int.MAX_VALUE) { "A journal needs a positive, bounded capacity" }
    }

    private val entries = "work-graph/$name/journal"
    private val checkpoints = SnapshotColumns(database, "work-graph/$name/transition", "work-graph/$name/checkpoints")
    private val archive = "work-graph/$name/journal-archive"
    private val compaction = Mutex()
    private val draining = Mutex()
    private val outbox = Channel<JournalEntry>(capacity)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val failure = MutableStateFlow<JournalFailure?>(null)
    private var pending: JournalEntry? = null

    init {
        scope.launch {
            for (signal in wake) {
                try {
                    flush()
                } catch (_: JournalFailure) {
                    // The failed head stays pinned. An explicit flush retries it before any successor.
                }
            }
        }.invokeOnCompletion {
            outbox.close()
            wake.close()
        }
    }

    override fun append(entry: JournalEntry) {
        failure.value?.let { throw it }
        check(outbox.trySend(entry).isSuccess) { "Journal closed or full. Flush before retrying." }
        wake.trySend(Unit)
    }

    suspend fun flush() = draining.withLock {
        while (true) {
            val entry = pending ?: outbox.tryReceive().getOrNull() ?: break
            pending = entry
            runCatchingCancellable {
                val key = key(entry.revision)
                if (!database.insert(entries, key, entry, JournalEntry.serializer())) {
                    check(database.get(entries, key, JournalEntry::class, JournalEntry.serializer())?.value == entry) {
                        "Conflicting journal revision ${entry.revision}"
                    }
                }
            }.getOrElse { error ->
                if (error !is Exception) throw error
                throw JournalFailure(error).also { failure.value = it }
            }
            pending = null
            failure.value = null
        }
    }

    suspend fun read(after: Long = 0): List<JournalEntry> {
        val tail = tail(after)
        return (archived(after, Int.MAX_VALUE) + tail).distinctBy { it.revision }
    }

    suspend fun archived(after: Long = 0, limit: Int = PageSize): List<JournalEntry> =
        database.getRange(archive, JournalEntry::class, JournalEntry.serializer(), from = key(after + 1), limit = limit)
            .map { it.value }

    private suspend fun tail(after: Long): List<JournalEntry> =
        database.getRange(entries, JournalEntry::class, JournalEntry.serializer(), from = key(after + 1))
            .map { it.value }

    suspend fun checkpoint(snapshot: Snapshot): Unit = compaction.withLock {
        flush()
        val revision = checkpoints.checkpoint(snapshot)
        archiveTransitions(revision)
        checkpoints.prune()
        Unit
    }

    private suspend fun archiveTransitions(revision: Long) {
        while (true) {
            val rows = database.getRange(
                entries, JournalEntry::class, JournalEntry.serializer(),
                until = key(revision + 1), limit = PageSize
            )
            if (rows.isEmpty()) break
            for (row in rows) {
                database.insert(archive, row.key, row.value, JournalEntry.serializer())
                check(database.get(archive, row.key, JournalEntry::class, JournalEntry.serializer())?.value == row.value) {
                    "Conflicting archived transition ${row.key}"
                }
            }
            database.deleteAll(entries, rows.map { it.key })
        }
    }

    suspend fun restore(rules: Rules = Rules.NONE): Snapshot {
        var base = checkpoints.latest()
        base?.let {
            archiveTransitions(it.revision)
            checkpoints.finishPruning()
        }
        while (true) {
            val tail = tail(base?.revision ?: 0)
            if (checkpoints.revision() > (base?.revision ?: 0)) {
                base = checkpoints.latest()
                continue
            }
            val restored = try {
                Store.replay(
                    tail, base?.let(Snapshot::of) ?: Store.genesis(), laws = LawSet.Workspace.laws, rules = rules,
                )
            } catch (_: dev.shibasis.reaktor.work.graph.Refusal) {
                Store.replay(
                    tail, base?.let(Snapshot::of) ?: Store.genesis(), laws = emptyList(), rules = rules,
                )
            }
            return restored
        }
    }

    suspend fun open(checks: List<Check> = emptyList(), budget: Int = 10_000, rules: Rules = Rules.NONE): Store =
        Store(checks, budget, restore(rules), rules, this, LawSet.Workspace.laws)

    @Serializable
    @SerialName("dev.shibasis.reaktor.work.graph.ArchiveCursor")
    private data class ArchiveCursor(val revision: Long)

    internal class Transactions(
        private val database: ObjectDatabase,
        private val name: String,
        private val rules: Rules = Rules.NONE,
    ) {
        private val bodies = PublicationBodies(database, "work-graph/$name")
        private val frames = "work-graph/$name/frames"
        private val archiveState = "work-graph/$name/frame-checkpoints"
        private val checkpoints = SnapshotColumns(database, "work-graph/$name", archiveState, bodies)
        private val archive = "work-graph/$name/frame-archive"

        suspend fun append(base: Snapshot, entries: List<JournalEntry>): Boolean {
            val revision = base.revision + 1
            require(
                entries.isNotEmpty() && entries.withIndex().all { (i, entry) ->
                    entry.revision == base.sequence + i + 1 && entry.transition.publication == revision
                }
            )
            val frame = Frame(entries.toList())
            val inserted = runCatchingCancellable {
                database.insert(frames, key(revision), bodies.stage(frame), Frame.serializer())
            }.getOrElse { error ->
                if (error !is Exception) throw error
                // A lost acknowledgement is safe only if we can prove this exact frame is durable.
                val stored = runCatchingCancellable {
                    val row = database.get(frames, key(revision), Frame::class, Frame.serializer())?.value
                    if (row == null || row.archivedThrough != null) archivedFrame(key(revision)) else bodies.expand(row)
                }.getOrNull()
                if (stored != frame) throw JournalFailure(error)
                true
            }
            if (!inserted) return false
            // A writer suspended before CAS can outlive even the retirement of its winning rival's stub.
            if (checkpoints.revision() >= revision) {
                val winner = archivedFrame(key(revision)) ?: return true
                if (winner != frame || cursorRevision(RETIRED) >= revision) database.delete(frames, key(revision))
                return winner == frame
            }
            return true
        }

        /** The old machine writer archived a contiguous prefix and left the remaining transitions in the tail. */
        suspend fun importTransitions() {
            var at = restore().snapshot
            if (at.sequence != at.revision) return
            for (suffix in listOf("journal-archive", "journal")) {
                while (true) {
                    val rows = database.getRange(
                        "work-graph/$name/$suffix", JournalEntry::class, JournalEntry.serializer(),
                        from = key(at.sequence + 1), limit = PageSize,
                    )
                    if (rows.isEmpty()) break
                    for (row in rows) {
                        val frame = Frame(listOf(row.value))
                        at = replayFrame(at, row.key, frame)
                        check(database.insert(frames, row.key, bodies.stage(frame), Frame.serializer())) {
                            "Another writer advanced the transition import"
                        }
                    }
                }
            }
        }

        suspend fun advanced(after: Long): Boolean =
            database.getRange(frames, Frame::class, Frame.serializer(), from = key(after + 1), limit = 1).isNotEmpty() ||
                checkpoints.revision() > after

        suspend fun restore(from: Snapshot? = null): Restored {
            if (from != null) restoreIncremental(from)?.let { return it }
            var image = checkpoints.latest()
            while (true) {
                var at = image?.let(Snapshot::of) ?: Store.genesis()
                val tail = database.getRange(frames, Frame::class, Frame.serializer(), from = key(at.revision + 1))
                if (tail.any { it.value.archivedThrough != null } || checkpoints.revision() > at.revision) {
                    val newer = checkpoints.latest()
                    check(newer != null && newer.revision > at.revision) {
                        "The archived journal is ahead of its checkpoint"
                    }
                    image = newer
                    continue
                }
                if (image != null && from == null) {
                    if (!checkpoints.verifiedHead(image.revision)) {
                        if (image.journalDigest != null) {
                            val audited = replay(Store.genesis(), image.revision) { true }
                            check(audited != null && audited.revision == at.revision &&
                                audited.sequence == at.sequence && audited.journalDigest == at.journalDigest) {
                                "Legacy checkpoint differs from the journal"
                            }
                            if (audited.digest() != at.digest()) {
                                at = audited
                                checkpoints.checkpoint(audited)
                            }
                        } else {
                            checkpoints.checkpoint(at)
                        }
                    }
                    archiveThrough(image.revision)
                    retireThrough(checkpoints.previousRevision())
                    checkpoints.finishPruning()
                }
                for (row in tail) at = replayFrame(at, row.key, row.value)
                return Restored(at, image?.revision ?: 0L)
            }
        }

        private suspend fun restoreIncremental(from: Snapshot): Restored? {
            val delta = database.getRange(
                frames, Frame::class, Frame.serializer(), from = key(from.revision + 1),
            )
            val head = checkpoints.revision()
            if (head > from.revision || delta.any { it.value.archivedThrough != null }) return null
            var at = from
            for (row in delta) at = replayFrame(at, row.key, row.value)
            return Restored(at, head)
        }

        suspend fun at(revision: Long): Snapshot? {
            val base = checkpoints.latest(revision)?.let(Snapshot::of) ?: Store.genesis()
            return replay(base, revision) { true }
        }

        suspend fun replay(base: Snapshot, through: Long, visit: (Snapshot) -> Boolean): Snapshot? {
            var at = base
            while (at.revision < through) {
                currentCoroutineContext().ensureActive()
                val next = key(at.revision + 1)
                val live = database.getRange(
                    frames, Frame::class, Frame.serializer(), from = next, until = key(through + 1), limit = 64
                )
                // A delayed writer can transiently recreate a retired slot. The durable prefix wins.
                val cold = live.firstOrNull()?.key != next || live.first().value.archivedThrough != null ||
                    cursorRevision(ARCHIVED) > at.revision
                val rows = if (!cold) live else database.getRange(
                    archive, Frame::class, Frame.serializer(), from = next, until = key(through + 1), limit = 64
                )
                if (rows.isEmpty()) return null
                for (row in rows) {
                    if (row.key != key(at.revision + 1)) return null
                    if (!cold && row.value.archivedThrough != null) break
                    at = replayFrame(at, row.key, if (cold) verified(row.key, row.value) else row.value)
                    if (at.revision > through) return null
                    if (!visit(at)) return at
                }
            }
            return at
        }

        private suspend fun replayFrame(at: Snapshot, key: String, stored: Frame): Snapshot {
            val frame = bodies.expand(stored)
            val revision = at.revision + 1
            check(
                frame.entries.isNotEmpty() && key == DatabaseJournal.key(revision) &&
                    frame.entries.withIndex().all { (i, entry) ->
                        entry.revision == at.sequence + i + 1 && (
                            entry.transition.publication == revision ||
                                entry.transition.publication == null && at.sequence == at.revision
                            )
                    } && frame.entries.map { it.transition.publication }.distinct().size == 1
            ) {
                "The workspace journal is incomplete after revision ${at.revision}"
            }
            val legacyUnsigned = at.journalDigest == null && frame.entries.all { it.format == 0 && it.digest == null }
            val replayLaws = if (legacyUnsigned) emptyList() else LawSet.Workspace.laws
            return try {
                Store.replay(
                    frame.entries,
                    at,
                    laws = replayLaws,
                    rules = rules,
                    allowLegacyUnsigned = legacyUnsigned,
                )
            } catch (_: dev.shibasis.reaktor.work.graph.Refusal) {
                Store.replay(
                    frame.entries,
                    at,
                    laws = emptyList(),
                    rules = rules,
                    allowLegacyUnsigned = legacyUnsigned,
                )
            }
        }

        suspend fun checkpoint(snapshot: Snapshot, seed: Boolean = false): Long {
            if (seed) {
                check(
                    database.getRange(frames, Frame::class, Frame.serializer(), limit = 1).isEmpty(),
                ) { "Cannot seed a checkpoint into a journal that already has frames" }
                val revision = checkpoints.checkpoint(snapshot)
                if (revision > 0) {
                    database.put(archiveState, ARCHIVED, ArchiveCursor(revision), ArchiveCursor.serializer())
                    database.put(archiveState, RETIRED, ArchiveCursor(revision), ArchiveCursor.serializer())
                }
                return revision
            }
            val revision = checkpoints.checkpoint(snapshot)
            archiveThrough(revision)
            retireThrough(checkpoints.previousRevision())
            return revision
        }

        suspend fun pruneCheckpoints(keepLatest: Int = 2): Int = checkpoints.prune(keepLatest)

        private suspend fun advance(cursor: String, revision: Long, page: suspend (Long, Long) -> Long) {
            while (revision > 0) {
                val row = database.stamped(archiveState, cursor, ArchiveCursor::class, ArchiveCursor.serializer())
                val before = row.value?.revision ?: 0
                if (before >= revision) return
                val through = page(before, revision)
                if (through == before) {
                    check(cursorRevision(cursor) > before) { "Incomplete $cursor prefix after $before" }
                    continue
                }
                if (!database.write(archiveState, cursor, row.stamp, ArchiveCursor(through), ArchiveCursor.serializer())) {
                    check(cursorRevision(cursor) > before) { "No progress advancing $cursor after $before" }
                }
            }
        }

        private suspend fun cursorRevision(cursor: String) =
            database.get(archiveState, cursor, ArchiveCursor::class, ArchiveCursor.serializer())?.value?.revision ?: 0

        private suspend fun archiveThrough(revision: Long) = advance(ARCHIVED, revision) { after, limit ->
            val rows = database.getRange(
                frames, Frame::class, Frame.serializer(),
                from = key(after + 1), until = key(limit + 1), limit = PageSize,
            )
            var through = after
            val contiguous = buildList {
                for (row in rows) {
                    if (row.key != key(through + 1)) break
                    check(row.value.through <= limit)
                    add(row)
                    through = row.value.through
                }
            }
            if (contiguous.isEmpty()) return@advance after
            if (contiguous.all { it.value.archivedThrough == null } && tryBatchArchive(contiguous)) {
                return@advance through
            }
            var archived = after
            for (row in contiguous) {
                val frame = row.value
                if (frame.archivedThrough == null) {
                    database.insert(archive, row.key, frame.pack(), Frame.serializer())
                    check(archivedFrame(row.key) == bodies.expand(frame)) {
                        "The archived frame differs at ${row.key}"
                    }
                    replaceWithStub(row.key, frame)
                } else {
                    check(archivedFrame(row.key)?.through == frame.through) { "Missing archive at ${row.key}" }
                }
                archived = frame.through
            }
            archived
        }

        private suspend fun tryBatchArchive(rows: List<StoredObject<Frame>>): Boolean = try {
            val writes = ArrayList<VersionedWrite>(rows.size * 2)
            for (row in rows) {
                val frame = row.value
                val live = database.getVersioned(frames, row.key, Frame::class, Frame.serializer()) ?: return false
                if (live.value != frame) return false
                val packed = database.objectSerializer.serialize(Frame.serializer(), frame.pack()) as? String ?: return false
                val stub = database.objectSerializer.serialize(Frame.serializer(), Frame(emptyList(), frame.through)) as? String
                    ?: return false
                writes.add(VersionedWrite(archive, row.key, packed, expectedVersion = null))
                writes.add(VersionedWrite(frames, row.key, stub, expectedVersion = live.version))
            }
            database.commit(WriteBatch(writes))
        } catch (_: UnsupportedOperationException) {
            false
        }

        /** A delayed archiver must never put a stub back after a newer checkpoint retired it. */
        private suspend fun replaceWithStub(key: String, frame: Frame) {
            val live = database.stamped(frames, key, Frame::class, Frame.serializer())
            val stub = Frame(emptyList(), frame.through)
            if (live.value == stub) return
            if (live.value == frame && database.write(frames, key, live.stamp, stub, Frame.serializer())) return
            check(cursorRevision(ARCHIVED) >= frame.through ||
                database.get(frames, key, Frame::class, Frame.serializer())?.value == stub
            ) { "Frame changed during archival at $key" }
        }

        /** Retire only the preceding checkpoint's stubs. Repeating a delete after a crash is safe. */
        private suspend fun retireThrough(revision: Long) = advance(RETIRED, minOf(revision, cursorRevision(ARCHIVED))) { after, limit ->
            val rows = database.getRange(
                archive, Frame::class, Frame.serializer(),
                from = key(after + 1), until = key(limit + 1), limit = PageSize,
            )
            var through = after
            for (row in rows) {
                check(row.key == key(through + 1))
                through = verified(row.key, row.value).through
                check(through <= limit)
            }
            database.deleteAll(frames, rows.map { it.key })
            through
        }

        private suspend fun verified(key: String, frame: Frame) = bodies.expand(frame).verified(key)

        private suspend fun archivedFrame(key: String) =
            database.get(archive, key, Frame::class, Frame.serializer())?.value?.let { verified(key, it) }

        suspend fun archived(after: Long, limit: Int): List<JournalEntry> {
            require(after >= 0 && limit >= 0)
            if (limit == 0) return emptyList()
            val first = firstArchivedFrame(after) ?: return emptyList()
            val rows = database.getRange(archive, Frame::class, Frame.serializer(), from = first, limit = limit)
            val entries = mutableListOf<JournalEntry>()
            for (row in rows) {
                for (entry in verified(row.key, row.value).entries) {
                    if (entry.revision > after) entries.add(entry)
                    if (entries.size == limit) return entries
                }
            }
            return entries
        }

        private suspend fun firstArchivedFrame(after: Long): String? {
            if (after == 0L) return key(1)
            val last = database.getRange(archive, Frame::class, Frame.serializer(), descending = true, limit = 1)
                .singleOrNull() ?: return null
            if (verified(last.key, last.value).entries.last().revision <= after) return null
            var first = 1L
            var lastPossible = minOf(last.key.toLong(), after + 1)
            while (first < lastPossible) {
                val mid = first + (lastPossible - first) / 2
                val frame = database.getRange(
                    archive, Frame::class, Frame.serializer(), until = key(mid + 1),
                    descending = true, limit = 1
                ).singleOrNull()
                if (frame != null && verified(frame.key, frame.value).entries.last().revision > after) {
                    lastPossible = mid
                } else {
                    first = mid + 1
                }
            }
            return key(first)
        }

    }

    internal data class Restored(val snapshot: Snapshot, val checkpointed: Long)

    companion object {
        private const val ARCHIVED = "archived"
        private const val RETIRED = "retired"
        private const val PageSize = 128

        fun key(revision: Long) = revision.toString().padStart(19, '0')
    }
}
