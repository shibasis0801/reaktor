package dev.shibasis.dependeasy.model.planes

import dev.shibasis.dependeasy.planes.ModuleGraph
import dev.shibasis.dependeasy.planes.ModuleProfile
import dev.shibasis.dependeasy.planes.Placement
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.ProjectDirectoryInputs
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import dev.shibasis.dependeasy.planes.Stage
import dev.shibasis.dependeasy.planes.Visibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ModuleProfileTest {
    @Test
    fun defaultAndFullKeepTheCompleteCatalog() {
        for (name in listOf(null, "all", "full")) {
            val selected = ModuleProfile.parse(name).select(ReaktorPlanes)
            assertEquals(ReaktorPlanes.modules, selected)
            assertEquals(64, selected.map(Placement::module).distinct().size)
        }
        for (name in listOf("", "Core", "platforms", "core,platform")) {
            assertFailsWith<IllegalStateException> { ModuleProfile.parse(name) }
        }
    }

    @Test
    fun inventoryRejectsMissingDuplicateAndUnplacedBuildScripts() {
        val directories = ReaktorPlanes.modules.map { "${it.plane?.folder}/${it.module}" }
        ModuleProfile.All.checkDirectories(ReaktorPlanes, directories.reversed())
        val invalid = listOf(directories.drop(1), directories + directories.first(), directories + "plane-data/ghost")
        for (paths in invalid) {
            assertFailsWith<IllegalArgumentException> { ModuleProfile.All.checkDirectories(ReaktorPlanes, paths) }
        }
    }

    @Test
    fun coreBudgetKeepsLiveProcessorAndNativeDependencies() {
        val core = ModuleProfile.parse("core").select(ReaktorPlanes).map(Placement::module).toSet()
        val platform = ModuleProfile.parse("platform").select(ReaktorPlanes).map(Placement::module).toSet()
        val all = ReaktorPlanes.modules.map(Placement::module).toSet()
        assertEquals(35, core.size)
        assertTrue(core.containsAll(listOf("reaktor-ffi", "reaktor-struct", "reaktor-ksp", "reaktor-compiler-plugin")))
        assertTrue("reaktor-flexbuffer" !in all && "reaktor-compiler" !in all)
        assertTrue(platform.containsAll(core))
        assertEquals(28, (platform - core).size)
        assertTrue((platform - core).containsAll(listOf("reaktor-mcp", "reaktor-conductor", "reaktor-security")))
        assertEquals(setOf("reaktor-tactile"), all - platform)
    }

    @Test
    fun resourceAndFixtureDirectoriesAreIncludedWithoutResolvingArtifacts() {
        val script = """
            val tools = project(":tools").projectDir.resolve("tooling")
            val data = project(":data").layout.projectDirectory.dir("fixtures")
            // project(":removed").projectDir
            /* project(":obsolete").layout.projectDirectory */
            implementation(project(":library"))
        """.trimIndent()
        assertEquals(setOf("tools", "data"), ProjectDirectoryInputs.modules(script))
    }

    @Test
    fun incompleteOrDanglingDeclarationsFailClosed() {
        val core = ModuleProfile.Core.select(ReaktorPlanes)
        val edges = core.associate { it.module to emptyList<String>() }
        assertFailsWith<IllegalArgumentException> { ModuleGraph(core, edges - "reaktor-code") }
        assertFailsWith<IllegalArgumentException> { ModuleGraph(core + core.first(), edges) }
        assertFailsWith<IllegalArgumentException> { ModuleGraph(core, edges + ("extra" to emptyList())) }
        val missing = edges + ("reaktor-code" to listOf("reaktor-cloud"))
        assertFailsWith<IllegalArgumentException> { ModuleGraph(core, missing) }
    }

    @Test
    fun publicClosureReportsShortestPathsAcrossCyclesAndKeepsInventoryStable() {
        val modules = listOf(
            Placement("api", Plane.Origin, Visibility.Public, Stage.Experimental),
            Placement("middle", Plane.Origin, Visibility.Public, Stage.Experimental),
            Placement("closed", Plane.Origin, Visibility.Private, Stage.Experimental),
        )
        val edges = mapOf("api" to listOf("middle"), "middle" to listOf("closed", "api"), "closed" to listOf("api"))
        val graph = ModuleGraph(modules, edges)
        assertEquals(listOf(listOf("api", "middle", "closed"), listOf("middle", "closed")), graph.privatePaths())
        val reordered = ModuleGraph(modules.reversed(), edges.mapValues { it.value.reversed() })
        assertEquals(graph.inventory(), reordered.inventory())
        assertTrue(ModuleGraph(modules, edges + ("middle" to listOf("api"))).privatePaths().isEmpty())
    }
}
