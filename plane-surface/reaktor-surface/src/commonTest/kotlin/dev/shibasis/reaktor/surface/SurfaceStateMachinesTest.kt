package dev.shibasis.reaktor.surface

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tla
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SurfaceStateMachinesTest {
    @Test
    fun tooltipToastAndMenuMachinesAreValidAndGenerateShortestPaths() {
        val tooltip = TooltipMachine.assertValid()
        for (phase in TooltipPhase.entries) {
            assertNotNull(tooltip.shortestPath(phase), "Expected path to TooltipPhase.$phase")
        }
        assertTrue(TooltipMachine.openElapsed.isTimed)
        assertTrue(TooltipMachine.closeElapsed.isTimed)
        assertTrue(TooltipMachine.tla("TooltipMachine").contains("MODULE TooltipMachine"))

        val toast = ToastMachine.assertValid()
        for (phase in ToastPhase.entries) {
            assertNotNull(toast.shortestPath(phase), "Expected path to ToastPhase.$phase")
        }
        assertFalse(ToastMachine.allows(ToastPhase.Idle, ToastPhase.Held))
        assertTrue(ToastMachine.expire.isTimed)
        assertTrue(ToastMachine.tla("ToastMachine").contains("MODULE ToastMachine"))

        val menu = MenuMachine.assertValid()
        for (phase in MenuPhase.entries) {
            assertNotNull(menu.shortestPath(phase), "Expected path to MenuPhase.$phase")
        }
        assertFalse(MenuMachine.allows(MenuPhase.Closed, MenuPhase.SubmenuOpen))
        assertEquals(listOf(MenuMachine.openSubmenu), menu.shortestPath(MenuPhase.SubmenuOpen)?.map { it.move })

        val disclosure = DisclosureMachine.assertValid()
        for (phase in DisclosurePhase.entries) {
            assertNotNull(disclosure.shortestPath(phase), "Expected path to DisclosurePhase.$phase")
        }
        assertTrue(DisclosureMachine.tla("DisclosureMachine").contains("MODULE DisclosureMachine"))

        val splitter = SplitterMachine.assertValid()
        for (phase in SplitterPhase.entries) {
            assertNotNull(splitter.shortestPath(phase), "Expected path to SplitterPhase.$phase")
        }
        assertFalse(SplitterMachine.allows(SplitterPhase.Collapsed, SplitterPhase.Resting))
        assertTrue(SplitterMachine.tla("SplitterMachine").contains("MODULE SplitterMachine"))
    }
}
