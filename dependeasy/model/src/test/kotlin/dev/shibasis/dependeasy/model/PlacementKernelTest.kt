package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.workspace.ModuleEdge
import dev.shibasis.dependeasy.model.workspace.PlacementKernel
import dev.shibasis.dependeasy.model.workspace.PlacementReport
import dev.shibasis.dependeasy.planes.Crossing
import dev.shibasis.dependeasy.planes.Known
import dev.shibasis.dependeasy.planes.Move
import dev.shibasis.dependeasy.planes.NoApiFile
import dev.shibasis.dependeasy.planes.Placement
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.PrivateUse
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import dev.shibasis.dependeasy.planes.Stage
import dev.shibasis.dependeasy.planes.UnstableUse
import dev.shibasis.dependeasy.planes.Visibility
import dev.shibasis.dependeasy.planes.removedBy
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class PlacementKernelTest {
    private fun fixture(baseline: List<Known> = emptyList(), open: Plane = Plane.Data) = PlaneTable("fixture", "dev.fixture", listOf(
        Placement("open", open, Visibility.Public, Stage.Stable),
        Placement("closed", Plane.Origin, Visibility.Private, Stage.Stable),
        Placement("young", Plane.Origin, Visibility.Public, Stage.Experimental),
        Placement("settled", Plane.Origin, Visibility.Public, Stage.Stable),
        Placement("growing", Plane.Origin, Visibility.Public, Stage.Beta)),
        baseline = baseline, privateGroups = setOf("example.consumer"))

    private val fixture = fixture()

    private fun report(module: String, vararg edges: String, apiFile: Boolean = false, table: PlaneTable = ReaktorPlanes) =
        PlacementKernel.report(table, module, edges.map(ModuleEdge::parse), apiFile)

    @Test fun planesUseOnlyEarlierPlanesAsAccepted() {
        val accepted = mapOf(
            Plane.Origin to "", Plane.Data to "Origin", Plane.Surface to "Origin", Plane.Machines to "Origin",
            Plane.Identity to "Origin Data", Plane.Build to "Origin Machines", Plane.Work to "Origin Data Identity",
            Plane.Cloud to "Origin Data Identity Work Build Machines", Plane.Views to "Origin Surface Work Build",
            Plane.Observability to "Origin Data Work Machines", Plane.Platform to "Origin Data Surface Identity Work Cloud Observability",
            Plane.Agentic to "Origin Data Identity Work Build Machines Cloud Observability")
        assertEquals(accepted.mapValues { (_, uses) -> uses.split(' ').filter(String::isNotEmpty).map(Plane::valueOf).toSet() },
            Plane.entries.associateWith { it.uses })
        Plane.entries.forEach { plane -> assertTrue(plane.uses.all { it < plane }, "$plane uses a later plane") }
        assertEquals(listOf("plane-origin", "plane-data", "plane-surface", "plane-machines", "plane-identity", "plane-build", "plane-work", "plane-cloud", "plane-views",
            "plane-observability", "plane-platform", "plane-agentic"), Plane.entries.map { it.folder })
    }

    @Test fun theReaktorTableHoldsTodaysValues() {
        assertEquals(emptyList(), ReaktorPlanes.problems())
        assertTrue(ReaktorPlanes.modules.all { it.stage == Stage.Experimental })
        assertEquals(
            emptyList(),
            ReaktorPlanes.modules.filter { it.visibility == Visibility.Private }.map { it.module },
        )
        val accepted = mapOf(
            Plane.Origin to "reaktor-core reaktor-v3 reaktor-state reaktor-graph-port reaktor-graph-runtime reaktor-actor reaktor-graph reaktor-service reaktor-io reaktor-rffi reaktor-ffi reaktor-struct reaktor-ksp reaktor-compiler-plugin reaktor-crypto",
            Plane.Data to "reaktor-db reaktor-databases",
            Plane.Surface to "reaktor-surface reaktor-surface-compose reaktor-ui reaktor-tactile",
            Plane.Views to "compose-flow reaktor-blueprint reaktor-code-editor",
            Plane.Identity to "reaktor-auth-core reaktor-auth-contract reaktor-auth reaktor-secrets reaktor-security reaktor-unlock",
            Plane.Work to "reaktor-work reaktor-work-graph reaktor-docs reaktor-gate reaktor-hitl",
            Plane.Agentic to "reaktor-mcp reaktor-conductor reaktor-exemplar",
            Plane.Build to "reaktor-code",
            Plane.Machines to "reaktor-cluster reaktor-idb reaktor-devices",
            Plane.Cloud to "reaktor-cloud reaktor-cloudflare",
            Plane.Platform to "reaktor-web reaktor-media reaktor-pdf reaktor-location reaktor-sensors reaktor-health reaktor-notification " +
                "reaktor-notification-fcm reaktor-notification-service reaktor-google reaktor-devtools-compose reaktor-playback " +
                "reaktor-notification-sealed reaktor-notification-listener reaktor-widget reaktor-pdf-box",
            Plane.Observability to "reaktor-telemetry reaktor-performance reaktor-devtools reaktor-analytics")
        val placed = ReaktorPlanes.modules.mapNotNull { placement -> placement.plane?.let { it to placement.module } }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
        assertEquals(accepted.mapValues { it.value.split(' ').toSet() }, placed)
        assertTrue(ReaktorPlanes.modules.all { it.plane != null })
        assertEquals(0, ReaktorPlanes.baseline.size)
        assertTrue(ReaktorPlanes.baseline.all { it.finding is Crossing && it.move != null })
    }

    @Test fun aCrossingNamesTheModuleItsPlaneTheDependencyAndItsPlane() {
        assertEquals(listOf("reaktor-core (Origin) uses reaktor-db (Data) through commonMainApi, jvmMainImplementation: Origin may use nothing."),
            report("reaktor-core", "reaktor-db|jvmMainImplementation", "reaktor-db|commonMainApi").violations)
        assertEquals(listOf("reaktor-cluster (Machines) uses reaktor-auth (Identity) through jvmMainApi: Machines may use Origin."),
            report("reaktor-cluster", "reaktor-auth|jvmMainApi").violations)
        assertEquals(listOf("reaktor-blueprint (Views) uses reaktor-db (Data) through commonMainApi: Views may use Origin, Surface, Build and Work."),
            report("reaktor-blueprint", "reaktor-db|commonMainApi").violations)
    }

    @Test fun allowedUsesPassAndTestsMayUseAnyPlane() {
        assertEquals(PlacementReport(emptyList(), emptyList(), emptyList(), emptyList()), report("reaktor-media",
            "reaktor-ui|commonMainApi", "reaktor-io|commonMainApi", "reaktor-media|kotlinJsLibrary",
            "reaktor-conductor|jvmTestImplementation", "org.jetbrains.kotlin:kotlin-stdlib|commonMainImplementation"))
    }

    private val planned = fixture(listOf(Crossing("settled", Plane.Origin, "open", Plane.Data) removedBy Move.GraphTheme))

    @Test fun plannedCrossingsPassAndNameTheirMove() {
        val found = report("settled", "open|commonMainApi", apiFile = true, table = planned)
        assertEquals(emptyList(), found.violations)
        assertEquals(emptyList(), found.stale)
        assertEquals(listOf("settled (Origin) uses open (Data) through commonMainApi: a planned crossing that " +
            "PLANES.md move 1 (reaktor-graph stops using ui.themed) removes."), found.known)
    }

    @Test fun aPlannedCrossingThatNoLongerHappensIsReported() {
        val found = report("settled", "open|jvmTestImplementation", apiFile = true, table = planned)
        assertEquals(emptyList(), found.violations)
        assertEquals(emptyList(), found.known)
        assertEquals(listOf("The baseline lists settled (Origin) using open (Data) until PLANES.md move 1 " +
            "(reaktor-graph stops using ui.themed), but that no longer happens: delete its entry."), found.stale)
    }

    @Test fun theBaselineCoversEveryRuleAndRecordsPlanes() {
        val baseline = listOf(
            Known(PrivateUse("open", "closed")),
            Known(UnstableUse("open", "young", Stage.Experimental)),
            NoApiFile("growing", Stage.Beta) removedBy Move.AtlasAndEngines,
            Known(Crossing("settled", Plane.Origin, "open", Plane.Data)))
        val known = fixture(baseline)
        assertEquals(emptyList(), known.problems())
        val open = report("open", "closed|commonMainApi", "young|commonMainApi", apiFile = true, table = known)
        assertEquals(emptyList(), open.violations)
        assertEquals(listOf("open (public) uses closed (private) through commonMainApi: recorded in the baseline.",
            "open (stable) uses young (experimental) through commonMainApi: recorded in the baseline."), open.known)
        assertEquals(listOf("growing is beta and carries no API file: recorded in the baseline until PLANES.md move 9 " +
            "(the Atlas and the work paper's reference engines come in)."), report("growing", table = known).known)
        assertEquals(listOf("settled (Origin) uses open (Data) through commonMainApi: recorded in the baseline."),
            report("settled", "open|commonMainApi", apiFile = true, table = known).known)
        val replaced = fixture(baseline, open = Plane.Surface)
        assertEquals(listOf("the baseline lists settled (Origin) using open (Data), but the table places open in Surface: " +
            "record it with today's planes"), replaced.problems())
        val moved = report("settled", "open|commonMainApi", apiFile = true, table = replaced)
        assertEquals(listOf("settled (Origin) uses open (Surface) through commonMainApi: Origin may use nothing."), moved.violations)
        assertEquals(listOf("Known(Crossing(\"settled\", Origin, \"open\", Surface)),"), moved.entries)
        assertEquals(listOf("The baseline lists settled (Origin) using open (Data), but that no longer happens: delete its entry."), moved.stale)
        assertEquals(listOf("Known(PrivateUse(\"open\", \"closed\")),", "Known(UnstableUse(\"open\", \"young\", Experimental)),"),
            report("open", "closed|commonMainApi", "young|commonMainApi", apiFile = true, table = fixture).entries)
        assertEquals(listOf("Known(NoApiFile(\"growing\", Beta)),"), report("growing", table = fixture).entries)
    }

    @Test fun aModuleWithoutAPlaneMayUseOnlyOriginAndNothingMayUseIt() {
        val leaving = PlaneTable("fixture", "dev.fixture", listOf(
            Placement("leaving", null, Visibility.Public, Stage.Experimental, Move.ToolingSplit),
            Placement("settled", Plane.Origin, Visibility.Public, Stage.Experimental),
            Placement("open", Plane.Data, Visibility.Public, Stage.Experimental),
            Placement("machine", Plane.Machines, Visibility.Public, Stage.Experimental)))
        assertEquals(emptyList(), report("leaving", "settled|commonMainApi", table = leaving).violations)
        assertEquals(listOf("leaving (no plane, it leaves by PLANES.md move 4) uses open (Data) through jvmMainApi: " +
            "a module without a plane may use only Origin."), report("leaving", "open|jvmMainApi", table = leaving).violations)
        assertEquals(listOf("machine (Machines) uses leaving (no plane, it leaves by PLANES.md move 4) through " +
            "commonMainApi: no module may use one without a plane."), report("machine", "leaving|commonMainApi", table = leaving).violations)
    }

    @Test fun exemptModulesAndCoordinatesCountAsModules() {
        val exemptTable = PlaneTable(
            build = "fixture",
            group = "dev.fixture",
            modules = listOf(
                Placement("origin-mod", Plane.Origin, Visibility.Public, Stage.Experimental),
                Placement("build-proc", Plane.Build, Visibility.Public, Stage.Experimental),
            ),
            exempt = setOf("build-proc"),
        )
        assertEquals(emptyList(), report("origin-mod", "build-proc|kspCommonMainMetadata", table = exemptTable).violations)
        assertEquals(listOf("reaktor-core (Origin) uses reaktor-db (Data) through jvmMainImplementation: Origin may use nothing."),
            report("reaktor-core", "dev.shibasis:reaktor-db|jvmMainImplementation").violations)
    }

    @Test fun aPublicModuleNeverDependsOnAPrivateOneEvenInTests() {
        val result = report(
            "open",
            "closed|commonMainApi",
            "example.consumer.app:design|jvmTestImplementation",
            "example.consumerish:tool|commonMainApi",
            apiFile = true,
            table = fixture,
        )
        val rule = "a public module never depends on a private one."
        assertEquals(
            listOf(
                "open (public) uses closed (private) through commonMainApi: $rule",
                "open (public) uses example.consumer.app:design (private) through jvmTestImplementation: $rule",
            ),
            result.violations,
        )
        assertEquals(emptyList(), report("closed", "settled|commonMainApi", apiFile = true, table = fixture).violations)
    }

    @Test fun aStableModuleDependsOnlyOnStableModulesAndStagesCarryApiFiles() {
        assertEquals(listOf("open (stable) uses young (experimental) through commonMainApi: a stable module depends only on stable modules."),
            report("open", "young|commonMainApi", "settled|commonMainApi", "young|jvmTestImplementation", apiFile = true, table = fixture).violations)
        assertEquals(listOf("open is stable and carries no API file: run ./gradlew :open:updateKotlinAbi and commit its api folder."),
            report("open", "settled|commonMainApi", table = fixture).violations)
        assertEquals(listOf("growing is beta and carries no API file: run ./gradlew :growing:updateKotlinAbi and commit its api folder."),
            report("growing", "young|commonMainApi", table = fixture).violations)
        assertEquals(emptyList(), report("young", table = fixture).violations)
    }

    @Test fun testConfigurationsAreRecognisedByWord() {
        assertEquals(listOf(true, true, true, true, true, false, false, false),
            listOf("jvmTestImplementation", "testImplementation", "androidUnitTestImplementation", "commonTestApi", "kspJvmTest",
                "commonMainApi", "latestImplementation", "attestationApi").map { ModuleEdge("x", it).test })
        assertEquals(ModuleEdge("dev.shibasis:reaktor-db", "jvmMainApi"), ModuleEdge.parse("dev.shibasis:reaktor-db|jvmMainApi"))
    }

    @Test fun tableProblemsAreNamed() {
        val broken = PlaneTable("fixture", "dev.fixture", listOf(
            Placement("a", Plane.Origin, Visibility.Public, Stage.Experimental),
            Placement("a", Plane.Data, Visibility.Public, Stage.Experimental),
            Placement("b", null, Visibility.Public, Stage.Experimental),
            Placement("c", Plane.Data, Visibility.Public, Stage.Experimental),
            Placement("d", Plane.Origin, Visibility.Public, Stage.Experimental)),
            baseline = listOf(
                Crossing("c", Plane.Data, "d", Plane.Origin) removedBy Move.GraphTheme,
                Known(Crossing("a", Plane.Origin, "missing", Plane.Data)),
                Known(UnstableUse("c", "a", Stage.Stable)),
                Known(NoApiFile("c", Stage.Experimental)),
                Known(Crossing("c", Plane.Origin, "b", null)),
                Known(PrivateUse("c", "example.consumer:x")),
                Known(PrivateUse("c", "example.consumer:x"))),
            exempt = setOf("ghost"))
        assertEquals(listOf("a is placed more than once", "b needs either a plane or the move it leaves by, not both",
            "exempt module ghost is not in the table",
            "the baseline lists c (Data) using d (Origin), which breaks no rule, so it needs no entry",
            "the baseline lists a (Origin) using missing (Data), but the table does not place missing",
            "the baseline lists c (stable) using a (stable), which breaks no rule, so it needs no entry",
            "the baseline lists c (experimental) without an API file, which breaks no rule, so it needs no entry",
            "the baseline lists c (Origin) using b (no plane), but the table places c in Data: record it with today's planes",
            "the baseline lists c (public) using example.consumer:x (private) more than once"), broken.problems())
    }

    @Test fun verifyWritesPlannedCrossingsAndFailsOnViolations() {
        val directory = createTempDirectory("placement").toFile()
        val result = directory.resolve("checks/verifyPlacement.txt")
        val logged = mutableListOf<String>()
        PlacementKernel.verify(planned, "settled", listOf(ModuleEdge("open", "commonMainApi")), true, result,
            { logged += it }) { fail(it) }
        assertEquals("verified\n${logged.single()}\n", result.readText())
        val error = assertFailsWith<IllegalStateException> {
            PlacementKernel.verify(ReaktorPlanes, "reaktor-core", listOf(ModuleEdge("reaktor-db", "commonMainApi")), false, result, {}, {})
        }
        assertEquals("reaktor-core breaks the module rules of PLANES.md:\n" +
            "  reaktor-core (Origin) uses reaktor-db (Data) through commonMainApi: Origin may use nothing.\n" +
            "Fix each one, or record it as known in the baseline of ReaktorPlanes:\n" +
            "  Known(Crossing(\"reaktor-core\", Origin, \"reaktor-db\", Data)),", error.message)
        assertFalse(result.exists())
        directory.deleteRecursively()
    }
}
