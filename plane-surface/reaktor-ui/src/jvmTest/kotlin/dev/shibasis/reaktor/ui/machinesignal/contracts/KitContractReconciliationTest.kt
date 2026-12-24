package dev.shibasis.reaktor.ui.machinesignal.contracts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.core.truth.Fact
import dev.shibasis.reaktor.core.truth.TruthClass
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.compose.LocalSurfaceStudio
import dev.shibasis.reaktor.surface.compose.SurfaceContractCatalog
import dev.shibasis.reaktor.surface.compose.reaktorElement
import dev.shibasis.reaktor.surface.compose.target.StudioTarget
import dev.shibasis.reaktor.surface.target.ViewportMetrics
import dev.shibasis.reaktor.ui.machinesignal.ContextBar
import dev.shibasis.reaktor.ui.machinesignal.KeyValueRow
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSnapshot
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import dev.shibasis.reaktor.ui.machinesignal.NotWiredYet
import dev.shibasis.reaktor.ui.machinesignal.RoundDot
import dev.shibasis.reaktor.ui.machinesignal.StatusDot
import dev.shibasis.reaktor.ui.machinesignal.StatusPill
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalTestApi::class)
class KitContractReconciliationTest {
    @Test
    fun allMachineSignalModesReconcileSurfaceAndKitContractsWithZeroFindings() {
        val snapshots = listOf(
            MachineSignalSnapshot.of(
                MachineSignalVariant.Board,
                MachineSignalDensity.Comfortable,
                mode = MachineSignalMode.Dark,
            ),
            MachineSignalSnapshot.of(
                MachineSignalVariant.Board,
                MachineSignalDensity.Comfortable,
                mode = MachineSignalMode.Light,
            ),
            MachineSignalSnapshot.of(
                MachineSignalVariant.Board,
                MachineSignalDensity.Comfortable,
                mode = MachineSignalMode.Matrix,
            ),
            MachineSignalSnapshot.of(
                MachineSignalVariant.Editor,
                MachineSignalDensity.Compact,
                mode = MachineSignalMode.Dark,
            ),
            MachineSignalSnapshot.of(
                MachineSignalVariant.Editor,
                MachineSignalDensity.Compact,
                mode = MachineSignalMode.Light,
            ),
            MachineSignalSnapshot.of(
                MachineSignalVariant.Editor,
                MachineSignalDensity.Compact,
                mode = MachineSignalMode.Matrix,
            ),
        )
        val expectedTotal = SurfaceContractCatalog.size + KitContracts.All.size
        snapshots.forEach { snapshot ->
            val report = reconcileKitInventory(snapshot)
            assertTrue(report.healthy, "Inventory unhealthy for ${snapshot.id}: $report")
            assertEquals(expectedTotal, report.contracts.audit.totalContracts)
            assertEquals(expectedTotal, report.contracts.anchoredContracts)
            assertTrue(report.missingAppearances.isEmpty(), "Missing appearances: ${report.missingAppearances}")
            assertTrue(report.contrastProblems.isEmpty(), "Contrast issues: ${report.contrastProblems}")
        }
    }

    @Test
    fun machineSignalKitComponentsEmitContractsAnchorsAndPassStudioVerification() = runComposeUiTest {
        val viewport = ViewportMetrics(widthDp = 960f, heightDp = 640f, density = 1f)
        val studio = StudioTarget(
            id = "studio-kit",
            name = "MachineSignal Studio",
            contracts = KitContracts.CombinedContracts,
            initialViewport = viewport,
        )

        setContent { SampleKitSurface(studio) }
        waitForIdle()

        runBlocking {
            val snapshot = studio.snapshot()
            val expectedKinds = mapOf(
                "kit-context-bar" to "ContextBar",
                "kit-kv-row" to "KeyValueRow",
                "kit-status-pill" to "StatusPill",
                "kit-not-wired" to "NotWiredYet",
                "kit-status-dot" to "StatusDot",
                "kit-round-dot" to "RoundDot",
            )
            for ((id, kind) in expectedKinds) {
                val element = assertNotNull(snapshot.node(id), "Missing inspected kit element '$id'")
                assertEquals(kind, element.kind)
                assertNotNull(element.provenance.anchor, "Missing source anchor for '$id'")
            }

            val report = studio.verify(KitContracts.CombinedContracts)
            assertTrue(report.healthy, "MachineSignal kit verification failed: ${report.issues}")
            assertEquals(100, report.contractCoveragePercent)
        }
    }

    @Composable
    private fun SampleKitSurface(studio: StudioTarget) {
        MachineSignalSurface(MachineSignalVariant.Board, MachineSignalDensity.Comfortable) {
            CompositionLocalProvider(LocalSurfaceStudio provides studio) {
                Box(Modifier.size(960.dp, 640.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ContextBar(
                            breadcrumb = listOf("Workspace", "Surface"),
                            modifier = Modifier.reaktorElement("kit-context-bar"),
                            truth = TruthClass.Live,
                        )
                        KeyValueRow(
                            key = "Target",
                            fact = Fact.live("Studio", "studio-target"),
                            modifier = Modifier.reaktorElement("kit-kv-row"),
                        )
                        StatusPill(
                            label = "Healthy",
                            ink = Ink.Ok,
                            modifier = Modifier.reaktorElement("kit-status-pill"),
                        )
                        NotWiredYet(
                            what = "Remote replay",
                            turnsOnWith = "Connected device",
                            modifier = Modifier.reaktorElement("kit-not-wired"),
                        )
                        StatusDot(Ink.Ok, Modifier.reaktorElement("kit-status-dot"))
                        RoundDot(Ink.Muted, Modifier.size(8.dp).reaktorElement("kit-round-dot"))
                    }
                }
            }
        }
    }
}
