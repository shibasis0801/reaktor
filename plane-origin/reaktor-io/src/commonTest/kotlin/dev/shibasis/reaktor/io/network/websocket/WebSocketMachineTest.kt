package dev.shibasis.reaktor.io.network.websocket

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tla
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WebSocketMachineTest {
    @Test
    fun webSocketMachineIsValidAndForbidsDirectOpenFromIdle() {
        val exploration = WebSocketMachine.assertValid()
        for (phase in ConnectionPhase.entries) {
            assertNotNull(exploration.shortestPath(phase), "Expected path to ConnectionPhase.$phase")
        }
        assertFalse(WebSocketMachine.allows(ConnectionPhase.Idle, ConnectionPhase.Open))
        assertFalse(WebSocketMachine.allows(ConnectionPhase.Closed, ConnectionPhase.Open))
        assertTrue(WebSocketMachine.connectFailed.isTimed)
        assertTrue(WebSocketMachine.closed.isTimed)
        assertTrue(WebSocketMachine.tla("WebSocketMachine").contains("MODULE WebSocketMachine"))
    }
}
