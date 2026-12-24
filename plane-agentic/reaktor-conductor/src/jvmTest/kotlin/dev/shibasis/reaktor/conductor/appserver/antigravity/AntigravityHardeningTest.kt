package dev.shibasis.reaktor.conductor.appserver.antigravity

import dev.shibasis.reaktor.conductor.AgentBudget
import dev.shibasis.reaktor.conductor.AgentDecision
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentOutcome
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentSession
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.CommandOutcome
import dev.shibasis.reaktor.conductor.InteractiveAgentRuntime
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.Qualification
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.ToolPolicy
import dev.shibasis.reaktor.conductor.appserver.AntigravityAppRuntime
import dev.shibasis.reaktor.conductor.appserver.AntigravitySessionRuntime
import dev.shibasis.reaktor.conductor.cli.AntigravityApp
import dev.shibasis.reaktor.conductor.placement.DesktopAlternatives
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.ManagedAlternatives
import dev.shibasis.reaktor.conductor.placement.Placement
import dev.shibasis.reaktor.conductor.placement.PlacementContext
import dev.shibasis.reaktor.conductor.placement.PlacementDemand
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AntigravityHardeningTest {
    private val temporary = File(System.getProperty("java.io.tmpdir"))
    private val agent = AgentId("gemini")

    private fun prepareAppBundle(home: File): File {
        val bundle = home.resolve("Antigravity.app")
        bundle.resolve("Contents/Resources/bin/language_server").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\n")
            check(setExecutable(true))
        }
        home.resolve(".gemini/antigravity/daemon/hub_1.json").apply {
            parentFile.mkdirs()
            writeText("""{"pid":1,"httpPort":9999,"csrfToken":"tok"}""")
        }
        return bundle
    }

    private fun stubHeadless(reply: String = "cli-ok"): InteractiveAgentRuntime = object : InteractiveAgentRuntime {
        override val kind = RuntimeKind.Gemini
        override val interactive = Qualification(true, true, true)
        override fun run(request: AgentRequest): Flow<AgentEvent> =
            flowOf(AgentEvent.Finished(agent, AgentOutcome(agent, reply, true)))
        override suspend fun open(request: AgentRequest): AgentSession = object : AgentSession {
            override val events: Flow<AgentEvent> =
                flowOf(AgentEvent.Finished(agent, AgentOutcome(agent, reply, true)))
            override val activeTurn: String? = null
            override suspend fun steer(text: String, expectedTurn: String?) = CommandOutcome.Unsupported("cli")
            override suspend fun resolve(requestId: String, decision: AgentDecision) =
                CommandOutcome.Unsupported("cli")
            override suspend fun interrupt() = CommandOutcome.Stale(null, null)
            override fun close() = Unit
        }
    }

    private fun projectTransport(
        folder: File,
        allowWrite: Boolean,
    ): (AntigravityApp.Hub, String, JsonObject) -> JsonObject = { _, method, _ ->
            when (method) {
                "ListProjects" -> buildJsonObject { putJsonArray("projectIds") { add("p1") } }
                "ReadProject" -> buildJsonObject {
                    putJsonObject("project") {
                        putJsonObject("projectResources") {
                            putJsonArray("resources") {
                                addJsonObject {
                                    putJsonObject("gitFolder") {
                                        put("folderUri", "file://${folder.canonicalPath}")
                                        put("allowWrite", allowWrite)
                                    }
                                }
                            }
                        }
                    }
                }
                else -> JsonObject(emptyMap())
            }
        }

    @Test
    fun missingOrReadOnlyProjectFallsBackOnAutoAndRefusesExplicitDesktop() = runBlocking {
        val home = Files.createTempDirectory("agy-proj-home").toRealPath().toFile()
        val readonlyDir = home.resolve("readonly").apply { mkdirs() }
        val otherDir = home.resolve("unopened").apply { mkdirs() }
        try {
            val bundle = prepareAppBundle(home)
            val app = AntigravityApp(home, bundle, alive = { true }, transport = projectTransport(readonlyDir, false))
            val runtime = AntigravityAppRuntime(app, CoroutineScope(Dispatchers.Unconfined), headless = stubHeadless())

            val writeDemand = PlacementDemand(tools = ToolPolicy(allowWrites = true))
            val readDemand = PlacementDemand(tools = ToolPolicy(allowWrites = false))

            val autoReadonly = assertIs<Placement.Placed>(
                runtime.place(ExecutionTarget.Auto, writeDemand, PlacementContext(readonlyDir.path)),
            )
            assertEquals(PlacementSurface.Managed, autoReadonly.placement.surface)

            val autoInspect = assertIs<Placement.Placed>(
                runtime.place(ExecutionTarget.Auto, readDemand, PlacementContext(readonlyDir.path)),
            )
            assertEquals(PlacementSurface.Desktop, autoInspect.placement.surface)

            val desktopReadonly = assertIs<Placement.Refused>(
                runtime.place(ExecutionTarget.Desktop, writeDemand, PlacementContext(readonlyDir.path)),
            )
            assertEquals(ManagedAlternatives, desktopReadonly.alternatives)
            assertContains(desktopReadonly.reason, "read-only")

            val desktopMissing = assertIs<Placement.Refused>(
                runtime.place(ExecutionTarget.Desktop, readDemand, PlacementContext(otherDir.path)),
            )
            assertEquals(ManagedAlternatives, desktopMissing.alternatives)
            assertContains(desktopMissing.reason, "no Antigravity project")

            val autoSpec = AgentSpec(
                agent, "Gemini", RuntimeKind.Gemini, "",
                tools = ToolPolicy(allowWrites = true),
                attributes = mapOf(ExecutionTarget.Attribute to ExecutionTarget.Auto.name),
            )
            val events = runtime.run(AgentRequest(autoSpec, "Edit", readonlyDir.path)).toList()
            assertEquals("cli-ok", events.filterIsInstance<AgentEvent.Finished>().single().outcome.text)
            assertTrue(events.filterIsInstance<AgentEvent.Activity>().any { it.item.id == "antigravity-headless" })
        } finally {
            home.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun cliRootContinuationRoutesToManagedCliWhileAppRootStaysOnDesktop() {
        val home = Files.createTempDirectory("agy-cli-root").toRealPath().toFile()
        try {
            val bundle = prepareAppBundle(home)
            val cliId = "cli-conv-1"
            home.resolve(".gemini/antigravity-cli/brain/$cliId/.system_generated/logs/transcript.jsonl").apply {
                parentFile.mkdirs()
                writeText("{}\n")
            }
            val app = AntigravityApp(home, bundle, alive = { false })
            val runtime = AntigravityAppRuntime(app, CoroutineScope(Dispatchers.Unconfined), headless = stubHeadless())

            assertTrue(app.isCliConversation(cliId))
            val cliResume = PlacementDemand(resume = ProviderSession(RuntimeKind.Gemini, cliId))
            assertEquals(
                PlacementSurface.Managed,
                assertIs<Placement.Placed>(runtime.place(ExecutionTarget.Auto, cliResume)).placement.surface,
            )
            assertEquals(
                PlacementSurface.Managed,
                assertIs<Placement.Placed>(runtime.place(ExecutionTarget.Managed, cliResume)).placement.surface,
            )
            val cliDesktop = assertIs<Placement.Refused>(runtime.place(ExecutionTarget.Desktop, cliResume))
            assertEquals(ManagedAlternatives, cliDesktop.alternatives)

            val appResume = PlacementDemand(resume = ProviderSession(RuntimeKind.Gemini, "app-conv-1"))
            val managedRefused = assertIs<Placement.Refused>(runtime.place(ExecutionTarget.Managed, appResume))
            assertEquals(DesktopAlternatives, managedRefused.alternatives)
            val managedFlag = assertIs<Placement.Placed>(
                runtime.place(ExecutionTarget.Auto, appResume, PlacementContext(managedContinuation = true)),
            )
            assertEquals(PlacementSurface.Managed, managedFlag.placement.surface)
        } finally {
            home.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun structuredOutputSchemaIsRefusedAndTitlesAreSanitizedAndErrorsPreserved() = runBlocking {
        val home = Files.createTempDirectory("agy-schema-title").toRealPath().toFile()
        try {
            val bundle = prepareAppBundle(home)
            val seenArgs = mutableListOf<List<String>>()
            var failNext = false
            val app = AntigravityApp(
                home,
                bundle,
                alive = { true },
                invokeAgentApi = { _, _, _, args ->
                    seenArgs += args
                    if (failNext) buildJsonObject { put("error", "project quota exhausted") }
                    else buildJsonObject { put("conversationId", "12345678-1234-4032-8032-1234567890ab") }
                },
            )
            val runtime = AntigravityAppRuntime(app, CoroutineScope(Dispatchers.Unconfined), headless = stubHeadless())
            val schemaDemand = PlacementDemand(structuredOutput = true)
            assertIs<Placement.Refused>(runtime.place(ExecutionTarget.Auto, schemaDemand))
            assertIs<Placement.Refused>(runtime.place(ExecutionTarget.Managed, schemaDemand))
            assertIs<Placement.Refused>(runtime.place(ExecutionTarget.Desktop, schemaDemand))

            val schema = buildJsonObject { put("type", "object") }
            val spec = AgentSpec(agent, "Gemini", RuntimeKind.Gemini, "")
            val outcome = runtime.run(AgentRequest(spec, "Classify", home.path, outputSchema = schema))
                .toList().filterIsInstance<AgentEvent.Finished>().single().outcome
            assertFalse(outcome.ok)
            assertContains(outcome.failure.orEmpty(), "structured output schema")

            val hub = AntigravityApp.Hub(9999, "tok")
            val project = AntigravityApp.Project("p1", home.canonicalPath, true)
            app.start(hub, project, home, "gemini-4-argon-high", "Line 1\n\tLine 2\u0007 " + "z".repeat(120), "Hi")
            val titleArg = seenArgs.single().first { it.startsWith("--title=") }.removePrefix("--title=")
            assertFalse(titleArg.contains('\n'))
            assertTrue(titleArg.length <= 80)

            app.start(hub, project, home, "gemini-4-argon-high", "  \n\t  ", "Hi")
            assertContains(seenArgs.last(), "--title=Untitled session")

            failNext = true
            val error = assertFailsWith<IllegalStateException> {
                app.start(hub, project, home, "gemini-4-argon-high", "Clean", "Hi")
            }
            assertContains(error.message.orEmpty(), "project quota exhausted")
        } finally {
            home.deleteTreeSafely(within = temporary)
        }
    }

    private fun controlTransport(
        home: File,
        id: String,
        failCancel: AtomicBoolean,
        running: AtomicBoolean,
    ): (AntigravityApp.Hub, String, JsonObject) -> JsonObject = { _, method, _ ->
        when (method) {
            "ListProjects" -> buildJsonObject { putJsonArray("projectIds") { add("p1") } }
            "ReadProject" -> buildJsonObject {
                putJsonObject("project") {
                    putJsonObject("projectResources") {
                        putJsonArray("resources") {
                            addJsonObject { put("folderUri", "file://${home.canonicalPath}") }
                        }
                    }
                }
            }
            "GetAllCascadeTrajectories" -> buildJsonObject {
                putJsonObject("trajectorySummaries") {
                    putJsonObject(id) {
                        val status = if (running.get()) "CASCADE_RUN_STATUS_RUNNING" else "CASCADE_RUN_STATUS_IDLE"
                        put("status", status)
                        put("stepCount", 2)
                        if (!running.get()) {
                            put("latestExecutorTerminationReason", "EXECUTOR_TERMINATION_REASON_USER_CANCELED")
                        }
                    }
                }
            }
            "CancelCascadeInvocation" -> {
                if (failCancel.getAndSet(false)) error("hub unreachable")
                running.set(false)
                JsonObject(emptyMap())
            }
            else -> JsonObject(emptyMap())
        }
    }

    @Test
    fun appSessionValidatesSteerAndPreservesInterruptTruthOnCancelFailure(): Unit = runBlocking {
        val home = Files.createTempDirectory("agy-control").toRealPath().toFile()
        val id = "12345678-1234-4032-8032-1234567890ab"
        val failCancel = AtomicBoolean(true)
        val running = AtomicBoolean(true)
        val started = CompletableDeferred<String>()
        try {
            val bundle = prepareAppBundle(home)
            val app = AntigravityApp(
                home,
                bundle,
                alive = { true },
                transport = controlTransport(home, id, failCancel, running),
                invokeAgentApi = { _, _, _, args ->
                    if (args.first() == "new-conversation") buildJsonObject { put("conversationId", id) }
                    else JsonObject(emptyMap())
                },
            )
            val session = AntigravityAppRuntime(app).open(
                AgentRequest(AgentSpec(agent, "Gemini", RuntimeKind.Gemini, ""), "Start", home.path),
            )
            val job = async {
                session.events.onEach { event ->
                    if (event is AgentEvent.Started) started.complete(session.activeTurn ?: "")
                }.toList()
            }
            try {
                val turn = withTimeout(3_000) { started.await() }
                assertIs<CommandOutcome.Unsupported>(session.resolve("req-1", AgentDecision.Approve))
                assertIs<CommandOutcome.Failed>(session.steer("   ", turn))
                assertIs<CommandOutcome.Stale>(session.steer("Hi", "wrong-turn"))
                assertIs<CommandOutcome.Failed>(session.steer("x".repeat(900_000), turn))
                assertEquals(CommandOutcome.Accepted, session.steer("Focus on tests", turn))

                assertIs<CommandOutcome.Failed>(session.interrupt())
                assertEquals(CommandOutcome.Accepted, session.steer("Still running", turn))

                assertEquals(CommandOutcome.Accepted, session.interrupt())
                assertIs<CommandOutcome.Stale>(session.steer("After cancel", turn))
            } finally {
                session.close()
                job.cancel()
            }
        } finally {
            home.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun managedAntigravitySessionEnforcesJvmTurnBudgetDeadline(): Unit = runBlocking {
        val root = Files.createTempDirectory("agy-cli-deadline").toRealPath().toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val binary = root.resolve("fake-agy").apply {
                writeText(
                    """
                    #!/usr/bin/env python3
                    import json, sys, time
                    sys.stdin.readline()
                    init = {"event": "init", "conversation_id": "c-deadline", "init": {"model": "gemini-4-argon-high"}}
                    print(json.dumps(init), flush=True)
                    time.sleep(30)
                    """.trimIndent(),
                )
                check(setExecutable(true))
            }
            val runtime = AntigravitySessionRuntime(binary.path, scope)
            val spec = AgentSpec(agent, "Gemini", RuntimeKind.Gemini, "", budget = AgentBudget(timeoutMillis = 250))
            val session = runtime.open(AgentRequest(spec, "Hang", root.path))
            try {
                assertIs<CommandOutcome.Unsupported>(session.resolve("req-1", AgentDecision.Approve))
                val events = withTimeout(5_000) { session.events.toList() }
                val outcome = events.filterIsInstance<AgentEvent.Finished>().single().outcome
                assertFalse(outcome.ok)
                assertFalse(outcome.interrupted)
                assertContains(outcome.failure.orEmpty(), "250 ms budget")
            } finally {
                session.close()
            }
        } finally {
            scope.cancel()
            root.deleteTreeSafely(within = temporary)
        }
    }
}
