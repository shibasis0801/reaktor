package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval.State
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ApprovalLifecycleTest {
    @Test
    fun everyMoveHasTheExpectedOutcomeFromEveryState() {
        ApprovalLifecycle.assertValid()
        val transitions = mapOf(
            ApprovalLifecycle.approve to mapOf(State.Pending to State.Approved),
            ApprovalLifecycle.use to mapOf(State.Approved to State.Used),
            ApprovalLifecycle.deny to mapOf(State.Pending to State.Denied, State.Approved to State.Denied),
            ApprovalLifecycle.expire to mapOf(State.Pending to State.Expired, State.Approved to State.Expired),
        )
        for ((move, expected) in transitions) {
            for (state in State.entries) {
                assertEquals(expected[state], ApprovalLifecycle.next(state, move), "$state / ${move.name}")
            }
        }
    }

    @Test
    fun approvalsCanOnlyBeUsedOnceWithinTheirLifetime() {
        val pending = DoorApproval(
            "approval", "binding", provider = "local", call = "task.run", effect = SafetyClass.SourceWrite,
            arguments = JsonObject(emptyMap()), requestedAtEpochMillis = 10, expiresAtEpochMillis = 20,
        )
        assertFailsWith<IllegalArgumentException> { pending.advance(ApprovalLifecycle.approve, 9) }
        val approved = pending.advance(ApprovalLifecycle.approve, 10)
        val used = approved.advance(ApprovalLifecycle.use, 19)
        assertEquals(State.Used, used.state)
        assertFailsWith<IllegalArgumentException> { used.advance(ApprovalLifecycle.use, 19) }
        assertFailsWith<IllegalArgumentException> { approved.advance(ApprovalLifecycle.expire, 19) }
        assertFailsWith<IllegalArgumentException> { approved.advance(ApprovalLifecycle.use, 20) }
        assertEquals(State.Expired, approved.advance(ApprovalLifecycle.expire, 20).state)
    }
}
