package dev.shibasis.reaktor.db.migration

import dev.shibasis.reaktor.db.DatabaseEvent
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.RawObject
import dev.shibasis.reaktor.db.utf8Compare
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/** The target owns a dedicated namespace. Null changes are tombstones. */
interface WatchedRows {
    suspend fun read(kind: String, key: String): RawObject?
    suspend fun rows(kind: String): List<RawObject>
    suspend fun apply(kind: String, changes: Map<String, RawObject?>)
}

@Serializable
data class KindDigest(val kind: String, val count: Int, val sha256: String)

@Serializable
data class ReleaseProof(val release: Long, val inventory: List<KindDigest>)

private fun digest(kind: String, rows: List<RawObject>): KindDigest {
    val sha = MessageDigest.getInstance("SHA-256")
    for (row in rows.sortedWith { a, b -> utf8Compare(a.key, b.key) }) {
        check(row.storeName == kind)
        sha.update(Json.encodeToString(RawObject.serializer(), row).encodeToByteArray())
        sha.update(10.toByte())
    }
    return KindDigest(kind, rows.size, sha.digest().joinToString("") { "%02x".format(it) })
}

suspend fun ObjectDatabase.inventory(): List<KindDigest> =
    exportRaw().groupBy { it.storeName }.toSortedMap().map { (kind, rows) -> digest(kind, rows) }

/**
 * The source remains authoritative throughout expansion. Serialize callbacks and reread committed rows under
 * the gate so a delayed notification cannot resurrect a deleted key. A failed shadow write blocks contraction
 * without turning a committed source write into a reported failure. Rollback leaves both copies intact.
 */
class StoreCutover(
    private val source: ObjectDatabase,
    kinds: Set<String>,
    migrationId: String,
    openTarget: () -> WatchedRows,
) {
    private val selected = kinds.toSortedSet()
    private val target by lazy(openTarget)
    private val gate = Mutex()
    private val observe: suspend (DatabaseEvent) -> Unit = ::changed
    private val proofs = "migration/releases/$migrationId"

    @Volatile
    var failure: Exception? = null
        private set

    init {
        require(migrationId.isNotBlank() && selected.isNotEmpty() && selected.none { it.startsWith("migration/") })
    }

    suspend fun start(repair: Boolean = false): List<KindDigest> = gate.withLock {
        check(source.migration.compareAndSet(null, observe)) { "A migration already owns this database" }
        try {
            for (kind in selected) copy(kind, repair)
            verify().also { failure = null }
        } catch (error: Throwable) {
            source.migration.compareAndSet(observe, null)
            throw error
        }
    }

    suspend fun rollback() = gate.withLock {
        check(source.migration.compareAndSet(observe, null)) { "Migration is not active" }
    }

    suspend fun reconcile(): List<KindDigest> = gate.withLock { verify() }

    /** Only the explicitly selected replica kinds can be replaced. Never repair the source from a shadow. */
    suspend fun repair(): List<KindDigest> = gate.withLock {
        check(source.migration.value === observe)
        for (kind in selected) copy(kind, repair = true)
        verify().also { failure = null }
    }

    suspend fun recordRelease(release: Long): ReleaseProof = gate.withLock {
        require(release > 0)
        check(failure == null) { "Repair migration drift before recording a release" }
        val proof = ReleaseProof(release, verify())
        source.put(proofs, release.toString(), proof, ReleaseProof.serializer())
        proof
    }

    /** A fresh comparison and two distinct releases of this exact migration and kind set are mandatory. */
    suspend fun canContract(): Boolean = gate.withLock {
        if (source.migration.value !== observe || failure != null) return@withLock false
        try {
            verify()
        } catch (error: IllegalStateException) {
            failure = error
            return@withLock false
        }
        source.getAll(proofs, ReleaseProof::class, ReleaseProof.serializer())
            .filter { it.value.release > 0 && it.key == it.value.release.toString() }
            .filter { it.value.inventory.map(KindDigest::kind) == selected.toList() }
            .map { it.value.release }.distinct().size >= 2
    }

    private suspend fun verify(): List<KindDigest> {
        check(source.migration.value === observe)
        return selected.map { compare(it) }
    }

    private suspend fun compare(kind: String): KindDigest {
        val expected = digest(kind, source.exportRaw(kind))
        val actual = digest(kind, target.rows(kind))
        check(expected == actual) { "Migration mismatch for $kind: $expected vs $actual" }
        return expected
    }

    private suspend fun copy(kind: String, repair: Boolean) {
        val rows = source.exportRaw(kind).associateBy { it.key }
        val shadow = target.rows(kind).associateBy { it.key }
        val changes = (rows.keys + shadow.keys).filter { rows[it] != shadow[it] }
        check(repair || changes.none { it in shadow }) { "Existing replica diverged for $kind" }
        for (batch in changes.chunked(256)) target.apply(kind, batch.associateWith { rows[it] })
    }

    private suspend fun changed(event: DatabaseEvent) {
        val kind = when (event) {
            is DatabaseEvent.Put<*> -> event.storeName
            is DatabaseEvent.Invalidated -> event.storeName
            is DatabaseEvent.Get -> event.storeName
            is DatabaseEvent.Delete -> event.storeName
            is DatabaseEvent.Clear -> event.storeName
            is DatabaseEvent.GetAll -> event.storeName
            DatabaseEvent.ClearAll -> null
        }
        if (kind != null && kind !in selected) return
        withContext(NonCancellable) {
            gate.withLock {
                if (source.migration.value !== observe) return@withLock
                try {
                    mirror(event)
                } catch (error: Exception) {
                    failure = error
                }
            }
        }
    }

    private suspend fun mirror(event: DatabaseEvent) {
        when (event) {
            is DatabaseEvent.Put<*> -> copyKey(event.storeName, event.key)
            is DatabaseEvent.Invalidated -> copyKey(event.storeName, event.key)
            is DatabaseEvent.Delete -> copyKey(event.storeName, event.key)
            is DatabaseEvent.Clear -> copy(event.storeName, repair = true)
            DatabaseEvent.ClearAll -> selected.forEach { copy(it, repair = true) }
            is DatabaseEvent.GetAll -> compare(event.storeName)
            is DatabaseEvent.Get -> {
                check(target.read(event.storeName, event.key) == source.exportOne(event.storeName, event.key)) {
                    "Migration read mismatch for ${event.storeName}/${event.key}"
                }
            }
        }
    }

    private suspend fun copyKey(kind: String, key: String) {
        target.apply(kind, mapOf(key to source.exportOne(kind, key)))
    }
}
