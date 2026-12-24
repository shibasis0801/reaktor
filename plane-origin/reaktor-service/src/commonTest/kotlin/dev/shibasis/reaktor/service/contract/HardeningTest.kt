package dev.shibasis.reaktor.service.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HardeningTest {
    @Test
    fun clientStreamsAndBidiStreamsCrossEveryInterceptorOnBothSides() = runTest {
        val seen = mutableListOf<String>()
        val served = Served(UploadsServer()).intercept(Spy("server", seen))
        val uploads = Uploads() over LocalLink(served).intercept(Spy("client", seen))

        assertEquals(Total(3), uploads.upload(flowOf(Chunk("a"), Chunk("b"), Chunk("c"))))
        assertEquals(listOf("client:Client:ClientStream:upload", "server:Server:ClientStream:upload"), seen)

        seen.clear()
        assertEquals(listOf("A", "B"), uploads.echo(flowOf(Chunk("a"), Chunk("b"))).toList().map { it.text })
        assertEquals(listOf("client:Client:BidiStream:echo", "server:Server:BidiStream:echo"), seen)
    }

    @Test
    fun aServerInterceptorCanRefuseAClientStreamBeforeItsHandlerRuns() = runTest {
        val server = UploadsServer()
        val served = Served(server).intercept(Gatekeeper(refuse = Family.ClientStream))
        val uploads = Uploads() over LocalLink(served)

        val refused = assertFailsWith<Rejected> { uploads.upload(flowOf(Chunk("a"))) }
        assertEquals(401, refused.status)
        assertEquals(0, server.uploads, "no stream reaches its handler around the chain")
    }

    @Test
    fun aDestructiveCallIsNotRepeatedAfterA503ThatMightHaveRun() = overRealClock {
        val server = VaultServer()
        val hits = mutableListOf<Int>()
        val client = injecting(Served(server), hits) { hit -> Injected(503).takeIf { hit == 1 } }
        val link = HttpLink("https://vault.test", client, retry = quickRetry())

        assertFailsWith<Unavailable> { (Vault() over link).wipe(Wipe("everything")) }
        assertEquals(1, hits.size, "a 503 alone proves nothing about whether the wipe ran")
        assertEquals(0, server.wipes)
    }

    @Test
    fun aDestructiveCallIsRepeatedWhenTheServerSaysItNeverRan() = overRealClock {
        val server = VaultServer()
        val hits = mutableListOf<Int>()
        val shed = Injected(503, notExecuted = true)
        val client = injecting(Served(server), hits) { hit -> shed.takeIf { hit == 1 } }
        val link = HttpLink("https://vault.test", client, retry = quickRetry())

        assertEquals(Wiped(1), (Vault() over link).wipe(Wipe("everything")))
        assertEquals(2, hits.size)
    }

    @Test
    fun aRetriableCallIsStillRepeatedAfterAPlain503() = overRealClock {
        val hits = mutableListOf<Int>()
        val client = injecting(Served(VaultServer()), hits) { hit -> Injected(503).takeIf { hit == 1 } }
        val link = HttpLink("https://vault.test", client, retry = quickRetry())

        assertEquals(Paid(1), (Vault() over link).pay(Pay(5)))
        assertEquals(2, hits.size)
    }

    @Test
    fun aRefusalBeforeTheHandlerRanTellsTheClientItIsSafeToRepeat() = runTest {
        val shedding = Served(VaultServer()).intercept(Shedding())
        val shed = shedding.handle("wipe", Inbound(body = """{"target":"x"}"""))
        assertEquals(503, shed.status)
        assertEquals("1", shed.headers[Metadata.NOT_EXECUTED])

        val failing = object : Vault() {
            override val wipe = super.wipe.handle { throw Unavailable("disk went away mid-wipe", 503) }
        }
        val midway = Served(failing).handle("wipe", Inbound(body = """{"target":"x"}"""))
        assertEquals(503, midway.status)
        assertEquals(null, midway.headers[Metadata.NOT_EXECUTED], "the wipe had started, so a repeat is not safe")
    }

    @Test
    fun anOperationWhoseOpIdCollidesIsRefusedWhenTheServiceIsDeclared() {
        val failure = assertFailsWith<IllegalArgumentException> { Colliding() }
        assertTrue("opmmzi" in failure.message.orEmpty() && "opnxaya" in failure.message.orEmpty())
    }

    @Test
    fun unexpectedFailureDetailsStayOnTheServerButRejectionsReachTheCaller() = runTest {
        val leaky = object : Vault() {
            override val wipe = super.wipe.handle { throw Unavailable("database password expired for admin", 503) }
            override val pay = super.pay.handle { reject<VaultProblem>(VaultProblem.Overdrawn, 409, "Overdrawn") }
        }
        val unavailable = Served(leaky).handle("wipe", Inbound(body = """{"target":"x"}"""))
        assertEquals(503, unavailable.status)
        assertFalse("password" in unavailable.body)

        val rejected = Served(leaky).handle("pay", Inbound(headers = mapOf(Metadata.IdempotencyKey to "pay-1"), body = """{"amount":1}"""))
        assertEquals(409, rejected.status)
        assertTrue("Overdrawn" in rejected.body)
        assertTrue("overdrawn" in rejected.body, "the typed problem is part of the contract")
    }

    @Test
    fun disclosureCanBeWidenedForDevelopmentOrNarrowedToTheStatus() = runTest {
        val open = object : Vault() {
            override val discloseFailureDetails: Boolean get() = true
            override val wipe = super.wipe.handle { throw Unavailable("database password expired for admin", 503) }
        }
        assertEquals(FailureDisclosure.Everything, open.failureDisclosure)
        assertTrue("password" in Served(open).handle("wipe", Inbound(body = """{"target":"x"}""")).body)

        val closed = object : Vault() {
            override val failureDisclosure: FailureDisclosure get() = FailureDisclosure.StatusOnly
            override val pay = super.pay.handle { reject<VaultProblem>(VaultProblem.Overdrawn, 409, "No such account") }
        }
        val body = Served(closed).handle("pay", Inbound(headers = mapOf(Metadata.IdempotencyKey to "pay-2"), body = """{"amount":1}""")).body
        assertFalse("No such account" in body)
        assertFalse("overdrawn" in body)
        assertEquals(FailureDisclosure.Rejections, Vault().failureDisclosure)
    }

    @Test
    fun mcpExposureIsOptInAndCheckedAgainstTheEffect() {
        val vault = Vault()
        assertEquals(McpExposure.Read, vault.balance.mcpExposure)
        assertEquals(McpExposure.Confirm, vault.audit.mcpExposure)
        assertEquals(McpExposure.Hidden, vault.wipe.mcpExposure)
        assertEquals(listOf("balance", "audit"), vault.mcpTools.map { it.name })

        assertFailsWith<IllegalArgumentException> { Reckless() }
        assertFailsWith<IllegalArgumentException> { Sneaky() }
    }
}

/** HTTP mock engines answer on real threads, so a call through one must not race a virtual-time deadline. */
private fun overRealClock(block: suspend CoroutineScope.() -> Unit) = runTest {
    withContext(Dispatchers.Default) { block() }
}

class Colliding : Service("test.collide") {
    val first by call<Unit, Unit>(name = "opmmzi")
    val second by call<Unit, Unit>(name = "opnxaya")
}

class Reckless : Service("test.reckless") {
    val drop by post<Unit, Unit>("/drop", effect = Effect.Destructive) mcp McpExposure.Act
}

class Sneaky : Service("test.sneaky") {
    val write by post<Unit, Unit>("/write", effect = Effect.SourceWrite) mcp McpExposure.Read
}
