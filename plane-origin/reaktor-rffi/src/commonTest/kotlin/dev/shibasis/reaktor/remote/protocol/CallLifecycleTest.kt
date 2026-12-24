package dev.shibasis.reaktor.remote.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallLifecycleTest {
    @Test
    fun unaryCallsAndStreamsShareOneConcurrencyBudget() {
        val session = connected(maxStreams = 2)
        assertTrue(session.beginCall(1))
        assertNotNull(session.open(2))
        assertFalse(session.beginCall(3))
        assertNull(session.open(3))
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_BACKPRESSURED),
            session.receive(frame(RffiProtocol.KIND_ASK, 4)),
        )
        assertIs<SessionEvent.Frame>(session.receive(frame(RffiProtocol.KIND_ANSWER, 1)))
        assertTrue(session.beginCall(3))
    }

    @Test
    fun endReleasesStreamAndReplayedPeerIdsAreRejected() {
        val session = connected(maxStreams = 1)
        assertIs<SessionEvent.Frame>(session.receive(frame(RffiProtocol.KIND_OPEN, 1)))
        assertIs<SessionEvent.Frame>(session.receive(frame(RffiProtocol.KIND_END, 1)))
        assertIs<SessionEvent.Frame>(session.receive(frame(RffiProtocol.KIND_ASK, 2)))
        session.end(2)
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_BAD_FRAME),
            session.receive(frame(RffiProtocol.KIND_ASK, 2)),
        )
        assertEquals(SessionPhase.CLOSED, session.phase)
    }

    @Test
    fun unknownAnswersAndZeroCallIdsAreRejected() {
        val session = connected()
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_BAD_FRAME),
            session.receive(frame(RffiProtocol.KIND_ANSWER, 7)),
        )
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_BAD_FRAME),
            connected().receive(frame(RffiProtocol.KIND_OPEN, 0)),
        )
    }

    @Test
    fun goAwayWaitsForAcceptedInboundWorkAndKeepsItsLowestCutoff() {
        val session = connected()
        assertTrue(session.beginCall(1))
        assertIs<SessionEvent.Frame>(session.receive(frame(RffiProtocol.KIND_ASK, 2)))
        assertIs<SessionEvent.Draining>(session.receive(notice(1)))
        assertEquals(SessionEvent.Draining(GoAway(1, 200, 0)), session.receive(notice(9)))
        session.end(1)
        assertEquals(SessionPhase.DRAINING, session.phase)
        session.end(2)
        assertEquals(SessionPhase.CLOSED, session.phase)
    }

    @Test
    fun coalescedTrafficCannotBypassTransportAuthentication() {
        val session = RffiSession()
        session.start()
        val encoder = RffiFrameEncoder()
        val bytes = encoder.encode(RffiSession().start()) + encoder.encode(frame(RffiProtocol.KIND_ASK, 1))
        val events = session.feed(bytes)
        assertIs<SessionEvent.Authenticate>(events[0])
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_BAD_FRAME), events[1])
        assertEquals(SessionPhase.CLOSED, session.phase)
    }

    private fun connected(maxStreams: Int = 64): RffiSession {
        val hello = Hello(limits = SessionLimits(maxStreams = maxStreams))
        return RffiSession(hello).also {
            it.start()
            assertIs<SessionEvent.Authenticate>(it.receive(RffiSession(hello).start()))
            assertNull(it.authenticate(Authentication.Accepted(0)))
        }
    }

    private fun frame(kind: Int, callId: Int): RffiFrame = RffiFrame(RffiHeader(kind, 0, callId, 0, 0))

    private fun notice(lastCallId: Int): RffiFrame {
        val payload = GoAway(lastCallId, RffiProtocol.ERR_UNAVAILABLE, 0).encode()
        return RffiFrame(RffiHeader(RffiProtocol.KIND_GOAWAY, 0, 0, 0, payload.size), payload)
    }
}
