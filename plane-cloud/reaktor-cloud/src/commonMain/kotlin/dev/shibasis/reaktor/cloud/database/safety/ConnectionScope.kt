@file:OptIn(ExperimentalAtomicApi::class)

package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.AuthContext
import kotlinx.serialization.Serializable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Audit-safe identifiers only. The digest binds the exact operation without retaining SQL or parameters. */
@Serializable
data class LeaseOperation(
    val name: String,
    val correlationId: String,
    val caller: String,
    val bindingDigest: String,
) {
    init {
        require(name.isNotBlank() && correlationId.isNotBlank() && caller.isNotBlank())
        require(Regex("[0-9a-f]{64}").matches(bindingDigest))
    }
}

/** The context stays in process, including tenant, credential, session and delegation identity. */
class LeaseRequest(
    val who: AuthContext?,
    val store: StoreRef,
    val use: Use,
    val operation: LeaseOperation? = null,
)

class LeaseRefused(val reason: String) : IllegalStateException("Database lease refused ($reason)")

/** A single owner can release or revoke the lease. Recheck after loading credentials and before each dispatch. */
class ConnectionScope internal constructor(
    request: LeaseRequest,
    val lease: ConnectionLease,
    private val clockMillis: () -> Long,
    private val audit: (String) -> Unit,
) : AutoCloseable {
    private val owner = AtomicReference<LeaseRequest?>(request)

    fun requireActive(request: LeaseRequest) {
        val bound = owner.load() ?: throw LeaseRefused("lease_closed")
        if (!lease.isActive(clockMillis())) {
            end("expired")
            throw LeaseRefused("lease_expired")
        }
        if (bound.who != request.who || bound.store != request.store ||
            bound.use != request.use || bound.operation != request.operation
        ) {
            audit("binding_mismatch")
            throw LeaseRefused("binding_mismatch")
        }
        if (owner.load() !== bound) throw LeaseRefused("lease_closed")
    }

    fun revoke() = end("revoked")

    override fun close() = end(if (lease.isActive(clockMillis())) "released" else "expired")

    private fun end(reason: String) {
        if (owner.exchange(null) == null) return
        lease.retire()
        audit(reason)
    }
}
