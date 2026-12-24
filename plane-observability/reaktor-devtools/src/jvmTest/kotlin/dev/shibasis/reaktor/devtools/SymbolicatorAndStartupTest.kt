package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SymbolicatorAndStartupTest {

    @Test
    fun proguardMappingSymbolicatesObfuscatedStackWithExactLineNumbersAndProvenance() {
        val mappingText = """
            # compiler: R8
            dev.shibasis.app.checkout.CartController -> a.b.c:
                1:4:void validateCart(java.lang.String):42:45 -> a
                5:9:void submitOrder():101:105 -> a
                10:15:dev.shibasis.app.net.PaymentClient.charge(int):88:93 -> a
            dev.shibasis.app.checkout.CartException -> a.b.d:
        """.trimIndent()

        val obfuscated = """
            a.b.d: card declined
                at a.b.c.a(SourceFile:12)
                at a.b.c.a(SourceFile:7)
                at a.b.c.a(SourceFile:2)
                at java.lang.Thread.run(Thread.java:1012)
        """.trimIndent()

        val mapping = ProguardMapping.parse(mappingText, mappingId = "r8-sha-deadbeef")
        val result = mapping.symbolicate(obfuscated)
        assertTrue(result.symbolicated)
        assertEquals(3, result.resolvedFrames)
        assertTrue(result.provenance.contains("r8-sha-deadbeef"))
        assertTrue(result.stack.contains("dev.shibasis.app.checkout.CartException: card declined"))
        assertTrue(result.stack.contains("at dev.shibasis.app.net.PaymentClient.charge(PaymentClient.kt:90)"))
        assertTrue(result.stack.contains("at dev.shibasis.app.checkout.CartController.submitOrder(CartController.kt:103)"))
        assertTrue(result.stack.contains("at dev.shibasis.app.checkout.CartController.validateCart(CartController.kt:43)"))
        assertTrue(result.stack.contains("at java.lang.Thread.run(Thread.java:1012)"))
    }

    @Test
    fun missingMappingReportsExplicitUnsymbolicatedProvenance() {
        val res = CrashSymbolicator.symbolicateAndroid("java.lang.RuntimeException: boom", null, mappingUuid = "uuid-404")
        assertFalse(res.symbolicated)
        assertTrue(res.provenance.contains("Unsymbolicated"))
        assertTrue(res.provenance.contains("uuid-404"))
    }

    @Test
    fun launchTimingTracksWaterfallMilestonesAndTTFD() = runBlocking {
        LaunchTiming.resetForTest()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val agent = DevToolsAgent("dev.reaktor.test", "StartupTest", recordVitals = false)
        agent.startup.start(scope)
        try {
            LaunchTiming.markLaunchKind("warm")
            LaunchTiming.markMilestone(agent, LaunchTiming.MilestoneAppInit, elapsedMillis = 40.0)
            LaunchTiming.markMilestone(agent, LaunchTiming.MilestoneGraphReady, elapsedMillis = 120.0)
            LaunchTiming.firstFrame(agent)
            LaunchTiming.markMilestone(agent, LaunchTiming.MilestoneFirstData, elapsedMillis = 380.0)
            LaunchTiming.markMilestone(agent, LaunchTiming.MilestoneFullyDrawn, elapsedMillis = 450.0)

            val facts = agent.startup.latest().facts.filterIsInstance<AgentFact.Startup>()
            assertTrue(facts.isNotEmpty(), "Startup stream should emit Startup facts")
            val latest = facts.last()
            assertEquals("warm", latest.kind)
            assertEquals(40.0, latest.milestones[LaunchTiming.MilestoneAppInit])
            assertEquals(120.0, latest.milestones[LaunchTiming.MilestoneGraphReady])
            assertEquals(380.0, latest.milestones[LaunchTiming.MilestoneFirstData])
            assertEquals(450.0, latest.milestones[LaunchTiming.MilestoneFullyDrawn])
        } finally {
            LaunchTiming.resetForTest()
            agent.stop()
            scope.cancel()
        }
    }
}
