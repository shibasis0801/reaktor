package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Refusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MachineInstanceTest {
    private val lease = LeaseMachine()

    @Test
    fun anInstanceStartsInTheFirstEntryAndTakesOnlyOpenMoves() {
        val instance = MachineInstance(lease)
        assertEquals(LeasePhase.Idle, instance.state)
        assertTrue(instance.isOpen(lease.take))
        assertFalse(instance.isOpen(lease.renew))

        assertEquals(LeasePhase.Leased, instance.fire(lease.take))
        assertNull(instance.tryFire(lease.take))
        assertEquals(LeasePhase.Leased, instance.state)

        val refused = assertFailsWith<Refusal> { instance.fire(lease.probe) }
        assertEquals(Clause.VALIDITY, refused.witness.clause)
        assertEquals(LeasePhase.Leased, instance.state)
    }

    @Test
    fun everyMoveIsCountedSoASelfLoopIsANewPosition() {
        val instance = MachineInstance(lease)
        instance.fire(lease.take)
        val before = instance.position.value
        assertEquals(LeasePhase.Leased, instance.fire(lease.renew))
        val after = instance.position.value
        assertEquals(before.state, after.state)
        assertEquals(before.taken + 1, after.taken)
        assertSame(lease.renew, after.by)
    }

    @Test
    fun aChoiceNeedsAnAllowedBranch() {
        val instance = MachineInstance.resume(lease, LeasePhase.Probing)
        assertNull(instance.tryFire(lease.settle, LeasePhase.Leased))
        assertFailsWith<Refusal> { instance.fire(lease.settle, LeasePhase.Expired) }
        assertEquals(LeasePhase.Released, instance.fire(lease.settle, LeasePhase.Released))
        assertTrue(instance.isFinished)
    }

    @Test
    fun aStalePositionCannotMoveALaterVisit() {
        val instance = MachineInstance(lease)
        instance.fire(lease.take)
        val armed = instance.position.value
        instance.fire(lease.renew)

        assertFalse(instance.fireFrom(armed, lease.lapse, LeasePhase.Expired))
        assertEquals(LeasePhase.Leased, instance.state)

        val current = instance.position.value
        assertFalse(instance.fireFrom(current, lease.lapse, LeasePhase.Released), "an edge the move lacks")
        assertTrue(instance.fireFrom(current, lease.lapse, LeasePhase.Expired))
        assertEquals(LeasePhase.Expired, instance.state)
    }

    @Test
    fun aNewCaseMustStartInAnEntryStateButAResumedOneMayNot() {
        assertFailsWith<IllegalArgumentException> { MachineInstance(lease, LeasePhase.Leased) }
        val resumed = MachineInstance.resume(lease, LeasePhase.Expired, taken = 7)
        assertEquals(LeasePhase.Expired, resumed.state)
        assertEquals(7L, resumed.position.value.taken)
        assertEquals(LeasePhase.Probing, resumed.fire(lease.probe))
    }

    @Test
    fun compilationHappensOnceAndAllViewsShareIt() {
        val fresh = LeaseMachine()
        val table = fresh.table
        assertSame(table, fresh.table)
        assertEquals(fresh.allMoves().map { it.name }, table.moveNames.toList())
        assertSame(fresh.take, fresh.move("take"))
        assertEquals(listOf(fresh.take, fresh.release), fresh.moves(LeasePhase.Idle))
    }
}
