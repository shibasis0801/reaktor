package dev.shibasis.reaktor.remote.lifecycle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenerationDrainTest {
    @Test
    fun tentativeDrainCanRollBackButRetirementCannotBeResumed() {
        val owner = GenerationDrain()
        assertTrue(owner.enter())
        owner.cutoff()
        assertFalse(owner.enter())
        assertEquals(1, owner.active)
        owner.resume()
        assertTrue(owner.enter())
        owner.retire()
        owner.resume()
        assertFalse(owner.enter())
        repeat(2) { owner.leave() }
        assertEquals(0, owner.active)
        assertFailsWith<IllegalStateException> { owner.leave() }
    }
}
