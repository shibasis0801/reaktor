package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.service.AgentBackgroundService
import dev.shibasis.reaktor.conductor.workspace.service.AgentHostFront
import dev.shibasis.reaktor.conductor.workspace.service.AgentHostReplacement
import dev.shibasis.reaktor.conductor.workspace.service.AgentServiceHost
import dev.shibasis.reaktor.conductor.workspace.service.AgentServiceHostProcess
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceRoots
import dev.shibasis.reaktor.conductor.workspace.service.HostBackends
import dev.shibasis.reaktor.conductor.workspace.service.HostReply
import dev.shibasis.reaktor.conductor.workspace.service.HostRequest
import dev.shibasis.reaktor.conductor.workspace.service.HostedWorkspace
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AgentServiceHostTest {
    private val directory: Path = Files.createTempDirectory(Path.of("/tmp"), "rkh")
    private val threads = ConcurrentHashMap<String, String>()
    private val closed = CopyOnWriteArrayList<String>()

    private fun root(name: String) = Files.createDirectories(directory.resolve(name)).toString()

    private fun vanishedRoot() = "/vanished-${directory.fileName}"

    private fun admit(vararg roots: String) {
        roots.forEach { AgentServiceHost.admit(HostedWorkspace(it), directory) }
    }

    private fun host(open: (HostedWorkspace) -> AutoCloseable? = { workspace ->
        threads[workspace.root] = Thread.currentThread().name + if (Thread.currentThread().isDaemon) " daemon" else ""
        AutoCloseable { closed += workspace.root }
    }) = AgentServiceHostProcess(directory, open).also { host -> Thread(host::run, "test/host").apply { isDaemon = true }.start() }

    @AfterTest fun clean() { directory.toFile().deleteTreeSafely(within = File("/tmp")) }

    @Test fun aWorkspaceFailureDoesNotPreventTheFollowingWorkspaceFromReopening() {
        val vanished = directory.resolve("graph-tab-owner-vanished").toString()
        val unmounted = root("unavailable")
        val valid = root("still-present")
        admit(vanished, unmounted, valid)
        val opened = mutableListOf<String>()
        val reports = mutableListOf<String>()
        val failure = assertFailsWith<IllegalStateException> {
            AgentServiceHost.reopen(directory, reports::add) { workspace ->
                opened += workspace.root
                if (workspace.root == unmounted) "Volume is unavailable" else null
            }
        }
        assertEquals(listOf(unmounted, valid), opened)
        assertTrue(failure.message.orEmpty().contains(unmounted))
        assertContains(failure.message.orEmpty(), "Reopened 1 workspace")
        assertContains(failure.message.orEmpty(), valid)
        assertEquals(1, reports.size)
    }

    @Test fun anUpgradeDropsVanishedRootsAndReopensTheRest() {
        val vanished = vanishedRoot()
        assertFalse(AgentWorkspaceRoots.temporary(File(vanished)))
        val valid = root("still-present")
        admit(vanished, valid)
        val opened = mutableListOf<String>()
        val reports = mutableListOf<String>()
        val reopened = AgentServiceHost.reopen(directory, reports::add) { workspace ->
            opened += workspace.root
            null
        }
        assertEquals(listOf(valid), opened)
        assertEquals(listOf(valid), reopened)
        assertEquals(listOf(HostedWorkspace(valid)), AgentServiceHost.hosted(directory))
        assertEquals(listOf(valid), AgentServiceHost.reopen(directory, reports::add) { null })
        assertEquals(1, reports.size)
        assertEquals(1, reports.single().lineSequence().count())
        assertContains(reports.single(), vanished)
    }

    @Test fun aRootThatDisappearsDuringReopenIsDropped() {
        val disappearing = root("disappearing")
        val valid = root("still-present")
        admit(disappearing, valid)
        val reports = mutableListOf<String>()
        assertEquals(listOf(valid), AgentServiceHost.reopen(directory, reports::add) { workspace ->
            if (workspace.root != disappearing) null else {
                Files.delete(Path.of(disappearing))
                "The workspace folder is gone"
            }
        })
        assertEquals(listOf(HostedWorkspace(valid)), AgentServiceHost.hosted(directory))
        assertContains(reports.single(), disappearing)
    }

    @Test fun aColdStartDropsVanishedRootsBeforeOpeningOwners() {
        val valid = root("still-present")
        admit(vanishedRoot(), valid)
        host().use {
            assertTrue(AgentServiceHost.ask(HostRequest("open", valid), directory).ok)
            assertEquals(setOf(valid), threads.keys)
            assertEquals(listOf(HostedWorkspace(valid)), AgentServiceHost.hosted(directory))
        }
    }

    @Test fun eachWorkspaceOpensOnItsOwnThreadInOneProcess() {
        AgentServiceHost.admit(HostedWorkspace(root("bestbuds")), directory)
        host().use {
            AgentServiceHost.admit(HostedWorkspace(root("manna")), directory)
            listOf(root("bestbuds"), root("manna")).forEach { root ->
                val reply = AgentServiceHost.ask(HostRequest("open", root), directory)
                assertTrue(reply.ok, reply.failure)
                assertEquals(ProcessHandle.current().pid(), reply.processId)
            }
            assertEquals(mapOf(root("bestbuds") to "workspace/bestbuds", root("manna") to "workspace/manna"), threads.toMap())
            val states = AgentServiceHost.ask(HostRequest("list"), directory).workspaces
            assertEquals(listOf(true, true), states.sortedBy { it.root }.map { it.serving })
        }
        assertEquals(setOf(root("bestbuds"), root("manna")), closed.toSet())
        assertFalse(Files.exists(directory.resolve("control.sock")))
    }

    @Test fun aHostWithAWindowShowsItWhenAskedAndOneWithoutSaysSo() {
        host().use { assertFalse(AgentServiceHost.show(directory)) }
        val shown = CopyOnWriteArrayList<String>()
        AgentServiceHostProcess(directory, { null }, show = { shown += Thread.currentThread().name }).also { Thread(it::run, "test/host").apply { isDaemon = true }.start() }.use {
            assertTrue(AgentServiceHost.show(directory))
            assertEquals(listOf("kernel/control"), shown)
        }
    }

    @Test fun closingOneWorkspaceLeavesTheOthersServing() {
        listOf(root("bestbuds"), root("manna")).forEach { AgentServiceHost.admit(HostedWorkspace(it), directory) }
        host().use {
            listOf(root("bestbuds"), root("manna")).forEach { assertTrue(AgentServiceHost.ask(HostRequest("open", it), directory).ok) }
            assertTrue(AgentServiceHost.ask(HostRequest("close", root("manna")), directory).ok)
            assertEquals(listOf(root("manna")), closed.toList())
            assertEquals(listOf(root("bestbuds")), AgentServiceHost.ask(HostRequest("list"), directory).workspaces.map { it.root })
        }
    }

    @Test fun aWorkspaceWhoseFolderVanishesIsReleasedWhileTheHostRuns() {
        val vacated = CopyOnWriteArrayList<Path?>()
        listOf(root("kept"), root("removed")).forEach { AgentServiceHost.admit(HostedWorkspace(it), directory) }
        AgentServiceHostProcess(directory, { workspace -> AutoCloseable { closed += workspace.root } }, vacate = { vacated += it })
            .also { Thread(it::run, "test/host").apply { isDaemon = true }.start() }.use { host ->
                listOf(root("kept"), root("removed")).forEach { assertTrue(AgentServiceHost.ask(HostRequest("open", it), directory).ok) }
                val removed = root("removed")
                Files.delete(Path.of(removed))
                host.sweep()
                assertEquals(listOf(removed), closed.toList())
                assertEquals(listOf(root("kept")), AgentServiceHost.ask(HostRequest("list"), directory).workspaces.map { it.root })
                assertEquals(listOf(HostedWorkspace(root("kept"))), AgentServiceHost.hosted(directory))
                assertEquals(listOf(null), vacated.toList())
            }
    }

    @Test fun detachReleasesEveryWorkspaceInsideAFolderAndLeavesItsNeighbours() {
        val vacated = CopyOnWriteArrayList<Path?>()
        val worktree = File(root("worktree")).canonicalPath
        val inside = listOf(worktree, File(root("worktree/module")).canonicalPath)
        val neighbour = File(root("worktree-next")).canonicalPath
        (inside + neighbour).forEach { AgentServiceHost.admit(HostedWorkspace(it), directory) }
        AgentServiceHostProcess(directory, { workspace -> AutoCloseable { closed += workspace.root } }, vacate = { vacated += it })
            .also { Thread(it::run, "test/host").apply { isDaemon = true }.start() }.use {
                (inside + neighbour).forEach { assertTrue(AgentServiceHost.ask(HostRequest("open", it), directory).ok) }
                val message = AgentServiceHost.detach(File(worktree), directory)
                assertTrue(inside.all { it in message }, message)
                assertEquals(inside.toSet(), closed.toSet())
                assertEquals(listOf(neighbour), AgentServiceHost.ask(HostRequest("list"), directory).workspaces.map { it.root })
                assertEquals(listOf(HostedWorkspace(neighbour)), AgentServiceHost.hosted(directory))
                assertEquals(listOf<Path?>(Path.of(worktree)), vacated.toList())
            }
        assertEquals((inside + neighbour).toSet(), closed.toSet())
    }

    @Test fun detachWithoutARunningHostStillTakesTheFoldersOffTheList() {
        val inside = File(root("worktree")).canonicalPath
        val other = File(root("other")).canonicalPath
        AgentServiceHost.admit(HostedWorkspace(inside), directory)
        AgentServiceHost.admit(HostedWorkspace(other), directory)
        assertContains(AgentServiceHost.detach(File(inside), directory), inside)
        assertEquals(listOf(HostedWorkspace(other)), AgentServiceHost.hosted(directory))
    }

    @Test fun aWorkspaceThatFailsOrIsOwnedElsewhereReportsWhy() {
        AgentServiceHost.admit(HostedWorkspace(root("broken")), directory)
        AgentServiceHost.admit(HostedWorkspace(root("owned")), directory)
        host { workspace -> if (workspace.root == root("owned")) null else error("catalog unreadable") }.use {
            val broken = AgentServiceHost.ask(HostRequest("open", root("broken")), directory)
            assertFalse(broken.ok)
            assertEquals("catalog unreadable", broken.failure)
            val owned = AgentServiceHost.ask(HostRequest("open", root("owned")), directory)
            assertEquals("Another process already owns ${root("owned")}", owned.failure)
            assertFalse(AgentServiceHost.ask(HostRequest("open", "/work/unlisted"), directory).ok)
        }
    }

    @Test fun changingAWorkspaceOptionReopensIt() {
        AgentServiceHost.admit(HostedWorkspace(root("bestbuds")), directory)
        host().use {
            assertTrue(AgentServiceHost.ask(HostRequest("open", root("bestbuds")), directory).ok)
            AgentServiceHost.admit(HostedWorkspace(root("bestbuds"), plus = true), directory)
            assertTrue(AgentServiceHost.ask(HostRequest("open", root("bestbuds")), directory).ok)
            assertEquals(listOf(root("bestbuds")), closed.toList())
            assertEquals(listOf(HostedWorkspace(root("bestbuds"), plus = true)), AgentServiceHost.hosted(directory))
        }
    }

    @Test fun aReplacementChangesRoutingBeforeItReleasesOwners() {
        val moves = CopyOnWriteArrayList<String>()
        val current = mapOf(9318 to 15001, 8765 to 15002)
        val next = mapOf(9318 to 16001, 8765 to 16002)
        val replacement = AgentHostReplacement.create(directory, HostBackends(ProcessHandle.current().pid(), current))
        val front = AgentHostFront(
            current, { moves.add(if (it == next) "forward" else "restore") },
            drain = { moves += "drain"; true }, resume = { moves += "resume" },
            activate = {}, stopAccepting = { moves += "stop accepting" }, checkpoint = {},
        )
        AgentServiceHost.admit(HostedWorkspace(root("reaktor")), directory)
        val host = AgentServiceHostProcess(directory, { AutoCloseable { moves += "close owner" } }, front = front)
        Thread.ofVirtual().start(host::run)
        host.use {
            assertTrue(AgentServiceHost.ask(HostRequest("open", root("reaktor")), directory).ok)
            assertFalse(AgentServiceHost.ask(HostRequest("replace", replacement.token), directory).ok)
            assertEquals(current, AgentServiceHost.ask(HostRequest("list"), directory).backends)
            replacement.prepare(next)
            replacement.markRouted()
            val result = AgentServiceHost.ask(HostRequest("replace", replacement.token), directory)
            assertTrue(result.ok, result.failure)
            assertTrue(replacement.released)
            assertTrue(host.retiring)
            assertTrue(Files.exists(directory.resolve("control.sock")) || moves.contains("close owner"))
        }
        assertEquals(listOf("forward", "drain", "stop accepting", "close owner"), moves.toList())
    }

    @Test fun aReplacementPreparesItsFrontBeforePublishingTheCutover() {
        val agents = Files.createDirectory(directory.resolve("LaunchAgents"))
        val active = AgentServiceHost.Label
        val next = AgentServiceHost.AlternateLabel
        Files.writeString(directory.resolve("active-label"), active)
        Files.writeString(agents.resolve("$next.plist"), "replacement")
        val previousPorts = mapOf(9318 to 15001)
        val nextPorts = mapOf(9318 to 16001)
        val old = AgentHostFront(previousPorts, {}, { true }, {}, {}, {}, {})
        val workspace = HostedWorkspace(root("reaktor"))
        AgentServiceHost.admit(workspace, directory)
        val prepared = CompletableFuture<List<HostedWorkspace>>()
        val retired = CopyOnWriteArrayList<String>()
        AgentServiceHostProcess(directory, { AutoCloseable {} }, front = old).use { host ->
            Thread.ofVirtual().start(host::run)
            assertTrue(AgentServiceHost.ask(HostRequest("open", workspace.root), directory).ok)
            FileChannel.open(directory.resolve("upgrade.lock"), CREATE, WRITE).use { channel -> channel.lock().use {
                val handoff = AgentHostReplacement.create(directory, HostBackends(ProcessHandle.current().pid(), previousPorts))
                val finished = CompletableFuture<Unit>()
                Thread.startVirtualThread {
                    runCatching {
                        AgentServiceHost.serve(directory, label = next, replacementToken = handoff.token, launchAgents = agents,
                            unload = { label, _ -> retired += label; true }, open = { error("The replacement opened a workspace before release") }) { ports, start ->
                            assertEquals(previousPorts, ports)
                            start(AgentHostFront(nextPorts, { error("The replacement routed before release") }, { true }, {}, {}, {}, {},
                                prepare = {
                                    assertNull(handoff.candidate)
                                    assertTrue(AgentServiceHost.ask(HostRequest("list"), directory).workspaces.single().serving)
                                    prepared.complete(it)
                                }))
                        }
                    }.onSuccess(finished::complete).onFailure(finished::completeExceptionally)
                }
                try {
                    assertEquals(listOf(workspace), prepared.get(5, TimeUnit.SECONDS))
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (handoff.candidate == null && !finished.isDone && System.nanoTime() < until) Thread.sleep(10)
                    assertEquals(nextPorts, handoff.candidate?.ports)
                } finally {
                    handoff.clear()
                    finished.get(5, TimeUnit.SECONDS)
                }
            } }
        }
        assertEquals(listOf(next), retired.toList())
    }

    @Test fun aFailedDrainRestoresThePreviousDoorAndKeepsTheOwner() {
        val routes = CopyOnWriteArrayList<Map<Int, Int>>()
        val current = mapOf(9318 to 15001)
        val next = mapOf(9318 to 16001)
        val replacement = AgentHostReplacement.create(directory, HostBackends(ProcessHandle.current().pid(), current))
        val front = AgentHostFront(current, { routes.add(it) }, drain = { false }, resume = {}, activate = {},
            stopAccepting = { error("The old door must stay open") }, checkpoint = {})
        replacement.prepare(next)
        replacement.markRouted()
        AgentServiceHost.admit(HostedWorkspace(root("reaktor")), directory)
        val host = AgentServiceHostProcess(directory, { AutoCloseable { closed += it.root } }, front = front)
        Thread.ofVirtual().start(host::run)
        host.use {
            assertTrue(AgentServiceHost.ask(HostRequest("open", root("reaktor")), directory).ok)
            val result = AgentServiceHost.ask(HostRequest("replace", replacement.token), directory)
            assertFalse(result.ok)
            assertContains(result.failure.orEmpty(), "active calls or streams")
            assertFalse(replacement.released)
            assertEquals(listOf(next, current), routes.toList())
            assertTrue(AgentServiceHost.ask(HostRequest("list"), directory).workspaces.single().serving)
            assertTrue(closed.isEmpty())
        }
    }

    @Test fun forcedReplaceUsesForceDrainerWithoutBlockingOnExternalRuns() {
        val calls = CopyOnWriteArrayList<String>()
        val current = mapOf(9318 to 15001)
        val next = mapOf(9318 to 16001)
        val replacement = AgentHostReplacement.create(directory, HostBackends(ProcessHandle.current().pid(), current))
        val front = AgentHostFront(
            backends = current,
            forward = {},
            drain = { calls += "normal"; false },
            resume = {},
            activate = {},
            stopAccepting = { calls += "stop" },
            checkpoint = {},
            drainForce = { budget -> calls += "force:$budget"; true },
        )
        replacement.prepare(next)
        replacement.markRouted()
        AgentServiceHost.admit(HostedWorkspace(root("reaktor")), directory)
        val host = AgentServiceHostProcess(directory, { AutoCloseable {} }, front = front)
        Thread.ofVirtual().start(host::run)
        host.use {
            assertTrue(AgentServiceHost.ask(HostRequest("open", root("reaktor")), directory).ok)
            val reply = AgentServiceHost.ask(HostRequest("replace", replacement.token, force = true, drainTimeoutMillis = 15_000L), directory)
            assertTrue(reply.ok, reply.failure)
            assertTrue(replacement.released)
            assertTrue(calls.any { it.startsWith("force:") }, "Expected drainForce to run, got: $calls")
            assertFalse("normal" in calls)
        }
    }

    @Test fun theLaunchAgentKeepsOneKernelRunningAndLogsBesideItsState() {
        val plist = AgentServiceHost.configuration(listOf("/usr/bin/java", "-cp", "a.jar", "build.reaktor.kernel.KernelHostKt"), directory)
        assertContains(plist, "<key>Label</key><string>${AgentServiceHost.Label}</string>")
        assertContains(plist, "<key>KeepAlive</key><true/>")
        assertContains(plist, "<string>build.reaktor.kernel.KernelHostKt</string>")
        assertContains(plist, "<key>StandardOutPath</key><string>${directory.resolve("kernel.log")}</string>")
        assertFalse("PathState" in plist)
    }

    @Test fun aLegacyReplyReplacesOnlyTheDefaultLabelAndReopensItsWorkspace() = runBlocking {
        val root = Files.createDirectory(directory.resolve("bestbuds")).toString()
        admit(vanishedRoot(), root)
        LegacyLaunchd().use { old ->
            assertEquals(listOf(root), AgentServiceHost.upgrade(listOf("/new/java"), directory, old.jobs))
            assertEquals(listOf("list"), old.legacyRequests)
            assertEquals(listOf("bootout", "bootstrap candidate"), old.changes)
            assertEquals(listOf("list", "open"), old.candidateRequests)
            assertEquals(listOf(HostedWorkspace(root)), AgentServiceHost.hosted(directory))
            assertFalse(Files.exists(directory.resolve("active-label")))
            assertFalse(Files.exists(old.jobs.plist(AgentServiceHost.AlternateLabel)))
            assertTrue(Files.readString(old.plist) == Files.readString(directory.resolve("launch-agent.plist")))
            assertEquals(old.newPid, AgentServiceHost.ask(HostRequest("list"), directory).processId)
        }
    }

    @Test fun aColdUpgradeKeepsTheLegacyJobWhenTheImageCannotBePrepared() = runBlocking {
        LegacyLaunchd().use { old ->
            assertFailsWith<IllegalArgumentException> {
                AgentServiceHost.upgrade(listOf("/new/java", "-cp", directory.resolve("missing.jar").toString()), directory, old.jobs)
            }
            assertTrue(old.changes.isEmpty())
            old.assertLegacyRestored()
        }
    }

    @Test fun aColdUpgradeUnloadsAPartlyBootstrappedCandidateAndRestoresTheLegacyJob() = runBlocking {
        LegacyLaunchd(candidateExit = 5).use { old ->
            val failure = assertFailsWith<IllegalStateException> {
                AgentServiceHost.upgrade(listOf("/new/java"), directory, old.jobs)
            }
            assertContains(failure.message.orEmpty(), "launchctl exit 5")
            assertEquals(listOf("bootout", "bootstrap candidate", "bootout", "bootstrap previous"), old.changes)
            old.assertLegacyRestored()
        }
    }

    @Test fun aColdUpgradeRestoresTheLegacyJobWhenTheCandidateNeverOpensItsControlSocket() = runTest {
        LegacyLaunchd(candidateResponds = false).use { old ->
            assertFailsWith<TimeoutCancellationException> {
                AgentServiceHost.upgrade(listOf("/new/java"), directory, old.jobs)
            }
            assertEquals(listOf("bootout", "bootstrap candidate", "bootout", "bootstrap previous"), old.changes)
            old.assertLegacyRestored()
        }
    }

    @Test fun aColdUpgradeWaitsForAnAsynchronousBootoutBeforeStartingTheCandidate() = runTest {
        LegacyLaunchd(unregisterAfter = 1_000, now = { testScheduler.currentTime }).use { host ->
            AgentServiceHost.upgrade(listOf("/new/java"), directory, host.jobs)
            assertEquals(1_000L, testScheduler.currentTime)
            assertEquals(listOf("bootout", "bootstrap candidate"), host.changes)
            host.assertCandidateServing()
        }
    }

    @Test fun aColdUpgradeWaitsForTheOldPidAfterALongLaunchdStop() = runTest {
        LegacyLaunchd(unregisterAfter = 59_000, exitAfter = 63_000, now = { testScheduler.currentTime }).use { host ->
            AgentServiceHost.upgrade(listOf("/new/java"), directory, host.jobs)
            assertEquals(63_000L, testScheduler.currentTime)
            assertEquals(listOf("bootout", "bootstrap candidate"), host.changes)
            host.assertCandidateServing()
        }
    }

    @Test fun aColdUpgradeContinuesWhenBootoutReturnsAnErrorButStopsTheJob() = runTest {
        LegacyLaunchd(bootoutExit = 5, unregisterAfter = 2_000, now = { testScheduler.currentTime }).use { host ->
            AgentServiceHost.upgrade(listOf("/new/java"), directory, host.jobs)
            assertEquals(2_000L, testScheduler.currentTime)
            assertEquals(listOf("bootout", "bootstrap candidate"), host.changes)
            host.assertCandidateServing()
        }
    }

    @Test fun aColdUpgradeKeepsThePreviousJobWhenTheStopNeverFinishes() = runTest {
        LegacyLaunchd(unregisterAfter = Long.MAX_VALUE, now = { testScheduler.currentTime }).use { host ->
            val failure = assertFailsWith<IllegalStateException> {
                AgentServiceHost.upgrade(listOf("/new/java"), directory, host.jobs)
            }
            assertContains(failure.message.orEmpty(), "before launchd settled")
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(listOf("bootout"), host.changes)
            host.assertLegacyRestored()
        }
    }

    @Test fun aColdUpgradeRestartsThePreviousImageWhenTheStopFinishesDuringRecovery() = runTest {
        LegacyLaunchd(unregisterAfter = 80_000, now = { testScheduler.currentTime }).use { host ->
            assertFailsWith<IllegalStateException> {
                AgentServiceHost.upgrade(listOf("/new/java"), directory, host.jobs)
            }
            assertEquals(80_000L, testScheduler.currentTime)
            assertEquals(listOf("bootout", "bootstrap previous"), host.changes)
            host.assertLegacyRestored()
        }
    }

    @Test fun coldRollbackWaitsForAPartlyStartedCandidateToExitBeforeRestoringThePreviousImage() = runTest {
        LegacyLaunchd(
            candidateExit = 5, candidateResponds = false, bootoutExit = 5,
            unregisterAfter = 1_000, exitAfter = 2_000, now = { testScheduler.currentTime },
        ).use { host ->
            val failure = assertFailsWith<IllegalStateException> {
                AgentServiceHost.upgrade(listOf("/new/java"), directory, host.jobs)
            }
            assertContains(failure.message.orEmpty(), "launchctl exit 5")
            assertEquals(4_000L, testScheduler.currentTime)
            assertEquals(listOf("bootout", "bootstrap candidate", "bootout", "bootstrap previous"), host.changes)
            host.assertLegacyRestored()
        }
    }

    @Test fun liveRollbackWaitsForTheFailedSiblingWithoutStoppingTheServingJob() = runTest {
        val agents = Files.createDirectory(directory.resolve("LaunchAgents"))
        val active = AgentServiceHost.Label
        val sibling = AgentServiceHost.AlternateLabel
        val domain = "gui/test"
        val oldPid = 42_000_100L
        val candidatePid = 42_000_101L
        val plist = Files.writeString(agents.resolve("$active.plist"), "previous")
        var registered = false
        var bootoutAt: Long? = null
        val run: (List<String>, Boolean) -> Pair<Int, String> = { command, _ ->
            when (command[1]) {
                "print" -> when {
                    command.last() == "$domain/$active" -> 0 to "\tstate = running\n\tpid = $oldPid"
                    registered && (bootoutAt?.let { testScheduler.currentTime - it < 1_000 } != false) -> 0 to "\tpid = $candidatePid"
                    else -> 113 to ""
                }
                "bootstrap" -> {
                    assertEquals(agents.resolve("$sibling.plist").toString(), command.last())
                    registered = true
                    5 to ""
                }
                "bootout" -> {
                    assertEquals("$domain/$sibling", command.last())
                    bootoutAt = testScheduler.currentTime
                    5 to ""
                }
                else -> error("Unexpected launchctl action: ${command[1]}")
            }
        }
        val jobs = AgentServiceHost.LaunchAgents(agents, domain, run) { pid ->
            pid == oldPid || (registered && bootoutAt?.let { testScheduler.currentTime - it < 2_000 } != false)
        }
        TestHost(oldPid, 0, mutableListOf()).use { host ->
            assertFailsWith<IllegalStateException> {
                AgentServiceHost.upgrade(listOf("/new/java"), directory, jobs)
            }
            assertEquals(2_000L, testScheduler.currentTime)
            assertTrue(jobs.loaded(active))
            assertFalse(jobs.loaded(sibling))
            assertFalse(Files.exists(jobs.plist(sibling)))
            assertEquals("previous", Files.readString(plist))
            assertEquals(oldPid, AgentServiceHost.ask(HostRequest("list"), directory).processId)
            Socket(InetAddress.getLoopbackAddress(), host.port).use { assertTrue(it.isConnected) }
        }
    }

    @Test fun jobReadsThePidAfterALongClasspath() {
        val label = AgentServiceHost.Label
        val pid = 42_000_100L
        val print = launchdPrint(pid, state = "spawn scheduled")
        val jobs = AgentServiceHost.LaunchAgents(directory, "gui/501", { command, fullOutput ->
            assertEquals(listOf("/bin/launchctl", "print", "gui/501/$label"), command)
            AgentBackgroundService.run(print, fullOutput)
        })
        val (exit, diagnostic) = AgentBackgroundService.run(print)
        assertEquals(0, exit)
        assertEquals(16_000, diagnostic.length)
        assertFalse(diagnostic.contains("\tpid = "))
        val job = assertNotNull(jobs.job(label))
        assertEquals(pid, job.pid)
        assertFalse(job.running)
    }

    @Test fun servingRequiresTheRunningJobWithThePidAfterALongClasspath() {
        val label = AgentServiceHost.Label
        val pid = 42_000_100L
        val print = launchdPrint(pid)
        val jobs = AgentServiceHost.LaunchAgents(directory, "gui/501", { _, fullOutput ->
            AgentBackgroundService.run(print, fullOutput)
        })
        assertTrue(jobs.serving(label, pid))
        assertFalse(jobs.serving(label, pid + 1))
    }

    @Test fun stopWaitsForThePidAfterALongClasspathEvenAfterUnregistration() = runTest {
        val label = AgentServiceHost.Label
        val pid = 42_000_100L
        val print = launchdPrint(pid)
        var registered = true
        val jobs = AgentServiceHost.LaunchAgents(directory, "gui/501", { command, fullOutput ->
            when (command[1]) {
                "print" -> if (registered) AgentBackgroundService.run(print, fullOutput) else 113 to ""
                "bootout" -> {
                    registered = false
                    0 to ""
                }
                else -> error("Unexpected launchctl action: ${command[1]}")
            }
        }) { observedPid -> observedPid == pid && testScheduler.currentTime < 1_000 }
        jobs.stop(label, 0).await()
        assertFalse(registered)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    private fun launchdPrint(pid: Long, state: String = "running"): List<String> {
        val listing = buildString {
            appendLine("gui/501/${AgentServiceHost.Label} = {")
            appendLine("\tstate = $state")
            appendLine("\tprogram = /Applications/Hangar.app/Contents/runtime/Contents/Home/bin/java")
            appendLine("\targuments = {")
            appendLine("\t\t-cp")
            repeat(480) { index ->
                appendLine("\t\t/Applications/Hangar.app/Contents/app/synthetic-dependency-$index-0123456789abcdef0123456789abcdef.jar")
            }
            appendLine("\t}")
            appendLine("\tpid = $pid")
            appendLine("}")
        }
        assertTrue(listing.indexOf("\tpid = ") > 40_000)
        return listOf("/bin/cat", Files.writeString(directory.resolve("launchctl-print.txt"), listing).toString())
    }

    private inner class LegacyLaunchd(
        private val candidateExit: Int = 0,
        private val candidateResponds: Boolean = true,
        private val bootoutExit: Int = 0,
        private val unregisterAfter: Long = 0,
        private val exitAfter: Long = unregisterAfter,
        private val now: () -> Long = { 0 },
    ) : AutoCloseable {
        private val label = AgentServiceHost.Label
        private val domain = "gui/test"
        private val agents = Files.createDirectory(directory.resolve("LaunchAgents"))
        private val previous = AgentServiceHost.configuration(listOf("/old/java"), directory)
        val plist: Path = Files.writeString(agents.resolve("$label.plist"), previous)
        private val mirror = Files.writeString(directory.resolve("launch-agent.plist"), previous)
        private val oldPid = 42_000_100L
        val newPid = 42_000_101L
        private val restoredPid = 42_000_102L
        val legacyRequests = CopyOnWriteArrayList<String>()
        val candidateRequests = CopyOnWriteArrayList<String>()
        val changes = mutableListOf<String>()
        private var loaded: TestHost? = TestHost(oldPid, 0, legacyRequests, legacy = true)
        private val port = requireNotNull(loaded).port
        private var stopStarted: Long? = null
        val jobs = AgentServiceHost.LaunchAgents(agents, domain, { command, _ -> launchctl(command) }) { pid ->
            finishStop()
            loaded?.pid == pid
        }

        private fun finishStop() {
            val started = stopStarted ?: return
            if (now() - started < exitAfter) return
            loaded?.close()
            loaded = null
            stopStarted = null
        }

        private fun launchctl(command: List<String>): Pair<Int, String> = when (command[1]) {
            "print" -> {
                finishStop()
                val process = loaded?.pid
                val registered = stopStarted?.let { now() - it < unregisterAfter } != false
                if (command.last() == "$domain/$label" && process != null && registered) 0 to "\tstate = running\n\tpid = $process"
                else 113 to ""
            }
            "bootout" -> {
                assertEquals("$domain/$label", command.last())
                assertNotNull(loaded)
                assertNull(stopStarted)
                stopStarted = now()
                changes += "bootout"
                bootoutExit to ""
            }
            "bootstrap" -> {
                assertEquals(listOf(domain, plist.toString()), command.drop(2))
                assertNull(loaded)
                val restoring = Files.readString(plist) == previous
                changes += if (restoring) "bootstrap previous" else "bootstrap candidate"
                loaded = if (restoring) TestHost(restoredPid, port, legacyRequests, legacy = true)
                    else TestHost(newPid, port, candidateRequests, responds = candidateResponds)
                (if (restoring) 0 else candidateExit) to ""
            }
            else -> error("Unexpected launchctl action: ${command[1]}")
        }

        fun assertLegacyRestored() {
            assertTrue(Files.readString(plist) == previous)
            assertTrue(Files.readString(mirror) == previous)
            assertServing(if ("bootstrap previous" in changes) restoredPid else oldPid)
        }

        fun assertCandidateServing() {
            assertContains(Files.readString(plist), "/new/java")
            assertEquals(Files.readString(plist), Files.readString(mirror))
            assertServing(newPid)
        }

        private fun assertServing(pid: Long) {
            assertEquals(pid, AgentServiceHost.ask(HostRequest("list"), directory).processId)
            assertTrue(jobs.loaded(label))
            assertFalse(jobs.loaded(AgentServiceHost.AlternateLabel))
            assertFalse(Files.exists(jobs.plist(AgentServiceHost.AlternateLabel)))
            Socket(InetAddress.getLoopbackAddress(), port).use { assertTrue(it.isConnected) }
        }

        override fun close() { loaded?.close() }
    }

    private inner class TestHost(
        val pid: Long, port: Int, actions: MutableList<String>, legacy: Boolean = false, responds: Boolean = true,
    ) : AutoCloseable {
        private val door = ServerSocket(port, 1, InetAddress.getLoopbackAddress())
        val port = door.localPort
        private val channel = FileChannel.open(directory.resolve("host.lock"), CREATE, WRITE)
        private val lock = channel.lock()
        private val socket = directory.resolve("control.sock")
        private val server = if (responds) ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket)) else null
        private val thread = server?.let { listener ->
            Thread.ofVirtual().start {
                while (listener.isOpen) {
                    val client = try { listener.accept() } catch (_: ClosedChannelException) { break }
                    client.use {
                        val line = Channels.newReader(client, Charsets.UTF_8).buffered().readLine() ?: return@use
                        val action = ConductorJson.decodeFromString(HostRequest.serializer(), line).action
                        actions += action
                        val reply = when {
                            action == "list" && !legacy -> ConductorJson.encodeToString(HostReply.serializer(),
                                HostReply(true, processId = pid, backends = mapOf(9318 to door.localPort)))
                            action == "list" || action == "open" -> """{"ok":true,"processId":$pid}"""
                            else -> """{"ok":false,"processId":$pid,"failure":"Unknown kernel host request $action"}"""
                        }
                        Channels.newWriter(client, Charsets.UTF_8).apply { write(reply + "\n"); flush() }
                    }
                }
            }
        }

        override fun close() {
            server?.close()
            thread?.join(2000)
            Files.deleteIfExists(socket)
            door.close()
            lock.release()
            channel.close()
        }
    }

    @Test fun anInactiveLoadedJobWithoutTheLockLeavesTheDoorAloneAndUnloadsItself() {
        val agents = Files.createDirectory(directory.resolve("LaunchAgents"))
        val active = AgentServiceHost.AlternateLabel
        val stale = AgentServiceHost.Label
        Files.writeString(directory.resolve("active-label"), active)
        val activePlist = Files.writeString(agents.resolve("$active.plist"), "active job")
        val stalePlist = Files.writeString(agents.resolve("$stale.plist"), "stale job")
        val unloaded = mutableListOf<String>()
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { door ->
            door.soTimeout = 2_000
            FileChannel.open(directory.resolve("host.lock"), CREATE, WRITE).use { owner -> owner.lock().use {
                val obsolete = AgentHostReplacement.create(directory, HostBackends(Long.MAX_VALUE, mapOf(door.localPort to 15001)))
                obsolete.release()
                AgentServiceHost.serve(directory, label = stale, replacementToken = obsolete.token, launchAgents = agents,
                    unload = { label, _ -> unloaded += label; true }, open = { error("The stale job opened a workspace") }) { _, _ ->
                    error("The stale job tried to bind the door")
                }
                Socket(loopback, door.localPort).use { request -> door.accept().use { assertTrue(request.isConnected && it.isConnected) } }
            } }
        }
        assertEquals(listOf(stale), unloaded)
        assertTrue(Files.isRegularFile(activePlist))
        assertFalse(Files.exists(stalePlist))
    }

    @Test fun workspaceOpenFailureFormatterIncludesClassCauseChainAndStackFrames() {
        val rootCause = java.io.IOException("Permission denied")
        val problem = IllegalStateException("Check failed.", rootCause)
        val formatted = dev.shibasis.reaktor.conductor.workspace.service.formatWorkspaceOpenFailure("/tmp/example-workspace", problem)
        assertContains(formatted, "Could not open /tmp/example-workspace: java.lang.IllegalStateException: Check failed.")
        assertContains(formatted, "Caused by: java.io.IOException: Permission denied")
        assertContains(formatted, "\n  at ")
    }

    @Test fun aColdUpgradePrunesStaleRuntimeImagesBeyondCurrentAndRollback() = runBlocking {
        val image = Files.createDirectories(directory.resolve("runtime"))
        val manifests = Files.createDirectories(image.resolve("manifests"))
        val now = System.currentTimeMillis()
        val olderJar = image.resolve("1".repeat(64) + ".jar").also { Files.writeString(it, "old") }
        val olderManifest = manifests.resolve("1.json").also {
            Files.writeString(it, olderJar.toString())
            Files.setLastModifiedTime(it, java.nio.file.attribute.FileTime.fromMillis(now - 30_000L))
        }
        val rollbackJar = image.resolve("2".repeat(64) + ".jar").also { Files.writeString(it, "rollback") }
        val rollbackManifest = manifests.resolve("2.json").also {
            Files.writeString(it, rollbackJar.toString())
            Files.setLastModifiedTime(it, java.nio.file.attribute.FileTime.fromMillis(now - 20_000L))
        }
        val currentJar = image.resolve("3".repeat(64) + ".jar").also { Files.writeString(it, "current") }
        val currentManifest = manifests.resolve("3.json").also {
            Files.writeString(it, currentJar.toString())
            Files.setLastModifiedTime(it, java.nio.file.attribute.FileTime.fromMillis(now - 10_000L))
        }
        LegacyLaunchd().use { old ->
            AgentServiceHost.upgrade(listOf("/new/java"), directory, old.jobs)
            assertFalse(Files.exists(olderJar), "Stale jar beyond current + rollback should be pruned")
            assertFalse(Files.exists(olderManifest), "Stale manifest beyond current + rollback should be pruned")
            assertTrue(Files.exists(rollbackJar) && Files.exists(rollbackManifest))
            assertTrue(Files.exists(currentJar) && Files.exists(currentManifest))
        }
    }

    @Test fun aReleasedReplacementRemovesTheOldPlistBeforeItsGracePeriodEnds() {
        val agents = Files.createDirectory(directory.resolve("LaunchAgents"))
        val previous = AgentServiceHost.Label
        val current = AgentServiceHost.AlternateLabel
        val oldPlist = Files.writeString(agents.resolve("$previous.plist"), "old job")
        Files.writeString(agents.resolve("$current.plist"), "new job")
        val backends = mapOf(9318 to 15001)
        val replacement = AgentHostReplacement.create(directory, HostBackends(ProcessHandle.current().pid(), backends))
        replacement.release()
        val unloaded = CopyOnWriteArrayList<String>()
        val finished = CompletableFuture<Unit>()
        val candidate = Thread.startVirtualThread {
            try {
                AgentServiceHost.serve(directory, label = current, replacementToken = replacement.token, launchAgents = agents,
                    unload = { label, _ -> unloaded += label; true }, open = { null }) { backendsToForward, start ->
                    assertTrue(backendsToForward.isEmpty())
                    start(AgentHostFront(backends, {}, { true }, {}, {}, {}, {}))
                }
                finished.complete(Unit)
            } catch (failure: Throwable) {
                finished.completeExceptionally(failure)
            }
        }
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!finished.isDone && Files.exists(oldPlist) && System.nanoTime() < until) Thread.sleep(10)
            assertFalse(Files.exists(oldPlist))
            assertEquals(current, AgentServiceHost.activeLabel(directory))
            assertEquals("new job", Files.readString(directory.resolve("launch-agent.plist")))
            assertTrue(unloaded.isEmpty())
        } finally {
            candidate.interrupt()
            finished.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun coldStartBootsOnlyPrimaryWorkspaceAndOpensSecondaryOnDemand() {
        val alpha = root("alpha")
        val beta = root("beta")
        val gamma = root("gamma")
        admit(alpha, beta, gamma)
        val opened = CopyOnWriteArrayList<String>()
        val openerRef = java.util.concurrent.atomic.AtomicReference<((String, Long) -> Boolean)?>(null)
        AgentServiceHostProcess(
            directory = directory,
            open = { workspace ->
                opened += workspace.root
                AutoCloseable { closed += workspace.root }
            },
            primaryWorkspace = { beta },
            onControlReady = { openerRef.set(it) },
        ).also { Thread(it::run, "test/host-primary").apply { isDaemon = true }.start() }.use {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (opened.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            // Poll briefly to verify secondary workspaces are NOT booted eagerly.
            Thread.sleep(150)
            assertEquals(listOf(beta), opened.toList())
            val states = AgentServiceHost.ask(HostRequest("list"), directory).workspaces
            assertEquals(listOf(beta), states.map { it.root })
            assertTrue(states.single().serving)

            val opener = assertNotNull(openerRef.get())
            assertTrue(opener(alpha, 5_000L))
            assertEquals(setOf(beta, alpha), opened.toSet())
            assertFalse(gamma in opened)
        }
    }

    @Test fun availableWorkspacesDeduplicatesCanonicalRootsAndDropsVanished() {
        val real = Files.createDirectories(directory.resolve("canonical-target"))
        val alias = Files.createSymbolicLink(directory.resolve("symlink-target"), real)
        val vanished = vanishedRoot()
        Files.writeString(
            directory.resolve("workspaces.json"),
            ConductorJson.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(HostedWorkspace.serializer()),
                listOf(
                    HostedWorkspace(real.toString(), plus = false),
                    HostedWorkspace(vanished),
                    HostedWorkspace(alias.toString(), plus = true),
                ),
            ),
        )
        val available = AgentServiceHost.availableWorkspaces(directory) {}
        assertEquals(1, available.size)
        assertTrue(available.single().plus)
    }

    @Test fun peerDisconnectAndMalformedControlRequestsNeverEscapeUncaught() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val openEntered = java.util.concurrent.CountDownLatch(1)
        val releaseOpen = java.util.concurrent.CountDownLatch(1)
        val ws = root("disconnect-test")
        admit(ws)
        try {
            AgentServiceHostProcess(
                directory = directory,
                open = {
                    openEntered.countDown()
                    releaseOpen.await(5, TimeUnit.SECONDS)
                    AutoCloseable {}
                },
            ).also { Thread(it::run, "test/host-disconnect").apply { isDaemon = true }.start() }.use {
                val socketPath = directory.resolve("control.sock")
                java.nio.channels.SocketChannel.open(UnixDomainSocketAddress.of(socketPath)).use { }

                java.nio.channels.SocketChannel.open(UnixDomainSocketAddress.of(socketPath)).use { channel ->
                    Channels.newWriter(channel, Charsets.UTF_8).apply {
                        write("{not valid json\n")
                        flush()
                    }
                    val line = Channels.newReader(channel, Charsets.UTF_8).buffered().readLine()
                    assertNotNull(line)
                    assertFalse(ConductorJson.decodeFromString(HostReply.serializer(), line).ok)
                }

                java.nio.channels.SocketChannel.open(UnixDomainSocketAddress.of(socketPath)).use { channel ->
                    val payload = ConductorJson.encodeToString(HostRequest.serializer(), HostRequest("open", ws)) + "\n"
                    Channels.newWriter(channel, Charsets.UTF_8).apply {
                        write(payload)
                        flush()
                    }
                    assertTrue(openEntered.await(5, TimeUnit.SECONDS))
                }
                releaseOpen.countDown()

                assertTrue(AgentServiceHost.ask(HostRequest("open", ws), directory).ok)
                assertTrue(AgentServiceHost.ask(HostRequest("list"), directory).ok)
            }
            assertTrue(uncaught.isEmpty(), "Peer disconnect must never escape uncaught: $uncaught")
        } finally {
            releaseOpen.countDown()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test fun showAndEnsureSucceedImmediatelyWhilePrimaryWorkspaceIsStillOpening() {
        val openEntered = java.util.concurrent.CountDownLatch(1)
        val releaseOpen = java.util.concurrent.CountDownLatch(1)
        val shown = java.util.concurrent.CountDownLatch(1)
        val primary = root("slow-primary")
        admit(primary)
        try {
            AgentServiceHostProcess(
                directory = directory,
                open = {
                    openEntered.countDown()
                    releaseOpen.await(10, TimeUnit.SECONDS)
                    AutoCloseable {}
                },
                show = { shown.countDown() },
                primaryWorkspace = { primary },
            ).also { Thread(it::run, "test/host-cold-show").apply { isDaemon = true }.start() }.use {
                assertTrue(openEntered.await(5, TimeUnit.SECONDS))
                assertTrue(AgentServiceHost.show(directory), "show must not block on primary workspace open")
                assertTrue(shown.await(2, TimeUnit.SECONDS))
                val ensured = AgentServiceHost.ask(HostRequest("ensure", primary), directory, patienceMillis = 2_000L)
                assertTrue(ensured.ok, "ensure must return immediately while workspace opens in background")
                releaseOpen.countDown()
                val opened = AgentServiceHost.ask(HostRequest("open", primary), directory, patienceMillis = 5_000L)
                assertTrue(opened.ok)
            }
        } finally {
            releaseOpen.countDown()
        }
    }
}
