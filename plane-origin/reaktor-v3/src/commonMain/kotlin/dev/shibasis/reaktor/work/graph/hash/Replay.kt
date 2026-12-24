@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.hash

import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.privacy.validPrivateWrite
import dev.shibasis.reaktor.work.graph.renewals

private fun Snapshot.replayRow(
    entry: JournalEntry,
    hasher: Hasher,
    allowLegacyUnsigned: Boolean = false,
): Snapshot {
    if (entry.revision != sequence + 1) throw Divergence(sequence + 1, "found transition ${entry.revision}")
    val legacyUnsigned = allowLegacyUnsigned && entry.format == 0 && entry.digest == null && journalDigest == null
    if (!legacyUnsigned && entry.digest == null) {
        throw Divergence(entry.revision, "unsigned history requires explicit migration")
    }
    entry.verify(journalDigest, hasher)
    if (entry.format > 0 && entry.transition.at < (transition(sequence)?.at ?: 0L)) {
        throw Divergence(entry.revision, "time moved backwards")
    }
    if (entry.retired.any { (this[it] as? Record)?.payload != null }) {
        throw Divergence(entry.revision, "private history removed")
    }
    for ((id, value) in entry.writes) {
        val previous = this[id]
        if (previous is Uses && (previous.disposition != null || value !is Uses ||
                previous.copy(disposition = value.disposition) != value)
        ) throw Divergence(entry.revision, "reservation rewritten")
        if (value is Uses && value.disposition?.allocation?.conserves(value.amount) == false) {
            throw Divergence(entry.revision, "unbalanced settlement")
        }
        if (value is Record && value.payload != null &&
            !validPrivateWrite(id, value, entry.transition.actor, entry.transition.at, entry.writes.size)
        ) throw Divergence(entry.revision, "invalid private record")
        if ((value is Record || previous is Record) && previous != null && value != previous) {
            throw Divergence(entry.revision, "record rewritten")
        }
    }
    return apply(entry)
}

/** A supplied full prefix must independently reproduce the checkpoint. A tail must join its exact head. */
internal fun replayVerified(
    entries: Iterable<JournalEntry>,
    from: Snapshot,
    hasher: Hasher,
    allowLegacyUnsigned: Boolean = false,
    verify: (Snapshot, JournalEntry, Snapshot) -> Unit,
): Snapshot {
    val iterator = entries.iterator()
    if (!iterator.hasNext()) return from
    var entry = iterator.next()
    var at = if (entry.revision <= from.sequence) Store.genesis() else from
    while (true) {
        val previous = at
        at = previous.replayRow(entry, hasher, allowLegacyUnsigned)
        verify(previous, entry, at)
        if (at.sequence == from.sequence && at.digest() != from.digest()) {
            throw Divergence(at.sequence, "checkpoint differs from replay")
        }
        if (!iterator.hasNext()) break
        entry = iterator.next()
    }
    if (at.sequence < from.sequence) throw Divergence(at.sequence + 1, "incomplete checkpoint prefix")
    return at
}

/** Compare a replica to an independently retained stream, including a validly re-sealed fork or truncation. */
fun auditHistory(
    expected: Iterable<JournalEntry>,
    replica: Iterable<JournalEntry>,
    from: Snapshot = Store.genesis(),
): Snapshot {
    val reference = expected.iterator()
    val candidate = replica.iterator()
    var at = from
    while (reference.hasNext() && candidate.hasNext()) {
        val row = candidate.next()
        if (reference.next() != row) throw Divergence(at.sequence + 1, "different transition")
        at = at.replayRow(row, Hasher.SHA256)
    }
    if (reference.hasNext() || candidate.hasNext()) throw Divergence(at.sequence + 1, "different length")
    return at
}

/** Only the staged import boundary accepts a separate, wholly unsigned batch on a sealed destination. */
internal fun migrateHistory(
    base: Snapshot,
    entries: List<JournalEntry>,
    publication: Long?,
    hasher: Hasher,
): List<JournalEntry> {
    val unsigned = entries.all { it.format == 0 && it.digest == null }
    var source = if (unsigned) null else base.journalDigest
    var destination = base.journalDigest
    var time = base.transition(base.sequence)?.at ?: 0L
    return entries.mapIndexed { index, entry ->
        val next = base.sequence + index + 1
        if (entry.revision != next) throw Divergence(next, "non-contiguous import")
        if (!unsigned && entry.digest == null) throw Divergence(next, "mixed signed and unsigned history")
        entry.verify(source, hasher)
        source = entry.digest
        if (!unsigned && entry.transition.at < time) throw Divergence(next, "time moved backwards")
        time = maxOf(time, entry.transition.at)
        val frame = publication ?: (base.revision + index + 1).takeIf { base.revision != base.sequence }
        val transition = entry.transition.copy(publication = frame, at = time)
        entry.copy(transition = transition, renewed = entry.renewals().toList())
            .seal(destination, hasher).also { destination = it.digest }
    }
}
