@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.shibasis.reaktor.cloud.database.branches

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.cloud.database.safety.ConnectionBroker
import dev.shibasis.reaktor.cloud.database.safety.CopyOnWriteBranchScope
import dev.shibasis.reaktor.cloud.database.safety.LeaseRefused
import dev.shibasis.reaktor.cloud.database.safety.StoreEngine
import dev.shibasis.reaktor.cloud.database.safety.StoreRef
import dev.shibasis.reaktor.cloud.database.safety.Use
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmission
import dev.shibasis.reaktor.cloud.database.safety.WriteAuthority
import dev.shibasis.reaktor.cloud.database.safety.WriteEnvironment
import dev.shibasis.reaktor.cloud.database.safety.WritePlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RehearsalBranchTest {
    private val source = StoreRef("production", "orders", StoreEngine.Postgres)
    private val target = source.copy(branchId = "branch:review")
    private val request = ForkRequest(source, "review", WriteAdmission.digestOf("SELECT * FROM orders"))
    private val caller = AuthContext(
        principal = PrincipalRef("reviewer", PrincipalKind.AGENT),
        appId = "console",
        audience = "databases",
        method = AuthMethod.ACCESS_TOKEN,
        tenantId = "one",
        sessionId = "current",
        permissions = setOf(
            PermissionRef(name = source.requiredCapability(Use.Read)),
            PermissionRef(name = target.requiredCapability(Use.Plan)),
            PermissionRef(name = target.requiredCapability(Use.Apply)),
        ),
    )
    private val seed = Snapshot(2, listOf(listOf("private", null), listOf("private", "second")))
    private val edit = RowChange(0, listOf("replacement", null))

    private fun Connection.capture(): Snapshot = createStatement().use { statement ->
        statement.executeQuery("SELECT email, note FROM orders ORDER BY id").use { rows ->
            Snapshot(2, buildList { while (rows.next()) add(listOf(rows.getString(1), rows.getString(2))) })
        }
    }

    @Test
    fun sourceAndSiblingStayIndependentAndOnlyOpaqueValuesLeaveTheBranch() = runTest {
        val broker = ConnectionBroker()
        val forks = Rehearsals(this, broker)
        DriverManager.getConnection("jdbc:h2:mem:${UUID.randomUUID()}").use { db ->
            db.createStatement().use {
                it.execute("CREATE TABLE orders(id INT, email VARCHAR, note VARCHAR)")
                it.execute("INSERT INTO orders VALUES (1, 'private', NULL), (2, 'private', 'second')")
            }
            val first = forks.fork(caller, request) { db.capture() }
            val sibling = forks.fork(caller, request) { db.capture() }
            val original = first.read(caller)
            assertNull(original.getValue(0)[1])
            assertEquals(original.getValue(0)[0], original.getValue(1)[0])
            assertNotEquals(original, sibling.read(caller))
            val plan = first.plan(caller, edit)
            assertEquals(original, first.read(caller))
            assertFailsWith<IllegalStateException> { sibling.apply(caller, plan) }
            first.apply(caller, plan)
            assertFailsWith<IllegalStateException> { first.apply(caller, plan) }
            assertNotEquals(original[0], first.read(caller)[0])
            first.apply(caller, first.plan(caller, RowChange(1, null)))
            assertEquals(setOf(0), first.read(caller).keys)
            assertEquals(2, sibling.read(caller).size)
            assertEquals(seed.rows, db.capture().rows)
            val visible = listOf(original, first.read(caller), plan, broker.ledger.entries()).toString()
            assertFalse("private" in visible || "replacement" in visible || "second" in visible)
            first.close()
            sibling.close()
        }
    }

    @Test
    fun newPreviewSupersedesOldTicketsAndDetachedRowsCannotMutateTheOverlay() = runTest {
        val branch = Rehearsals(this, ConnectionBroker()).fork(caller, request) { seed }
        val discarded = branch.plan(caller, edit)
        val input = mutableListOf<String?>("third", null)
        val insert = branch.plan(caller, RowChange(2, input))
        input[1] = "changed"
        assertFailsWith<IllegalStateException> { branch.apply(caller, discarded) }
        branch.apply(caller, insert)
        val inserted = branch.read(caller).getValue(2)
        assertNull(inserted[1])
        assertNotEquals("third", inserted[0])
        (inserted as MutableList<String?>).clear()
        assertEquals(2, branch.read(caller).getValue(2).size)
        assertFailsWith<IllegalArgumentException> { branch.plan(caller, RowChange(3, listOf("short"))) }
        branch.close()
    }

    @Test
    fun destructionClearsTheBaseOverlayAndOutstandingPlanEvenWithoutAnotherAccess() = runTest {
        val clock = { testScheduler.currentTime }
        val broker = ConnectionBroker(clockMillis = clock)
        val branch = Rehearsals(this, broker, clock).fork(caller, request) { seed }
        branch.apply(caller, branch.plan(caller, edit))
        advanceTimeBy(CopyOnWriteBranchScope.MAX_TTL_MILLIS - 1)
        val finalPlan = branch.plan(caller, RowChange(1, null))
        assertEquals(branch.scope.expiresAtEpochMillis, finalPlan.expiresAtEpochMillis)
        assertFalse(branch.destroyed)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(branch.destroyed)
        assertFailsWith<LeaseRefused> { branch.read(caller) }
        assertFailsWith<LeaseRefused> { branch.apply(caller, finalPlan) }
        assertFailsWith<LeaseRefused> { branch.plan(caller, edit) }
    }

    @Test
    fun earlyCloseOwnerCancellationAndClockRollbackCannotRevivePlans() = runTest {
        var now = 1L
        val job = Job(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + job)
        val forks = Rehearsals(owner, ConnectionBroker(clockMillis = { now })) { now }
        val first = forks.fork(caller, request) { seed }
        val plan = first.plan(caller, edit)
        first.close()
        first.close()
        assertTrue(first.destroyed)
        val next = forks.fork(caller, request) { seed }
        next.plan(caller, edit)
        assertFailsWith<IllegalStateException> { next.apply(caller, plan) }
        now = next.scope.expiresAtEpochMillis
        assertFailsWith<LeaseRefused> { next.read(caller) }
        now = 1L
        assertTrue(next.destroyed)
        assertFailsWith<LeaseRefused> { next.read(caller) }
        val last = forks.fork(caller, request) { seed }
        job.cancel()
        runCurrent()
        assertTrue(last.destroyed)
    }

    @Test
    fun bothCapabilitiesAreRequiredBeforeCaptureAndSlowCaptureCannotPublish() = runTest {
        var now = 0L
        val broker = ConnectionBroker(clockMillis = { now })
        val forks = Rehearsals(this, broker) { now }
        for (capability in listOf(source.requiredCapability(Use.Read), target.requiredCapability(Use.Plan))) {
            val limited = caller.copy(permissions = setOf(PermissionRef(name = capability)))
            assertFailsWith<LeaseRefused> { forks.fork(limited, request) { error("Read before both grants") } }
        }
        val unsupported = source.copy(engine = StoreEngine.ClickHouse)
        assertFailsWith<IllegalArgumentException> {
            forks.fork(caller, ForkRequest(unsupported, "review", request.readDigest)) { error("Unsupported") }
        }
        assertFailsWith<LeaseRefused> {
            forks.fork(caller, request) {
                now += ConnectionBroker.DEFAULT_MAX_TTL_MILLIS
                seed
            }
        }
        assertEquals("expired", broker.ledger.entries().last().reason)
    }

    @Test
    fun freshBrokerGrantsCannotOverrideTheOwnerCeilingOrAuthorizeProduction() = runTest {
        var now = 1L
        val broker = ConnectionBroker(clockMillis = { now })
        val branch = Rehearsals(this, broker) { now }.fork(caller, request) { seed }
        val plan = branch.plan(caller, edit)
        val closed = buildJsonObject { put(CredentialCeiling.Claim, buildJsonObject {}) }
        val denied = listOf(
            caller.copy(tenantId = "other"),
            caller.copy(sessionId = "other"),
            caller.copy(credentialId = "rotated"),
            caller.copy(claims = closed),
            caller.copy(permissions = setOf(PermissionRef(name = source.requiredCapability(Use.Read)))),
        )
        denied.forEach { assertFailsWith<LeaseRefused> { branch.apply(it, plan) } }
        val required = setOf(source.requiredCapability(Use.Apply))
        assertNotNull(WriteAuthority.refusal(caller, required, WriteEnvironment.Production))
        now += WritePlan.MAX_EXPIRY_MILLIS
        assertFailsWith<IllegalStateException> { branch.apply(caller, plan) }
        branch.apply(caller, branch.plan(caller, edit))
        branch.close()
        assertTrue(broker.ledger.entries().filter { it.store == source }.all { it.use == Use.Read })
    }
}
