package dev.shibasis.reaktor.remote.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTest {
    @Test
    fun authenticationAndBothHellosAreRequiredForTraffic() {
        val session = RffiSession()
        assertIs<SessionEvent.Authenticate>(session.receive(RffiSession().start()))
        assertEquals(SessionPhase.HELLO_RECEIVED, session.phase)
        assertNull(session.open(1))
        assertNull(session.authenticate(Authentication.Accepted(0)))
        assertEquals(SessionPhase.PEER_VERIFIED, session.phase)
        assertNull(session.open(1))
        session.start()
        assertEquals(SessionPhase.ACTIVE, session.phase)
        assertNotNull(session.open(1))
    }

    @Test
    fun helloNegotiatesIntersectionAndRejectsAuthAndContractDrift() {
        val contract = ServiceContract(2, 4)
        val local = Hello(contracts = listOf(contract))
        val peer = Hello(
            capabilities = Capability.GOAWAY or (1L shl 63), limits = SessionLimits(1024, 128, 3, 2),
            contracts = listOf(contract)
        )
        val active = connect(local, peer)
        assertEquals(Negotiated(0x0101, Capability.GOAWAY, peer.limits, 0), active.negotiated)
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_CONTRACT_DRIFT),
            RffiSession(local).receive(RffiSession(Hello()).start()),
        )
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_CONTRACT_DRIFT),
            RffiSession().receive(RffiSession(Hello(protocols = ProtocolRange(0x0100, 0x0100))).start()),
        )
        val pending = RffiSession()
        pending.receive(RffiSession().start())
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_UNAUTHORIZED),
            pending.authenticate(Authentication.Rejected),
        )
        assertEquals(SessionPhase.CLOSED, pending.phase)
    }

    @Test
    fun creditsAndStreamCountStayBounded() {
        val hello = Hello(limits = SessionLimits(streamWindowBytes = 12, streamWindowItems = 2, maxStreams = 1))
        val session = connect(hello, hello)
        val window = assertNotNull(session.open(1))
        assertNull(session.open(2))
        assertTrue(window.tryConsume(10))
        assertFalse(window.tryConsume(3))
        assertTrue(window.tryConsume(2))
        val partial = frame(RffiProtocol.KIND_CREDIT, callId = 1, payload = Credit(9).encode())
        assertIs<SessionEvent.Frame>(session.receive(partial))
        assertEquals(9, window.availableBytes)
        assertFalse(window.tryConsume(1))
        val grant = frame(RffiProtocol.KIND_CREDIT, callId = 1, payload = Credit(3).encode())
        assertIs<SessionEvent.Frame>(session.receive(grant))
        assertEquals(12, window.availableBytes)
        assertEquals(2, window.availableItems)
        assertTrue(window.tryConsume(0))
        assertEquals(11, window.availableBytes)
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_BAD_FRAME), session.receive(grant))
        assertEquals(SessionPhase.CLOSED, session.phase)
    }

    @Test
    fun goAwayFencesEpochAndDrainsOnlyAcceptedCalls() {
        val hello = Hello(epoch = 3)
        val session = connect(hello, hello)
        assertNotNull(session.open(1))
        assertNotNull(session.open(2))
        val notice = GoAway(1, RffiProtocol.ERR_UNAVAILABLE, 3)
        assertEquals(
            SessionEvent.Draining(notice),
            session.receive(frame(RffiProtocol.KIND_GOAWAY, payload = notice.encode())),
        )
        assertEquals(SessionPhase.DRAINING, session.phase)
        assertNull(session.open(3))
        session.end(1)
        assertEquals(SessionPhase.CLOSED, session.phase)
        val fenced = connect(hello, hello)
        val stale = frame(RffiProtocol.KIND_GOAWAY, payload = GoAway(0, RffiProtocol.OK, 2).encode())
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_FENCED), fenced.receive(stale))
        assertEquals(SessionPhase.FENCED, fenced.phase)
    }

    @Test
    fun verifiedEpochMustMatchBothHellosAndStrictlyAdvanceTheFence() {
        val fence = SessionEpochFence(initialEpoch = 3)
        assertFenced(pending(fence, 4, 3), verified = 4)
        assertFenced(pending(fence, 4, 3), verified = 3)
        assertFenced(pending(fence, 3, 3), verified = 3)
        assertFenced(pending(fence, 2, 2), verified = 2)

        val rejected = pending(fence, 20, 20)
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_UNAUTHORIZED),
            rejected.authenticate(Authentication.Rejected),
        )
        val earlier = pending(fence, 4, 4)
        assertNull(earlier.authenticate(Authentication.Accepted(4)))
        assertFenced(pending(fence, 4, 4), verified = 4)
        assertNull(pending(fence, 5, 5).authenticate(Authentication.Accepted(5)))
        val ask = frame(RffiProtocol.KIND_ASK, callId = 1, payload = byteArrayOf())
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_FENCED), earlier.receive(ask))
    }

    @Test
    fun epochFenceComparesUnsignedWireValues() {
        val fence = SessionEpochFence(initialEpoch = Long.MAX_VALUE)
        assertNull(pending(fence, Long.MIN_VALUE, Long.MIN_VALUE).authenticate(Authentication.Accepted(Long.MIN_VALUE)))
        assertFenced(pending(fence, Long.MAX_VALUE, Long.MAX_VALUE), verified = Long.MAX_VALUE)
    }

    @Test
    fun inboundItemsAreBoundedAndDrainingKeepsAcceptedAnswers() {
        val hello = Hello(limits = SessionLimits(streamWindowBytes = 3, streamWindowItems = 1))
        val session = connect(hello, hello)
        assertTrue(session.beginCall(1))
        val open = frame(RffiProtocol.KIND_OPEN, callId = 2, payload = byteArrayOf())
        assertIs<SessionEvent.Frame>(session.receive(open))
        val item = frame(RffiProtocol.KIND_ITEM, callId = 2, payload = byteArrayOf(1, 2, 3))
        assertIs<SessionEvent.Frame>(session.receive(item))
        assertEquals(Credit(3), session.acknowledgeReceived(2, bytes = 3))
        assertIs<SessionEvent.Frame>(session.receive(item))
        val notice = GoAway(1, RffiProtocol.ERR_UNAVAILABLE, 0)
        assertIs<SessionEvent.Draining>(session.receive(frame(RffiProtocol.KIND_GOAWAY, payload = notice.encode())))
        session.end(2)
        assertEquals(SessionPhase.DRAINING, session.phase)
        val answer = frame(RffiProtocol.KIND_ANSWER, callId = 1, payload = byteArrayOf())
        assertIs<SessionEvent.Frame>(session.receive(answer))
        assertEquals(SessionPhase.CLOSED, session.phase)

        val overloaded = connect(hello, hello)
        assertIs<SessionEvent.Frame>(overloaded.receive(open))
        assertIs<SessionEvent.Frame>(overloaded.receive(item))
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_BACKPRESSURED), overloaded.receive(item))
        assertEquals(SessionPhase.CLOSED, overloaded.phase)
    }

    @Test
    fun extensionsRequireTheirNegotiatedCapability() {
        val caps = Hello(capabilities = 0)
        val session = connect(caps, caps)
        val extended = RffiFrame(RffiHeader(RffiProtocol.KIND_ASK, RffiProtocol.FLAG_EXT, 1, 33, 0))
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_BAD_FRAME), session.receive(extended))
    }

    @Test
    fun transportCanAuthenticateBeforeDeliveringCoalescedApplicationData() {
        val session = RffiSession()
        val encoder = RffiFrameEncoder()
        session.start()
        val hello = encoder.encode(RffiSession().start())
        val ask = encoder.encode(frame(RffiProtocol.KIND_ASK, callId = 1, payload = byteArrayOf()))
        val events = buildList {
            session.feed(hello + ask) { event ->
                add(event)
                if (event is SessionEvent.Authenticate) session.authenticate(Authentication.Accepted(event.peer.epoch))
            }
        }
        assertIs<SessionEvent.Authenticate>(events[0])
        assertIs<SessionEvent.Frame>(events[1])
        assertEquals(SessionPhase.ACTIVE, session.phase)
    }

    @Test
    fun outboundGoAwayAnnouncesLastAcceptedCall() {
        val hello = Hello(epoch = 5, limits = SessionLimits(maxStreams = 1))
        val session = connect(hello, hello)
        val open = frame(RffiProtocol.KIND_OPEN, callId = 3, payload = byteArrayOf())
        assertIs<SessionEvent.Frame>(session.receive(open))
        val item = frame(RffiProtocol.KIND_ITEM, callId = 3, payload = byteArrayOf())
        assertIs<SessionEvent.Frame>(session.receive(item))
        assertEquals(Credit(1), session.acknowledgeReceived(3, bytes = 0))
        val excess = frame(RffiProtocol.KIND_ASK, callId = 4, payload = byteArrayOf())
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_BACKPRESSURED), session.receive(excess))
        val goAway = session.goAway(RffiProtocol.ERR_UNAVAILABLE)
        assertEquals(GoAway(3, RffiProtocol.ERR_UNAVAILABLE, 5), GoAway.decode(goAway.payload))
        assertEquals(SessionPhase.DRAINING, session.phase)
        session.end(3)
        assertEquals(SessionPhase.CLOSED, session.phase)
    }

    @Test
    fun generationAcceptsConcurrentPeersAndRetiresWithoutReadmission() {
        val fence = SessionEpochFence.generation(9)
        val first = pending(fence, 9, 9)
        val second = pending(fence, 9, 9)
        assertNull(first.authenticate(Authentication.Accepted(9)))
        assertNull(second.authenticate(Authentication.Accepted(9)))
        assertFenced(pending(fence, 8, 8), verified = 8)
        assertFenced(pending(fence, 10, 10), verified = 10)
        assertTrue(first.beginCall(1))
        assertTrue(second.beginCall(1))
        fence.retire()
        assertFalse(first.beginCall(2))
        assertFalse(second.beginCall(2))
        assertFenced(pending(fence, 9, 9), verified = 9)
    }

    @Test
    fun cancellationRequiresANegotiatedLiveCallAndAnEmptyControlBody() {
        val ask = frame(RffiProtocol.KIND_ASK, 1, byteArrayOf())
        val cancel = frame(RffiProtocol.KIND_CANCEL, 1, byteArrayOf())
        val rejected = SessionEvent.Rejected(RffiProtocol.ERR_BAD_FRAME)
        val active = connect(Hello(), Hello())
        assertIs<SessionEvent.Frame>(active.receive(ask))
        assertIs<SessionEvent.Frame>(active.receive(cancel))
        active.end(1)
        assertEquals(rejected, active.receive(cancel))
        val unsupported = connect(Hello(), Hello(capabilities = 0))
        assertIs<SessionEvent.Frame>(unsupported.receive(ask))
        assertEquals(rejected, unsupported.receive(cancel))
        val malformed = connect(Hello(), Hello())
        assertIs<SessionEvent.Frame>(malformed.receive(ask))
        assertEquals(rejected, malformed.receive(frame(RffiProtocol.KIND_CANCEL, 1, byteArrayOf(1))))
    }

    private fun connect(local: Hello, peer: Hello): RffiSession = RffiSession(local).also { session ->
        session.start()
        val hello = RffiFrameEncoder().encode(RffiSession(peer).start())
        assertIs<SessionEvent.Authenticate>(session.feed(hello).single())
        assertNull(session.authenticate(Authentication.Accepted(peer.epoch)))
        assertEquals(SessionPhase.ACTIVE, session.phase)
    }

    private fun pending(fence: SessionEpochFence, local: Long, remote: Long): RffiSession =
        RffiSession(Hello(epoch = local), fence).also {
            it.start()
            assertIs<SessionEvent.Authenticate>(it.receive(RffiSession(Hello(epoch = remote)).start()))
        }

    private fun assertFenced(session: RffiSession, verified: Long) {
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_FENCED),
            session.authenticate(Authentication.Accepted(verified)),
        )
        assertEquals(SessionPhase.FENCED, session.phase)
        assertFalse(session.beginCall(1))
    }

    private fun frame(kind: Int, callId: Int = 0, payload: ByteArray): RffiFrame =
        RffiFrame(RffiHeader(kind, 0, callId, 0, payload.size), payload)
}
