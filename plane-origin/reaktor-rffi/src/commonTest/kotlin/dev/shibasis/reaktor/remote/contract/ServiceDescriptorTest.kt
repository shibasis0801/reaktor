package dev.shibasis.reaktor.remote.contract

import dev.shibasis.reaktor.remote.protocol.AuthScheme
import dev.shibasis.reaktor.remote.protocol.Authentication
import dev.shibasis.reaktor.remote.protocol.Hello
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.RffiSession
import dev.shibasis.reaktor.remote.protocol.ServiceContract
import dev.shibasis.reaktor.remote.protocol.SessionEpochFence
import dev.shibasis.reaktor.remote.protocol.SessionEvent
import dev.shibasis.reaktor.remote.protocol.SessionLimits
import dev.shibasis.reaktor.remote.protocol.SessionPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class ServiceDescriptorTest {
    private val service = GeneratedBinding.descriptor
    private val op = GeneratedBinding.Op_echo.toInt()
    private val echo = service.operation(op)
    private val pair = ServiceContract(GeneratedBinding.ServiceHash.toLong(), GeneratedBinding.ContractHash.toLong())

    @Test
    fun canonicalIdentityIsIndependentOfOrderAndCommitsAllOperationMetadata() {
        assertEquals(pair, service.contract)
        assertEquals(service.canonical, ServiceDescriptor.parse(service.canonical).canonical)
        assertEquals(pair, ServiceDescriptor(service.service, service.version, service.operations.reversed()).contract)
        assertEquals(0x76c57594, service.operationId("空"))
        val changes = listOf(
            echo.copy(kind = OperationKind.BidiStream),
            echo.copy(request = echo.request.copy(digest = -1L)),
            echo.copy(response = echo.response.copy(format = 7)),
            echo.copy(semantics = echo.semantics.copy(effect = "SourceWrite")),
            echo.copy(semantics = echo.semantics.copy(idempotency = "Keyed")),
            echo.copy(semantics = echo.semantics.copy(requiredCapabilities = Long.MIN_VALUE)),
        )
        for (change in changes) {
            val changed = ServiceDescriptor(service.service, service.version, service.operations - echo + change)
            assertEquals(pair.serviceHash, changed.contract.serviceHash)
            assertNotEquals(pair.contractHash, changed.contract.contractHash)
            assertFailsWith<IllegalArgumentException> { GeneratedBinding.bind(changed.contract, 64) }
        }
        val updated = ServiceDescriptor(service.service, 4, service.operations)
        assertNotEquals(op, updated.operationId("echo"))
        assertNotEquals(pair.serviceHash, updated.contract.serviceHash)
    }

    @Test
    fun collisionsDuplicateNamesAndNoncanonicalImportsFailClosed() {
        fun checkBad(a: String, b: String) {
            assertEquals(service.operationId(a), service.operationId(b))
            assertFailsWith<IllegalArgumentException> {
                ServiceDescriptor(service.service, 3, listOf(echo.copy(name = a), echo.copy(name = b)))
            }
        }
        checkBad("echo", "echo")
        checkBad("v41240787", "v3584126480")
        val input = service.canonical
        val rows = input.trimEnd().lines()
        val reordered = (listOf(rows.first()) + rows.drop(1).reversed()).joinToString("\n", postfix = "\n")
        val aliases = listOf(
            reordered, input.dropLast(1), input.replace("echo", "alias"), input.replace("\t3\n", "\t03\n"),
        )
        for (bad in aliases) {
            assertFailsWith<IllegalArgumentException> { ServiceDescriptor.parse(bad) }
        }
        assertFailsWith<IllegalArgumentException> { echo.copy(name = "x/y") }
        assertFailsWith<IllegalArgumentException> { echo.request.copy(digest = 0) }
    }

    @Test
    fun authenticatedHelloMustMatchAndCallReservationFollowsSuccessfulEncoding() {
        val active = ContractSession(service, AuthScheme.PEER_CRED, 7)
        val remote = Hello(limits = SessionLimits(maxFrameBytes = 64), epoch = 7, contracts = listOf(pair))
        active.session.start()
        assertIs<SessionEvent.Authenticate>(active.session.receive(RffiSession(remote).start()))
        assertFailsWith<IllegalStateException> { active.begin(op, 1, byteArrayOf()) }
        active.session.authenticate(Authentication.Accepted(7))
        assertEquals(SessionPhase.ACTIVE, active.session.phase)
        assertEquals(0L, active.session.negotiated?.capabilities)
        assertFailsWith<IllegalArgumentException> { active.begin(op, 1, ByteArray(49)) }
        assertFailsWith<UnsupportedOperationException> {
            active.begin(GeneratedBinding.Op_timed.toInt(), 1, ByteArray(0))
        }
        assertEquals(64, active.begin(op, 1, ByteArray(48)).size)
        assertFailsWith<IllegalStateException> { active.begin(op, 1, byteArrayOf()) }
        val answer = GeneratedBinding.bind(pair, 64).answer(1, byteArrayOf())
        assertIs<SessionEvent.Frame>(active.session.feed(answer).single())
        val mismatch = ContractSession(service, AuthScheme.PEER_CRED, 0)
        assertEquals(
            SessionEvent.Rejected(RffiProtocol.ERR_CONTRACT_DRIFT),
            mismatch.session.receive(RffiSession().start()),
        )
    }

    @Test
    fun reconnectFencesEarlierSessionsAndRejectsReplay() {
        val fence = SessionEpochFence()
        fun open(epoch: Long): ContractSession {
            val contract = ContractSession(service, AuthScheme.PEER_CRED, epoch, epochFence = fence)
            val peer = RffiSession(Hello(epoch = epoch, contracts = listOf(pair)))
            contract.session.start()
            assertIs<SessionEvent.Authenticate>(contract.session.receive(peer.start()))
            return contract
        }
        val first = open(10)
        first.session.authenticate(Authentication.Accepted(10))
        val replay = open(10)
        val replayed = replay.session.authenticate(Authentication.Accepted(10))
        assertEquals(SessionEvent.Rejected(RffiProtocol.ERR_FENCED), replayed)
        val next = open(11)
        next.session.authenticate(Authentication.Accepted(11))
        assertFailsWith<IllegalStateException> { first.begin(op, 1, byteArrayOf()) }
        assertEquals(16, next.begin(op, 1, byteArrayOf()).size)
    }

    @Test
    fun sharedWireAndFailureVectors() {
        val binding = GeneratedBinding.bind(pair, 64)
        for (row in sharedVectors) {
            val (action, id, call, raw, expected) = row.split('\t')
            val input = if (raw == "-") byteArrayOf() else raw.hexToByteArray()
            val actual = runVector(binding, action, id.toUInt(16).toInt(), call.toUInt(16).toInt(), input)
            assertEquals(expected, actual, row)
        }
    }

    private fun runVector(binding: UnaryBinding, action: String, id: Int, call: Int, bytes: ByteArray): String = try {
        val result = when (action) {
            "request" -> binding.request(id, call, bytes)
            "readRequest" -> binding.readRequest(id, call, bytes)
            "answer" -> binding.answer(call, bytes)
            "readAnswer" -> binding.readAnswer(call, bytes)
            else -> error("Unknown vector")
        }
        result.toHexString().ifEmpty { "-" }
    } catch (failure: RemoteFailure) {
        "remote" + failure.status
    } catch (_: UnsupportedOperationException) {
        "unsupported"
    } catch (_: IllegalArgumentException) {
        "invalid"
    }
}
