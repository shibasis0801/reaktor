package dev.shibasis.reaktor.surface

import kotlin.test.Test
import kotlin.test.assertEquals

class OneOfKernelTest {
    @Test
    fun selectingActiveKeyIsIgnoredByDefault() {
        val properties = OneOfProperties(selected = "a")
        val same = OneOfKernel.reduce(properties, OneOfState(), Choose("a", 1))
        assertEquals(1, same.state.lastChoice)
        assertEquals(emptyList(), same.events)
        assertEquals(emptyList(), same.cues)
        val other = OneOfKernel.reduce(properties, same.state, Choose("b", 2))
        assertEquals(2, other.state.lastChoice)
        assertEquals(listOf(Chosen("b")), other.events)
        assertEquals(listOf(FeedbackCue.Selection), other.cues)
    }

    @Test
    fun allowDeselectEmitsSelectionWhenChoosingActiveKeyAgain() {
        val properties = OneOfProperties(selected = "a", allowDeselect = true)
        val deselected = OneOfKernel.reduce(properties, OneOfState(), Choose("a", 1))
        assertEquals(1, deselected.state.lastChoice)
        assertEquals(listOf(Chosen("a")), deselected.events)
        assertEquals(listOf(FeedbackCue.Selection), deselected.cues)
        val switched = OneOfKernel.reduce(properties, deselected.state, Choose("b", 2))
        assertEquals(listOf(Chosen("b")), switched.events)
        assertEquals(listOf(FeedbackCue.Selection), switched.cues)
    }

    @Test
    fun disabledAndStaleSequencesAreIgnoredEvenWhenAllowDeselectIsTrue() {
        val disabled = OneOfKernel.reduce(OneOfProperties(selected = "a", enabled = false, allowDeselect = true), OneOfState(), Choose("a", 1))
        assertEquals(emptyList(), disabled.events)
        assertEquals(emptyList(), disabled.cues)
        val stale = OneOfKernel.reduce(OneOfProperties(selected = "a", allowDeselect = true), OneOfState(lastChoice = 5), Choose("a", 5))
        assertEquals(emptyList(), stale.events)
        assertEquals(emptyList(), stale.cues)
    }
}
