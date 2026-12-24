package dev.shibasis.reaktor.devtools.auth

import dev.shibasis.reaktor.devtools.DevToolsAuthenticator
import dev.shibasis.reaktor.devtools.DevToolsMode
import dev.shibasis.reaktor.devtools.EntropyUnavailableException
import dev.shibasis.reaktor.devtools.readJvmEntropy
import dev.shibasis.reaktor.devtools.secureRandomBytes
import dev.shibasis.reaktor.devtools.toHex
import java.security.ProviderException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ElementIdentityAndAuthEntropyTest {
    @Test
    fun secureRandomBytesProducesFreshTokensAndRejectsNonPositiveLength() {
        assertFailsWith<IllegalArgumentException> { secureRandomBytes(0) }
        assertFailsWith<IllegalArgumentException> { secureRandomBytes(-4) }

        val samples = List(32) { secureRandomBytes(32).toHex() }
        assertEquals(32, samples.toSet().size)
        assertTrue(samples.all { it.length == 64 })
    }

    @Test
    fun authenticatorFailsClosedWhenCsprngFailsOrReturnsShortNonce() {
        val auth = DevToolsAuthenticator(
            agentId = "agent-1",
            mode = DevToolsMode.ReleaseSafe,
            allowedKeys = emptyList(),
            nowMillis = { 1_000L },
        )
        val unavailable = ProviderException("CSPRNG disabled")
        val failure = assertFailsWith<EntropyUnavailableException> {
            auth.issueChallenge { size ->
                readJvmEntropy(size) { bytes ->
                    bytes[0] = 42
                    throw unavailable
                }
            }
        }
        assertSame(unavailable, failure.cause)
        assertFailsWith<EntropyUnavailableException> { auth.issueChallenge { ByteArray(16) } }
    }

    @Test
    fun eachChallengeCarriesAFreshNonce() {
        val auth = DevToolsAuthenticator(
            agentId = "agent-1",
            mode = DevToolsMode.ReleaseSafe,
            allowedKeys = emptyList(),
            nowMillis = { 1_000L },
        )
        val nonces = List(16) { auth.issueChallenge().nonceHex }
        assertTrue(nonces.all { it.length == 64 })
        assertEquals(nonces.size, nonces.distinct().size)
    }
}
