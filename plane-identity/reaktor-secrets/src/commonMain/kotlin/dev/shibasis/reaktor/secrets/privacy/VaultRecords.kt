package dev.shibasis.reaktor.secrets.privacy

import dev.shibasis.reaktor.secrets.DeviceVault
import dev.shibasis.reaktor.secrets.Secret
import dev.shibasis.reaktor.work.graph.Change
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.privacy.DeletionReceipt
import dev.shibasis.reaktor.work.graph.privacy.DigestTombstone
import dev.shibasis.reaktor.work.graph.privacy.PrivatePayload
import dev.shibasis.reaktor.work.graph.privacy.SealedPayload
import dev.shibasis.reaktor.work.graph.privacy.deletionReceipt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** The host binds the authenticated actor and grant before passing this capability to a reader. */
fun interface PayloadReader {
    suspend fun read(id: WorkId): Secret<ByteArray>?
}

/**
 * Engine-owned writer for one graph and its dedicated device vault. The vault supplies encryption at rest.
 * A fresh private salt makes even identical low-entropy values unlinkable from the journal alone.
 */
class VaultRecords(private val store: Store, private val vault: DeviceVault) {
    @OptIn(ExperimentalUuidApi::class)
    suspend fun seal(scope: WorkId, secret: Secret<ByteArray>): WorkId {
        val id = store.allocate()
        val envelope = secret.reveal { Uuid.random().toByteArray() + it }
        val digest = Hasher.SHA256.digest(envelope)
        val key = key(id, digest)
        try {
            vault.write(key, envelope)
            append(id, scope, digest, SealedPayload)
            return id
        } finally {
            envelope.fill(0)
            if ((store.snapshot()[id] as? Record)?.digest != digest) {
                withContext(NonCancellable) { vault.delete(key) }
            }
        }
    }

    fun reader(actor: WorkId, grant: WorkId, scope: WorkId): PayloadReader {
        val view = store.readView(actor, grant, scope)
        return PayloadReader { id ->
            val digest = view.sealedDigest(id) ?: return@PayloadReader null
            val envelope = vault.read(key(id, digest)) ?: return@PayloadReader null
            try {
                check(envelope.size >= SALT_BYTES && Hasher.SHA256.digest(envelope) == digest) {
                    "Private payload digest mismatch"
                }
                if (view.sealedDigest(id) != digest) return@PayloadReader null
                Secret(envelope.copyOfRange(SALT_BYTES, envelope.size))
            } finally {
                envelope.fill(0)
            }
        }
    }

    /** Retry after an interrupted delete or journal failure. A failed vault deletion never earns a receipt. */
    suspend fun redact(id: WorkId): DeletionReceipt {
        val before = store.snapshot()
        val record = before[id] as? Record
        require(record != null && record.payload == SealedPayload) { "Expected a sealed record" }
        val key = key(id, record.digest)
        val pending = "$key.pending"
        if (before.deletionReceipt(id) == null) prepareDeletion(key, pending, record.digest)
        vault.delete(key)
        vault.read(key)?.let { remaining ->
            remaining.fill(0)
            error("Vault retained the payload")
        }
        val receipt = store.snapshot().deletionReceipt(id) ?: publishDeletion(id, record)
        vault.delete(pending)
        return receipt
    }

    /** Only a vault that held the matching envelope may resume a deletion after a failed journal append. */
    private suspend fun prepareDeletion(key: String, pending: String, digest: String) {
        val envelope = vault.read(key)
        if (envelope == null) {
            check(vault.read(pending)?.contentEquals(digest.encodeToByteArray()) == true) {
                "Missing private payload"
            }
            return
        }
        try {
            check(Hasher.SHA256.digest(envelope) == digest) { "Private payload digest mismatch" }
        } finally {
            envelope.fill(0)
        }
        vault.write(pending, digest.encodeToByteArray())
    }

    private fun publishDeletion(id: WorkId, record: Record): DeletionReceipt {
        try {
            append(store.allocate(), record.scope, record.digest, DigestTombstone(id))
        } catch (failure: Refusal) {
            return store.snapshot().deletionReceipt(id) ?: throw failure
        }
        return checkNotNull(store.snapshot().deletionReceipt(id))
    }

    private fun append(id: WorkId, scope: WorkId, digest: String, payload: PrivatePayload) {
        val change = Change { view ->
            val record = Record(digest, Store.ENGINE, view.now, "", scope, payload)
            Patch(if (payload == SealedPayload) "seal" else "redact", mapOf(id to record))
        }
        val result = store.submit(Submission(Store.ENGINE, Store.ENGINE_GRANT, store.observedTime, change))
        if (result is Outcome.Refused) throw Refusal(result.witness)
    }

    private fun key(id: WorkId, digest: String) = "v3-payload-${id.slot}-$digest"

    private companion object {
        const val SALT_BYTES = 16
    }
}
