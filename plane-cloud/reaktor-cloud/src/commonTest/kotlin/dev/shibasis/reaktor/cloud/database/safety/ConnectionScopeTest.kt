package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ConnectionScopeTest {
    private var now = 100L
    private val broker = ConnectionBroker(clockMillis = { now })
    private val store = StoreRef("dev", "orders", StoreEngine.Postgres)
    private val operation = LeaseOperation("query", "run-1", "seat:reader", "a".repeat(64))
    private val identity = AuthContext(
        principal = PrincipalRef("reader", PrincipalKind.AGENT),
        appId = "console",
        tenantId = "tenant",
        audience = "databases",
        sessionId = "private-session",
        credentialId = "private-credential",
        method = AuthMethod.ACCESS_TOKEN,
        permissions = setOf(PermissionRef(name = store.requiredCapability(Use.Read))),
    )
    private val request = LeaseRequest(identity, store, Use.Read, operation)

    @Test
    fun scopeBindsIdentityStoreUseBranchAndOperationWithoutLoggingCredentials() {
        broker.open(request, 10).use { scope ->
            val other = identity.copy(principal = PrincipalRef("other", PrincipalKind.AGENT))
            val changes = listOf(
                LeaseRequest(identity.copy(tenantId = "other"), store, Use.Read, operation),
                LeaseRequest(other, store, Use.Read, operation),
                LeaseRequest(identity.copy(credentialId = "rotated"), store, Use.Read, operation),
                LeaseRequest(identity.copy(sessionId = "new"), store, Use.Read, operation),
                LeaseRequest(identity, store.copy(branchId = "review"), Use.Read, operation),
                LeaseRequest(identity, store.copy(engine = StoreEngine.D1), Use.Read, operation),
                LeaseRequest(identity, store, Use.Apply, operation),
                LeaseRequest(identity, store, Use.Read, operation.copy(correlationId = "other")),
            )
            changes.forEach { changed ->
                assertEquals("binding_mismatch", assertFailsWith<LeaseRefused> { scope.requireActive(changed) }.reason)
            }
            scope.requireActive(request)
        }
        val entries = broker.ledger.entries()
        assertTrue(entries.all { it.operation == operation })
        assertFalse("private-" in entries.toString())
        assertEquals("released", entries.last().reason)
    }

    @Test
    fun expiryIsExclusiveAndClockRollbackCannotReopenAnExpiredScope() {
        val scope = broker.open(request, 10)
        now = 109L
        scope.requireActive(request)
        now = 110L
        assertFalse(scope.lease.isActive(now))
        assertEquals("lease_expired", assertFailsWith<LeaseRefused> { scope.requireActive(request) }.reason)
        now = 101L
        assertFailsWith<LeaseRefused> { scope.requireActive(request) }
        scope.close()
        assertEquals(listOf("granted", "expired"), broker.ledger.entries().map { it.reason })
    }

    @Test
    fun revocationIsIdempotentAndCannotAffectAnotherOperationByTheSameOwner() {
        val first = broker.open(request, 10)
        val second = broker.open(request, 10)
        assertNotEquals(first.lease.leaseId, second.lease.leaseId)
        assertTrue(first.lease.isActive(now))
        assertFalse(first.lease.copy().isActive(now))
        first.revoke()
        assertFalse(first.lease.isActive(now))
        first.close()
        assertFailsWith<LeaseRefused> { first.requireActive(request) }
        second.use { it.requireActive(request) }
        assertFailsWith<LeaseRefused> { second.requireActive(request) }
        assertEquals(listOf("granted", "granted", "revoked", "released"), broker.ledger.entries().map { it.reason })
    }

    @Test
    fun providersOutsideTheFiveEngineMatrixCanOnlyInspect() {
        for (provider in InspectionProvider.entries) {
            val target = StoreRef("dev", "orders", engine = null, inspection = provider)
            val read = LeaseRequest(identity, target, Use.Read, operation)
            broker.open(read, 10).use { it.requireActive(read) }
            val write = LeaseRequest(identity, target, Use.Apply, operation)
            assertEquals("inspection_read_only", assertFailsWith<LeaseRefused> { broker.open(write, 10) }.reason)
        }
        assertFailsWith<IllegalArgumentException> { store.copy(inspection = InspectionProvider.Kv) }
        assertFailsWith<IllegalArgumentException> { store.copy(engine = null) }
    }

    @Test
    fun denialRetainsOperationContextEvenWhenLifetimeWouldOverflow() {
        now = Long.MAX_VALUE - 1
        assertFailsWith<LeaseRefused> { broker.open(request, 2) }
        assertEquals("ttl_out_of_bounds", broker.ledger.entries().single().reason)
        now = 1
        val denied = LeaseRequest(identity, store, Use.Admin, operation)
        assertFailsWith<LeaseRefused> { broker.open(denied, 1) }
        assertTrue(broker.ledger.entries().all { !it.allowed && it.operation == operation && it.leaseId == null })
    }
}
