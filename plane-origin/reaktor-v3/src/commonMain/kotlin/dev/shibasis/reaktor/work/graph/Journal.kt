@file:OptIn(ExperimentalAtomicApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.hash.JournalFrame
import dev.shibasis.reaktor.work.graph.hash.root
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Write")
data class Write(val id: WorkId, val element: Element)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Observed")
data class Observed(val commitment: WorkId, val predicates: List<Predicate>)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Cell")
data class Cell<T>(val index: Int, val value: T)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.JournalEntry")
data class JournalEntry(
    val transition: Transition,
    val writes: List<Write>,
    val observed: List<Observed> = emptyList(),
    val key: WorkId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val retired: List<WorkId> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val renewed: List<WorkId> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val previous: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val digest: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val format: Int = 0,
) {
    val revision: Long get() = transition.revision
}

internal val legacyRenewals = setOf("commit", "activate", "report", "amend", "contract", "heartbeat")

internal fun JournalEntry.renewals(): Set<WorkId> {
    if (format == 0 && transition.verb in legacyRenewals) return renewed.toSet() + listOfNotNull(transition.commitment)
    return renewed.toSet()
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.SnapshotImage")
data class SnapshotImage(
    val revision: Long,
    val elements: List<Write>,
    val created: List<Cell<Long>>,
    val written: List<Cell<Long>>,
    val leases: List<Cell<WorkId>>,
    val guards: List<Cell<List<WorkId>>>,
    val observed: List<Cell<List<Predicate>>>,
    val holds: List<Cell<List<WorkId>>>,
    val delegations: List<Cell<List<WorkId>>>,
    val incidence: List<Cell<List<WorkId>>>,
    val keys: List<Cell<Long>>,
    val history: List<Transition>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val sequence: Long = revision,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val highWater: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val activity: List<Cell<Long>>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val revoked: List<Cell<Long>>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val progress: List<Cell<CommitmentHistory>>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val creators: List<Cell<WorkId>>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val journalDigest: String? = null,
)

val WorkGraphJson = Json { encodeDefaults = true }

fun Snapshot.digest(): String = image().root()

interface Journal {
    val hasher: Hasher get() = Hasher.SHA256
    fun append(entry: JournalEntry)
}

@InternalV3Api
class StagedJournal(val publication: Long? = null) : Journal {
    val entries = ArrayList<JournalEntry>()
    var refusal: Witness? = null
        private set

    fun record(outcome: Outcome): Outcome {
        if (publication != null && outcome is Outcome.Refused && refusal == null) refusal = outcome.witness
        return outcome
    }

    override fun append(entry: JournalEntry) {
        entries.add(entry)
    }

    fun frame(base: Snapshot): JournalFrame {
        check(refusal == null) { "A refused publication cannot be sealed" }
        return JournalFrame.bind(base, entries)
    }

    internal fun restore(size: Int, previousRefusal: Witness?) {
        while (entries.size > size) entries.removeAt(entries.lastIndex)
        refusal = previousRefusal
    }
}

private class Ordered(val last: Long, val flushed: List<JournalEntry> = persistentListOf(), val pending: Map<Long, JournalEntry> = emptyMap()) {
    fun add(entry: JournalEntry): Ordered {
        if (entry.revision <= last || entry.revision in pending) return this
        val waiting = HashMap(pending).also { it[entry.revision] = entry }
        val ready = ArrayList<JournalEntry>()
        var next = last
        while (true) {
            ready += waiting.remove(next + 1) ?: break
            next++
        }
        return Ordered(next, if (ready.isEmpty()) flushed else flushed.toPersistentList().addAll(ready), waiting)
    }
}

class MemoryJournal(after: Long = 0) : Journal {
    private val state = AtomicReference(Ordered(after))

    override fun append(entry: JournalEntry) = state.update { it.add(entry) }

    fun entries(): List<JournalEntry> = state.load().flushed
}
