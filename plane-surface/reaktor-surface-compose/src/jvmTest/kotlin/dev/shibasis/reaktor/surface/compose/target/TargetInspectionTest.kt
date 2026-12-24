package dev.shibasis.reaktor.surface.compose.target

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Glyphs
import dev.shibasis.reaktor.surface.SurfaceTargetKind
import dev.shibasis.reaktor.surface.audit.auditContractInventory
import dev.shibasis.reaktor.surface.compose.Button
import dev.shibasis.reaktor.surface.compose.CheckState
import dev.shibasis.reaktor.surface.compose.Checkbox
import dev.shibasis.reaktor.surface.compose.LocalSurfaceStudio
import dev.shibasis.reaktor.surface.compose.Separator
import dev.shibasis.reaktor.surface.compose.SurfaceContractCatalog
import dev.shibasis.reaktor.surface.compose.SurfaceContracts
import dev.shibasis.reaktor.surface.compose.Switch
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.reaktorElement
import dev.shibasis.reaktor.surface.compose.reconcileSurfaceContracts
import dev.shibasis.reaktor.surface.compose.sourceAnchor
import dev.shibasis.reaktor.surface.compose.toImageVector
import dev.shibasis.reaktor.surface.target.DeviceElementObservation
import dev.shibasis.reaktor.surface.target.ElementBounds
import dev.shibasis.reaktor.surface.target.OperationOutcome
import dev.shibasis.reaktor.surface.target.OperationRejectionCode
import dev.shibasis.reaktor.surface.target.SourceAnchor
import dev.shibasis.reaktor.surface.target.TargetCapability
import dev.shibasis.reaktor.surface.target.TargetOperation
import dev.shibasis.reaktor.surface.target.ViewportMetrics
import dev.shibasis.reaktor.surface.target.WebElementObservation
import dev.shibasis.reaktor.surface.target.applyElementDelta
import dev.shibasis.reaktor.surface.target.compareTargetInspections
import dev.shibasis.reaktor.surface.target.deviceSurfaceTarget
import dev.shibasis.reaktor.surface.target.projectDeviceNodes
import dev.shibasis.reaktor.surface.target.projectWebNodes
import dev.shibasis.reaktor.surface.target.webSurfaceTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalTestApi::class)
class TargetInspectionTest {
    private val viewport = ViewportMetrics(widthDp = 800f, heightDp = 600f, density = 1f)
    private val buttonAnchor = SourceAnchor(
        file = "reaktor/plane-surface/reaktor-surface-compose/src/commonMain/kotlin/" +
            "dev/shibasis/reaktor/surface/compose/Button.kt",
        line = 33,
        symbol = "Button",
        module = "reaktor-surface-compose",
    )

    @Test
    fun allFortyThreeContractsReconcileCleanlyWithResolvedSourceAnchors() {
        val audit = auditContractInventory(SurfaceContractCatalog, requireSourceAnchors = true)
        assertTrue(audit.healthy, "Expected 0 contract audit findings, got: ${audit.findings}")
        val reconciled = reconcileSurfaceContracts(requireSourceAnchors = true)
        assertTrue(reconciled.reconciled)
        assertEquals(43, reconciled.anchoredContracts)
        assertEquals(43, SurfaceContractCatalog.size)
    }

    @Test
    fun allSurfaceGlyphsCompileToValidImageVectors() {
        Glyphs.All.forEach { glyph ->
            val vector = glyph.toImageVector()
            assertEquals(glyph.name, vector.name)
            assertEquals(glyph.viewport, vector.viewportWidth)
            assertEquals(glyph.viewport, vector.viewportHeight)
            assertTrue(vector.root.size == glyph.paths.size, "Expected ${glyph.paths.size} vector paths for ${glyph.name}")
        }
    }

    @Test
    fun liveComposeStudioTargetSupportsEditsDeltasAndVerification() = runComposeUiTest {
        var clicks = 0
        val studio = StudioTarget("studio-live", "Compose Studio", SurfaceContracts, viewport, route = "/settings")

        setContent {
            SampleSurfaceScreen(studio = studio, onSave = { clicks++ })
        }
        waitForIdle()

        runBlocking {
            val before = studio.snapshot()
            val report = studio.verify(SurfaceContracts)
            assertTrue(report.healthy, "Studio verify issues: ${report.issues}")

            val button = assertNotNull(before.node("btn-save"))
            assertEquals("Button", button.kind)
            assertEquals("surface.button", button.contractId)
            assertEquals(buttonAnchor, button.provenance.anchor)
            assertTrue(button.bounds.width >= 48f && button.bounds.height >= 48f)

            val editOutcome = assertIs<OperationOutcome.Applied>(
                studio.perform(TargetOperation.SetField("btn-save", "busy", "true")),
            )
            waitForIdle()
            val delta = studio.diff(before.revision)
            assertEquals(editOutcome.revision, delta.toRevision)
            assertTrue(
                delta.patches.any { patch ->
                    patch.id == "btn-save" && patch.fieldDeltas.any { it.name == "busy" && it.after == "true" }
                },
            )
            val replayed = applyElementDelta(before, delta, viewport, SurfaceTargetKind.Studio)
            assertEquals("true", replayed.node("btn-save")?.fields?.get("busy"))

            assertIs<OperationOutcome.Applied>(studio.perform(TargetOperation.SetField("btn-save", "busy", "false")))
            waitForIdle()
            assertIs<OperationOutcome.Applied>(studio.perform(TargetOperation.Activate("btn-save")))
            waitForIdle()
            assertEquals(1, clicks)

            val invalid = assertIs<OperationOutcome.Rejected>(
                studio.perform(TargetOperation.SetField("btn-save", "tone", "invalid")),
            )
            assertEquals(OperationRejectionCode.InvalidFieldValue, invalid.code)
        }
    }

    @Test
    fun studioSelfDeviceAndWebTargetsProduceConsistentCrossTargetParity() = runComposeUiTest {
        var clicks = 0
        val studio = StudioTarget("studio-parity", "Compose Studio", SurfaceContracts, viewport, route = "/settings")
        val self = SelfTarget("self-live", "Compose Self", SurfaceContracts, viewport)

        setContent {
            SampleSurfaceScreen(studio = studio, onSave = { clicks++ })
        }
        waitForIdle()

        runBlocking {
            self.capture(onRoot().fetchSemanticsNode(), viewport, route = "/settings")
            val selfReport = self.verify(SurfaceContracts)
            assertTrue(selfReport.healthy, "Self verify issues: ${selfReport.issues}")

            val selfAnchor = assertIs<OperationOutcome.AnchorResult>(
                self.perform(TargetOperation.ResolveAnchor("btn-save")),
            )
            assertTrue(buttonAnchor.matchesLocation(assertNotNull(selfAnchor.anchor)))
            assertIs<OperationOutcome.Applied>(self.perform(TargetOperation.Activate("btn-save")))
            waitForIdle()
            assertEquals(1, clicks)
            assertIs<OperationOutcome.Unsupported>(
                self.perform(TargetOperation.SetField("btn-save", "tone", "danger")),
            )

            val device = buildMatchingDeviceTarget()
            val web = buildMatchingWebTarget()
            val latestStudio = studio.snapshot()

            for (peer in listOf(self, device, web)) {
                val parity = compareTargetInspections(latestStudio, peer.snapshot(), SurfaceContracts)
                assertTrue(parity.consistent, "Studio vs ${peer.kind} mismatches: ${parity.mismatches}")
                assertEquals(3, parity.matchedElements)
            }

            val deviceUnsupported = assertIs<OperationOutcome.Unsupported>(
                device.perform(TargetOperation.SetField("btn-save", "tone", "primary")),
            )
            assertEquals(TargetCapability.FieldEditing, deviceUnsupported.required)
        }
    }

    @Composable
    private fun SampleSurfaceScreen(studio: StudioTarget, onSave: () -> Unit) {
        var switchOn by remember { mutableStateOf(false) }
        var checkState by remember { mutableStateOf(CheckState.Unchecked) }
        CompositionLocalProvider(LocalSurfaceStudio provides studio) {
            Box(Modifier.size(800.dp, 600.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onActivate = onSave,
                        modifier = Modifier.reaktorElement("btn-save").sourceAnchor(buttonAnchor),
                    ) {
                        Text("Save changes")
                    }
                    Switch(
                        checked = switchOn,
                        onCheckedChange = { switchOn = it },
                        modifier = Modifier.reaktorElement("switch-auto"),
                    ) {
                        Text("Auto save")
                    }
                    Checkbox(
                        state = checkState,
                        onCheckedChange = { checkState = if (it) CheckState.Checked else CheckState.Unchecked },
                        modifier = Modifier.reaktorElement("check-confirm"),
                    ) {
                        Text("Confirm deploy")
                    }
                    Separator()
                }
            }
        }
    }

    private fun buildMatchingDeviceTarget() =
        deviceSurfaceTarget("device-android", "Android Device", SurfaceContracts, viewport).apply {
            commit(
                viewport = viewport,
                nodes = projectDeviceNodes(
                    observations = listOf(
                        DeviceElementObservation(
                            id = "d-btn",
                            role = "Button",
                            text = "Save changes",
                            elementId = "btn-save",
                            boundsPx = ElementBounds(16f, 16f, 120f, 48f),
                            actions = setOf("click"),
                            source = buttonAnchor.canonicalId,
                        ),
                        DeviceElementObservation(
                            id = "d-sw",
                            role = "Switch",
                            text = "Auto save",
                            elementId = "switch-auto",
                            boundsPx = ElementBounds(16f, 80f, 160f, 48f),
                            actions = setOf("toggle", "click"),
                        ),
                        DeviceElementObservation(
                            id = "d-cb",
                            role = "Checkbox",
                            text = "Confirm deploy",
                            elementId = "check-confirm",
                            boundsPx = ElementBounds(16f, 144f, 180f, 48f),
                            actions = setOf("toggle", "click"),
                        ),
                    ),
                    density = viewport.density,
                    contracts = SurfaceContracts,
                    route = "/settings",
                ),
            )
        }

    private fun buildMatchingWebTarget() =
        webSurfaceTarget("web-dom", "Web Surface", SurfaceContracts, viewport).apply {
            commit(
                viewport = viewport,
                nodes = projectWebNodes(
                    observations = listOf(
                        WebElementObservation(
                            id = "w-btn",
                            tagName = "button",
                            surfaceKind = "Button",
                            textContent = "Save changes",
                            elementId = "btn-save",
                            anchorAttribute = buttonAnchor.canonicalId,
                            boundsCssPx = ElementBounds(16f, 16f, 120f, 48f),
                        ),
                        WebElementObservation(
                            id = "w-sw",
                            tagName = "button",
                            surfaceKind = "Switch",
                            ariaRole = "switch",
                            textContent = "Auto save",
                            elementId = "switch-auto",
                            boundsCssPx = ElementBounds(16f, 80f, 160f, 48f),
                        ),
                        WebElementObservation(
                            id = "w-cb",
                            tagName = "input",
                            surfaceKind = "Checkbox",
                            ariaRole = "checkbox",
                            textContent = "Confirm deploy",
                            elementId = "check-confirm",
                            boundsCssPx = ElementBounds(16f, 144f, 180f, 48f),
                        ),
                    ),
                    contracts = SurfaceContracts,
                    route = "/settings",
                ),
            )
        }
}
