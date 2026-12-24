package dev.shibasis.reaktor.work.graph.hash

import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import okio.ByteString.Companion.toByteString

fun interface Hasher {
    fun digest(bytes: ByteArray): String

    companion object {
        val SHA256 = Hasher { it.toByteString().sha256().hex() }
    }
}

/** The revision of the first bad transition, including gaps and duplicate revisions. */
class Divergence(val sequence: Long, reason: String) :
    IllegalStateException("Journal divergence at $sequence — $reason")

internal fun JournalEntry.validateShape() {
    val ids = writes.map { it.id }.toSet()
    if (ids.size != writes.size || retired.any { it in ids } || retired.distinct().size != retired.size) {
        throw Divergence(revision, "ambiguous writes or removals")
    }
    if (observed.distinctBy { it.commitment }.size != observed.size || renewed.distinct().size != renewed.size) {
        throw Divergence(revision, "duplicate observations or renewals")
    }
    if (observed.any { it.predicates.distinct().size != it.predicates.size }) {
        throw Divergence(revision, "duplicate predicates")
    }
}

private fun JournalEntry.ordered() = copy(
    writes = writes.sortedBy { it.id.slot },
    observed = observed.sortedBy { it.commitment.slot }.map { row ->
        row.copy(predicates = row.predicates.sortedBy { it.index })
    },
    renewed = renewed.sortedBy { it.slot },
    retired = retired.sortedBy { it.slot },
)

/** A frame prefix commits to publication, sequence, predecessor and every mutation including index-only renewals. */
fun JournalEntry.seal(previous: String?, hasher: Hasher = Hasher.SHA256): JournalEntry {
    validateShape()
    val unsigned = ordered().copy(previous = previous, digest = null, format = 1)
    val bytes = WorkGraphJson.encodeToJsonElement(JournalEntry.serializer(), unsigned).canonical("transition")
    return unsigned.copy(digest = hasher.digest(bytes))
}

/** Format zero preserves the exact historical serialization. A missing modern seal is never legacy. */
fun JournalEntry.verify(previous: String?, hasher: Hasher = Hasher.SHA256) {
    validateShape()
    if (this.previous != previous) throw Divergence(revision, "wrong predecessor")
    when (format) {
        0 -> {
            if (digest == null && previous == null) return
            val original = WorkGraphJson.encodeToString(JournalEntry.serializer(), copy(digest = null))
            if (hasher.digest(original.encodeToByteArray()) != digest) throw Divergence(revision, "bad legacy hash")
        }
        1 -> if (seal(previous, hasher) != this) throw Divergence(revision, "bad seal or noncanonical rows")
        else -> throw Divergence(revision, "unsupported journal format")
    }
}
