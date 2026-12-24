package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

class AppleCompanionTest {
    @Test
    fun lifecycleCanStopEveryActivePhase() {
        CompanionLifecycle.assertValid()
        for (phase in CompanionPhase.entries - CompanionPhase.Closed) {
            assertEquals(CompanionPhase.Closed, CompanionLifecycle.step(phase, CompanionLifecycle.stop))
        }
    }

    @Test
    fun aClosedDeviceSessionCannotStartACompanion() = runBlocking {
        val companion = AppleCompanion { fail("Closing must prevent a companion from starting") }
        companion.close()
        companion.close()
        assertFailsWith<IllegalStateException> { companion.client() }
        Unit
    }

    @Test
    fun closingDeviceSessionCancelsAnInProgressStartup() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val companion = AppleCompanion {
            started.complete(Unit)
            awaitCancellation()
        }
        val request = launch { companion.client() }
        try {
            withTimeout(3_000) { started.await() }
            companion.close()
            withTimeout(3_000) { request.join() }
            assertTrue(request.isCancelled)
        } finally {
            request.cancel()
        }
    }
}
