package dev.shibasis.reaktor.service.idempotency

import dev.shibasis.reaktor.core.time.TestClock
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.contract.Metadata
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Paid
import dev.shibasis.reaktor.service.contract.Pay
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.VaultServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

class DeduplicatingTest {
    private val clock = TestClock(start = 1_000L)
    private val server = VaultServer()
    private val deduplicating = Deduplicating(ttl = 1.minutes, capacity = 3, clock = clock)
    private val served = Served(server).intercept(deduplicating)

    private suspend fun pay(key: String, amount: Int = 5, session: String = "s1"): Paid = served.call(
        server.pay,
        Pay(amount),
        Metadata(mapOf(Metadata.IdempotencyKey to key)),
        mapOf(ServiceCall.SessionAttribute to session),
    )

    @Test
    fun aRepeatUnderTheSameKeyGetsTheFirstAnswerWithoutRunningAgain() = runTest {
        val first = pay("k1")
        val repeat = pay("k1")
        assertEquals(first, repeat)
        assertEquals(1, server.payments)

        assertEquals(Paid(2), pay("k2"))
        assertEquals(2, server.payments)
    }

    @Test
    fun anAnswerIsForgottenOnceItsWindowCloses() = runTest {
        pay("k1")
        clock.advance(2.minutes)
        assertEquals(Paid(2), pay("k1"))
        assertEquals(2, server.payments)
    }

    @Test
    fun aRepeatThatArrivesWhileTheFirstRunsWaitsForItsAnswer() = runTest {
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        val first = async { pay("k1") }
        val repeat = async { pay("k1") }
        runCurrent()
        gate.complete(Unit)

        assertEquals(first.await(), repeat.await())
        assertEquals(1, server.payments)
    }

    @Test
    fun aDeliberateRejectionAndAnAmbiguousOutageAreRemembered() = runTest {
        assertFailsWith<Rejected> { pay("refused", amount = -1) }
        assertFailsWith<Rejected> { pay("refused", amount = -1) }
        assertEquals(1, server.payments, "the rejection was replayed, not re-run")

        server.unavailableOnce = true
        assertFailsWith<Unavailable> { pay("flaky") }
        assertFailsWith<OutcomeUnknown> { pay("flaky") }
        assertEquals(1, server.payments)
    }

    @Test
    fun differentCallersNeverShareAnAnswer() = runTest {
        pay("shared", session = "alice")
        pay("shared", session = "bob")
        assertEquals(2, server.payments)
    }

    @Test
    fun capacityCannotEvictEffectsInsideTheirWindow() = runTest {
        listOf("a", "b", "c").forEach { pay(it) }
        assertFailsWith<Unavailable> { pay("d") }
        assertEquals(3, deduplicating.size)
        assertEquals(Paid(1), pay("a"))
        assertEquals(3, server.payments)
        clock.advance(2.minutes)
        assertEquals(Paid(4), pay("d"))
    }

    @Test
    fun missingKeysAndBodySubstitutionAreRejected() = runTest {
        assertFailsWith<Rejected> { served.call(server.pay, Pay(1)) }
        assertFailsWith<Rejected> { pay(" ") }
        pay("charge")
        assertEquals(409, assertFailsWith<Rejected> { pay("charge", 6) }.status)
        assertEquals(1, server.payments)
    }

    @Test
    fun inFlightEffectsAreNotLostToExpiryOrCapacity() = runTest {
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        val jobs = listOf("one", "two", "three").map { async { pay(it) } }
        runCurrent()
        clock.advance(2.minutes)
        val same = async { pay("one") }
        runCurrent()
        assertFailsWith<Unavailable> { pay("full") }
        gate.complete(Unit)
        assertEquals(jobs.first().await(), same.await())
        jobs.forEach { it.await() }
        assertEquals(3, server.payments)
    }
}
