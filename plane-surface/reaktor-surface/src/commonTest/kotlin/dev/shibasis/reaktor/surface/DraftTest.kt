package dev.shibasis.reaktor.surface

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DraftTest {
    @Test
    fun publishAdvancesRevisionMonotonically() {
        val draft = Draft("initial")
        assertEquals(Edit(0L, "initial"), draft.edits.value)

        val first = draft.publish("one")
        val second = draft.publish("two")

        assertEquals(Edit(1L, "one"), first)
        assertEquals(Edit(2L, "two"), second)
        assertEquals(second, draft.edits.value)
    }

    @Test
    fun replaceSucceedsOnlyOnMatchingRevision() {
        val draft = Draft("a")

        assertTrue(draft.replace(0L, "b"))
        assertEquals(Edit(1L, "b"), draft.edits.value)

        assertFalse(draft.replace(0L, "stale"))
        assertEquals(Edit(1L, "b"), draft.edits.value)

        assertTrue(draft.replace(1L, "c"))
        assertEquals(Edit(2L, "c"), draft.edits.value)
    }
}
