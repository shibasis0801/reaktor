package dev.shibasis.reaktor.tooling.operation.replay

import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.tooling.mcp.McpReplayFiles
import dev.shibasis.reaktor.tooling.mcp.McpReplayRecord
import dev.shibasis.reaktor.tooling.mcp.door.ResultGate
import dev.shibasis.reaktor.tooling.mcp.replayDigest
import dev.shibasis.reaktor.tooling.operation.CallReplays
import dev.shibasis.reaktor.tooling.operation.OperationJson
import dev.shibasis.reaktor.tooling.operation.Outcome
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.jsonObject

/** Shared between successive owners. Only the process that creates the claim may publish the terminal answer. */
internal class MutationJournal(
    directory: Path,
    private val retentionMillis: Long = DEFAULT_RETENTION_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val files = McpReplayFiles(directory)
    private val lastBucketExpireAt = ConcurrentHashMap<String, Long>()

    private class Address(key: CallReplays.Key) {
        private val caller = OperationJson.encodeToString(
            dev.shibasis.reaktor.tooling.CallCaller.serializer(), key.caller,
        )
        val name = replayDigest("$caller\n${key.requestId}")
        // Distribute receipts across 256 buckets per principal. Never evict an unresolved claim.
        val bucket = UUID.nameUUIDFromBytes((caller + name.take(2)).encodeToByteArray()).toString()
    }

    fun lookup(key: CallReplays.Key, digest: String): Outcome? {
        val address = Address(key)
        return files.read(address.bucket, address.name)?.resolve(digest)
    }

    fun claim(key: CallReplays.Key, digest: String): Outcome? {
        val address = Address(key)
        maybeExpireBucket(address.bucket)
        val record = try {
            files.reserve(address.bucket, address.name, McpReplayRecord(digest))
        } catch (full: Unavailable) {
            val expired = runCatching { files.expireAndCount(address.bucket, clock() - retentionMillis) }.getOrDefault(0)
            if (expired > 0) {
                files.reserve(address.bucket, address.name, McpReplayRecord(digest))
            } else {
                throw full
            }
        }
        return record?.resolve(digest)
    }

    fun expire(beforeMillis: Long = clock() - retentionMillis): Int = files.expireAll(beforeMillis)

    private fun maybeExpireBucket(bucket: String) {
        val now = clock()
        val last = lastBucketExpireAt[bucket]
        if (last != null && now - last < EXPIRE_THROTTLE_MILLIS) return
        val claimed = if (last == null) {
            lastBucketExpireAt.putIfAbsent(bucket, now) == null
        } else {
            lastBucketExpireAt.replace(bucket, last, now)
        }
        if (!claimed) return
        runCatching { files.expireAndCount(bucket, now - retentionMillis) }
    }

    fun publish(key: CallReplays.Key, digest: String, outcome: Outcome) {
        val address = Address(key)
        val value = OperationJson.encodeToJsonElement(Outcome.serializer(), outcome).jsonObject
        val gated = ResultGate.apply(value, 2 * 1024 * 1024)
        val omit = gated.truncated || gated.redactions > 0 || gated.result != value
        val record = McpReplayRecord(digest, complete = true, answer = value.takeUnless { omit }, answerOmitted = omit)
        files.write(address.bucket, address.name, record)
    }

    private fun McpReplayRecord.resolve(expected: String): Outcome = when {
        fingerprint != expected -> Outcome.Failed("Request id already used for a different call.", "invalid-arguments")
        !complete -> uncertain("The previous owner did not confirm the outcome.")
        answerOmitted || answer == null -> uncertain("The call finished but its answer cannot be replayed.")
        else -> OperationJson.decodeFromJsonElement(Outcome.serializer(), answer)
    }

    companion object {
        const val DEFAULT_RETENTION_MILLIS: Long = 24L * 60L * 60L * 1000L
        private const val EXPIRE_THROTTLE_MILLIS: Long = 5L * 60L * 1000L

        fun uncertain(reason: String) = Outcome.Failed("$reason Inspect the run before retrying.", "outcome-unknown")
    }
}
