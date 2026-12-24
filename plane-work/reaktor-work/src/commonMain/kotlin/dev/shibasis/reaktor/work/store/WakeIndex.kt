package dev.shibasis.reaktor.work.store

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.UnreadableObjectException
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.WorkScope
import kotlinx.serialization.builtins.serializer

/** Only the run owns its deadline. Obsolete index keys can safely outlive a crash or a concurrent projector. */
internal class WakeIndex(
    private val database: ObjectDatabase,
    private val load: suspend (WorkScope, String) -> RunRecord?,
) {
    suspend fun ready(scope: WorkScope): Boolean = try {
        database.get(store(scope), MARKER, String::class, String.serializer())?.value == MARKER
    } catch (_: UnreadableObjectException) {
        false
    }

    suspend fun markReady(scope: WorkScope) {
        database.put(store(scope), MARKER, MARKER, String.serializer())
    }

    suspend fun offer(record: RunRecord) {
        val at = record.nextWakeAtMillis ?: return
        if (record.open) {
            database.put(store(record.scope), record.key(at), record.id, String.serializer())
        }
    }

    suspend fun read(scope: WorkScope, through: Long, limit: Int): List<RunRecord> {
        val result = mutableListOf<RunRecord>()
        val until = if (through == Long.MAX_VALUE) null else prefix(through + 1)
        var after: String? = null
        while (result.size < limit) {
            val count = if (after == null) limit else maxOf(32, limit - result.size + 1)
            val obsolete = mutableListOf<String>()
            val rows = database.getRange(
                store(scope), String::class, String.serializer(), after ?: prefix(Long.MIN_VALUE), until, count,
            )
            for (row in rows) {
                if (row.key == after) continue
                val record = load(scope, row.value)
                if (record != null && record.matches(row.key)) {
                    result += record
                    if (result.size == limit) break
                } else {
                    obsolete += row.key
                }
            }
            if (obsolete.isNotEmpty()) database.deleteAll(store(scope), obsolete)
            if (rows.size < count) break
            after = rows.last().key
        }
        return result
    }

    private fun RunRecord.matches(candidate: String): Boolean =
        open && nextWakeAtMillis != null && candidate == key(nextWakeAtMillis)

    // A stale reader must never delete a newer revision that restored the same deadline.
    private fun RunRecord.key(at: Long) = prefix(at) + id + "\u0001" + revision

    private fun store(scope: WorkScope) = "__reaktor_work_due_by_time:${scope.key}"

    private fun prefix(at: Long) = (at xor Long.MIN_VALUE).toULong().toString().padStart(20, '0') + ":"
}

private const val MARKER = "!ready"
