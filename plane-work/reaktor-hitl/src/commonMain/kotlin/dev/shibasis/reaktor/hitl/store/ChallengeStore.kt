package dev.shibasis.reaktor.hitl.store

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.DatabaseEvent
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.WatchCursor
import dev.shibasis.reaktor.db.WatchInterrupted
import dev.shibasis.reaktor.db.WatchPage
import dev.shibasis.reaktor.db.core.KeyedGate
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer

@Serializable
data class EphemeralSecret(
    val challengeId: String,
    val code: String,
    val expiresAtMillis: Long,
)

data class ChallengeSnapshot(val cursor: WatchCursor, val challenges: List<Challenge>)

class RevisionConflict(val id: String, val expected: Long, val actual: Long) :
    IllegalStateException("Challenge $id revision conflict: expected $expected, actual $actual")

class ChallengeStore(
    private val database: ObjectDatabase,
    private val namespace: String = DEFAULT_NAMESPACE,
) {
    private val challengeBucket = "$namespace/challenges"
    private val secretBucket = "$namespace/ephemeral"
    private val challenges = database.store(challengeBucket)

    val wakes = ChallengeWakes(database, namespace)
    val due = ChallengeDue(database, namespace)

    suspend fun all(): List<Challenge> =
        database.getAll(challengeBucket, Challenge::class, serializer<Challenge>()).map { it.value }

    suspend fun find(id: String): Challenge? =
        database.get(challengeBucket, id, Challenge::class, serializer<Challenge>())?.value

    /** Imports an initial record. Live lifecycle transitions use [compareAndSet]. */
    suspend fun save(challenge: Challenge): Challenge = challenges.write(challenge.id, challenge).value

    /** Writes [challenge] only where nothing is stored; null when its id is already taken. */
    suspend fun insert(challenge: Challenge): Challenge? = challenge.takeIf {
        database.compareAndSet(challengeBucket, challenge.id, null, challenge, serializer<Challenge>())
    }

    /** Native CAS fences persistent writers; the shared ObjectStore serializes in-memory writers. */
    suspend fun compareAndSet(current: Challenge, expectedRevision: Long, updated: Challenge): Challenge {
        checkRevision(current, expectedRevision)
        require(current.id == updated.id && updated.revision == current.revision + 1)
        if (database is MemoryObjectDatabase) return replaceMemory(current, updated)
        val changed = database.compareAndSet(challengeBucket, current.id, current, updated, serializer<Challenge>())
        if (!changed) throw RevisionConflict(current.id, expectedRevision, find(current.id)?.revision ?: -1)
        return updated
    }

    private suspend fun replaceMemory(current: Challenge, updated: Challenge): Challenge =
        challenges.update<Challenge>(current.id) { latest ->
            checkRevision(latest, current.revision)
            if (latest != current) throw RevisionConflict(current.id, current.revision, latest.revision)
            updated
        }.value

    private fun checkRevision(current: Challenge, expectedRevision: Long) {
        if (current.revision != expectedRevision) {
            throw RevisionConflict(current.id, expectedRevision, current.revision)
        }
    }

    /**
     * The cursor is read before each snapshot, so a commit racing the read arrives as a change rather than a gap. A
     * compacted ring refreshes the snapshot; a closed or foreign one ends the watch with [WatchInterrupted].
     */
    fun watch(): Flow<List<Challenge>> = flow {
        while (true) {
            val from = database.watchCursor
            emit(all())
            database.watch(from).collect { page ->
                when (page) {
                    is WatchPage.Events -> if (page.records.any { changesChallenges(it.value) }) emit(all())
                    is WatchPage.Compacted -> Unit
                    is WatchPage.Unavailable -> throw WatchInterrupted(page)
                }
            }
        }
    }.distinctUntilChanged()

    /**
     * Each snapshot is current through its cursor. Resuming after a cursor this host issued skips the snapshot the
     * watcher already holds and emits again on the next change; a compacted, foreign or invalid cursor starts from a
     * fresh snapshot. A closed database ends the watch with [WatchInterrupted].
     */
    fun watchFrom(resumeAfter: WatchCursor? = null): Flow<ChallengeSnapshot> = flow {
        var position = resumeAfter ?: database.watchCursor.also { emit(ChallengeSnapshot(it, all())) }
        while (true) {
            var restart = false
            database.watch(position).collect { page ->
                when (page) {
                    is WatchPage.Events -> {
                        position = position.copy(sequence = page.records.last().sequence)
                        if (page.records.any { changesChallenges(it.value) }) emit(ChallengeSnapshot(position, all()))
                    }
                    is WatchPage.Compacted -> restart = true
                    is WatchPage.Unavailable -> {
                        if (page.reason == WatchPage.Reason.Closed) throw WatchInterrupted(page)
                        restart = true
                    }
                }
            }
            if (restart) position = database.watchCursor.also { emit(ChallengeSnapshot(it, all())) }
        }
    }

    private fun changesChallenges(event: DatabaseEvent): Boolean = when (event) {
        is DatabaseEvent.Put<*> -> event.storeName == challengeBucket
        is DatabaseEvent.Invalidated -> event.storeName == challengeBucket
        is DatabaseEvent.Delete -> event.storeName == challengeBucket
        is DatabaseEvent.Clear -> event.storeName == challengeBucket
        DatabaseEvent.ClearAll -> true
        is DatabaseEvent.Get, is DatabaseEvent.GetAll -> false
    }

    internal suspend fun <T> withBinding(source: ChallengeSource, block: suspend () -> T): T =
        bindings.withKey(BindingSlot(database, namespace, source.producer, source.sourceId), block)

    suspend fun saveSecret(secret: EphemeralSecret): EphemeralSecret =
        database.put(secretBucket, secret.challengeId, secret, serializer<EphemeralSecret>()).value

    suspend fun findSecret(challengeId: String): EphemeralSecret? =
        database.get(secretBucket, challengeId, EphemeralSecret::class, serializer<EphemeralSecret>())?.value

    suspend fun removeSecret(challengeId: String) {
        database.delete(secretBucket, challengeId)
    }

    suspend fun consumeSecret(challengeId: String, nowMillis: Long): EphemeralSecret? {
        if (database !is MemoryObjectDatabase) {
            val current = findSecret(challengeId)?.takeIf { it.expiresAtMillis > nowMillis } ?: return null
            val empty = current.copy(code = "", expiresAtMillis = 0)
            if (!database.compareAndSet(secretBucket, challengeId, current, empty, serializer<EphemeralSecret>())) {
                return null
            }
            removeSecret(challengeId)
            return current
        }
        var consumed: EphemeralSecret? = null
        val result = runCatchingCancellable {
            database.store(secretBucket).update<EphemeralSecret>(challengeId) { current ->
                if (current.expiresAtMillis <= nowMillis) return@update current
                consumed = current
                current.copy(code = "", expiresAtMillis = 0)
            }
        }
        result.getOrElse { error ->
            if (error is IllegalStateException && findSecret(challengeId) == null) return null
            throw error
        }
        if (consumed != null) removeSecret(challengeId)
        return consumed
    }

    suspend fun purgeExpiredSecrets(nowMillis: Long) {
        val secrets = database.getAll(secretBucket, EphemeralSecret::class, serializer<EphemeralSecret>())
        secrets
            .filter { it.value.expiresAtMillis <= nowMillis }
            .forEach { database.delete(secretBucket, it.value.challengeId) }
    }

    private data class BindingSlot(
        val database: ObjectDatabase,
        val namespace: String,
        val producer: String,
        val id: String,
    )

    companion object {
        const val DEFAULT_NAMESPACE = "reaktor/hitl"
        private val bindings = KeyedGate<BindingSlot>()
    }
}
