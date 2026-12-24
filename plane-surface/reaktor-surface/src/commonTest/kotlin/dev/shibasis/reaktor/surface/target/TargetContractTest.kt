package dev.shibasis.reaktor.surface.target

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SemanticObligations
import dev.shibasis.reaktor.surface.SurfaceTargetKind
import dev.shibasis.reaktor.surface.Variant
import dev.shibasis.reaktor.surface.audit.TargetSizeStandard
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TargetContractTest {
    private val sampleContracts: Map<String, ComponentContract> = listOf(
        ComponentContract(
            id = "surface.button",
            kind = "Button",
            fields = listOf(
                FieldSchema("enabled", FieldType.Flag, "true"),
                FieldSchema("busy", FieldType.Flag, "false"),
                FieldSchema("tone", FieldType.Choice, "primary", listOf("primary", "danger")),
            ),
            events = listOf("onActivate"),
            variants = listOf(
                Variant("Primary", mapOf("tone" to "primary")),
                Variant("Danger", mapOf("tone" to "danger")),
            ),
            semantics = SemanticObligations(
                name = AccessibleName.Content,
                role = "button",
                actions = setOf("click"),
            ),
            anchor = SourceAnchor("src/Button.kt", symbol = "Button", module = "surface-compose"),
        ),
        ComponentContract(
            id = "surface.text-field",
            kind = "TextField",
            fields = listOf(
                FieldSchema("value", FieldType.Text, ""),
                FieldSchema("enabled", FieldType.Flag, "true"),
            ),
            events = listOf("onValueChange"),
            semantics = SemanticObligations(
                name = AccessibleName.Label,
                role = "textbox",
                actions = setOf("setText"),
            ),
            anchor = SourceAnchor("src/TextField.kt", symbol = "TextField", module = "surface-compose"),
        ),
        ComponentContract(
            id = "surface.separator",
            kind = "Separator",
            semantics = SemanticObligations(
                name = AccessibleName.None,
                role = "separator",
                reason = "Visual divider",
            ),
            anchor = SourceAnchor("src/Separator.kt", symbol = "Separator", module = "surface-compose"),
        ),
    ).associateBy(ComponentContract::kind)

    @Test
    fun sourceAnchorsParseFormatAndMatchAcrossFormats() {
        val canonical = assertNotNull(parseSourceAnchor("surface-compose::src/Button.kt:42:5#Button"))
        assertEquals("surface-compose", canonical.module)
        assertEquals("src/Button.kt", canonical.normalizedFile)
        assertEquals(42, canonical.line)
        assertEquals(5, canonical.column)
        assertEquals("Button", canonical.symbol)
        assertEquals(AnchorResolution.Exact, canonical.resolution)
        assertEquals("surface-compose::src/Button.kt:42:5#Button", canonical.canonicalId)

        val devtoolsStyle = assertNotNull(parseSourceAnchor("Button@src/Button.kt:42"))
        val contractStyle = assertNotNull(parseSourceAnchor("src/Button.kt#Button"))
        assertTrue(canonical.matchesLocation(devtoolsStyle))
        assertTrue(canonical.matchesLocation(contractStyle))
        assertEquals(AnchorResolution.SymbolOnly, contractStyle.resolution)

        assertNull(parseSourceAnchor(""))
        assertNull(parseSourceAnchor("src/Button.kt:notanumber"))
        assertNull(parseSourceAnchor("src/Button.kt:0"))
    }

    @Test
    fun elementTreeDeltaComputesFieldMovesAndRoundTripsSnapshots() {
        val viewport = ViewportMetrics(412f, 915f)
        val first = InspectionSnapshot(
            targetId = "studio-1",
            targetKind = SurfaceTargetKind.Studio,
            revision = 1L,
            viewport = viewport,
            nodes = listOf(
                element("root", null, "Separator", ElementBounds(0f, 0f, 412f, 2f)),
                element("btn-save", "root", "Button", ElementBounds(16f, 16f, 120f, 48f), text = "Save"),
                element("old-sep", "root", "Separator", ElementBounds(0f, 80f, 412f, 2f)),
            ),
        )
        val second = InspectionSnapshot(
            targetId = "studio-1",
            targetKind = SurfaceTargetKind.Studio,
            revision = 2L,
            viewport = viewport,
            nodes = listOf(
                element("root", null, "Separator", ElementBounds(0f, 0f, 412f, 2f)),
                element(
                    id = "btn-save",
                    parentId = "panel",
                    kind = "Button",
                    bounds = ElementBounds(16f, 24f, 120f, 48f),
                    text = "Saving",
                    fields = mapOf("busy" to "true", "tone" to "danger"),
                ),
                element("panel", "root", "Separator", ElementBounds(0f, 12f, 412f, 80f)),
            ),
        )

        val delta = computeElementDelta(first, second)
        assertFalse(delta.fullReset)
        assertEquals(listOf("old-sep"), delta.removed)
        assertTrue(delta.withinBudget())

        val movePatch = assertNotNull(delta.patches.firstOrNull { it.id == "btn-save" })
        assertEquals(ElementChangeKind.Moved, movePatch.change)
        assertTrue(movePatch.parentChanged && movePatch.boundsChanged)
        assertEquals(setOf("busy", "tone"), movePatch.fieldDeltas.map(FieldDelta::name).toSet())

        val rebuilt = applyElementDelta(first, delta, viewport)
        assertEquals(second.revision, rebuilt.revision)
        assertEquals(second.nodes.associateBy(ElementNode::id), rebuilt.nodes.associateBy(ElementNode::id))
    }

    @Test
    fun typedOperationsEnforceCapabilitiesContractsAndRevisions() = runImmediate {
        var activated = 0
        val target = buildEditableStudioTarget { activated++ }

        val hit = assertIs<OperationOutcome.HitResult>(target.perform(TargetOperation.HitTest(40f, 30f)))
        assertEquals("btn-save", hit.node?.id)

        val anchorOutcome = assertIs<OperationOutcome.AnchorResult>(
            target.perform(TargetOperation.ResolveAnchor("btn-save")),
        )
        assertEquals("Button", anchorOutcome.anchor?.symbol)

        val invalidChoice = assertIs<OperationOutcome.Rejected>(
            target.perform(TargetOperation.SetField("btn-save", "tone", "neon")),
        )
        assertEquals(OperationRejectionCode.InvalidFieldValue, invalidChoice.code)

        val unknownField = assertIs<OperationOutcome.Rejected>(
            target.perform(TargetOperation.SetField("btn-save", "nonexistent", "x")),
        )
        assertEquals(OperationRejectionCode.UnknownField, unknownField.code)

        val variantApplied = assertIs<OperationOutcome.Applied>(
            target.perform(TargetOperation.ApplyVariant("btn-save", "Danger")),
        )
        assertEquals(2L, variantApplied.revision)
        assertEquals("danger", target.snapshot().node("btn-save")?.fields?.get("tone"))

        assertIs<OperationOutcome.Applied>(target.perform(TargetOperation.Activate("btn-save")))
        assertEquals(1, activated)

        val unsupportedViewport = assertIs<OperationOutcome.Unsupported>(
            target.perform(TargetOperation.SetViewport(ViewportMetrics(390f, 844f))),
        )
        assertEquals(TargetCapability.ViewportControl, unsupportedViewport.required)
    }

    @Test
    fun sharedVerificationDetectsA11yGeometryDuplicateIdAndFieldDefects() {
        val snapshot = InspectionSnapshot(
            targetId = "device-pixel",
            targetKind = SurfaceTargetKind.Device,
            revision = 1L,
            viewport = ViewportMetrics(360f, 800f),
            nodes = listOf(
                ElementNode(
                    id = "n1",
                    kind = "Button",
                    contractId = "surface.button",
                    bounds = ElementBounds(10f, 10f, 32f, 32f),
                    semantics = ElementSemantics(role = "checkbox", actions = emptySet()),
                    fields = mapOf("tone" to "invalid-tone"),
                    provenance = ElementProvenance(elementId = "dup-id"),
                ),
                ElementNode(
                    id = "n2",
                    kind = "Button",
                    contractId = "surface.button",
                    bounds = ElementBounds(340f, 80f, 60f, 48f),
                    semantics = ElementSemantics(role = "button", contentText = "Next", actions = setOf("click")),
                    provenance = ElementProvenance(elementId = "dup-id"),
                ),
                ElementNode(
                    id = "n3",
                    kind = "Button",
                    contractId = "surface.button",
                    bounds = ElementBounds(345f, 84f, 60f, 48f),
                    semantics = ElementSemantics(role = "button", contentText = "Overlap", actions = setOf("click")),
                    provenance = ElementProvenance(elementId = "overlap-btn"),
                ),
            ),
        )

        val report = verifyInspectionSnapshot(
            snapshot = snapshot,
            contracts = sampleContracts,
            standard = TargetSizeStandard.Touch,
            requireSourceAnchors = true,
        )
        assertFalse(report.healthy)
        val codes = report.issues.map(VerificationIssue::code).toSet()
        assertTrue(VerificationCode.MissingAccessibleName in codes)
        assertTrue(VerificationCode.RoleMismatch in codes)
        assertTrue(VerificationCode.MissingSemanticAction in codes)
        assertTrue(VerificationCode.TargetTooSmall in codes)
        assertTrue(VerificationCode.ViewportOverflow in codes)
        assertTrue(VerificationCode.InteractiveOverlap in codes)
        assertTrue(VerificationCode.DuplicateElementId in codes)
        assertTrue(VerificationCode.InvalidFieldValue in codes)
        assertTrue(VerificationCode.UnresolvedSourceAnchor in codes)
    }

    @Test
    fun studioDeviceSelfAndWebTargetsProduceConsistentInspectionAndParity() = runImmediate {
        val studio = buildBaselineStudioTarget()
        val self = buildSelfPeerTarget(studio.snapshot().nodes)
        val device = buildDevicePeerTarget()
        val web = buildWebPeerTarget()

        val studioSnap = studio.snapshot()
        for (peer in listOf(self, device, web)) {
            assertTrue(peer.verify(sampleContracts).healthy, "${peer.kind} verification failed")
            val parity = compareTargetInspections(studioSnap, peer.snapshot(), sampleContracts)
            assertTrue(parity.consistent, "Parity mismatch for ${peer.kind}: ${parity.mismatches}")
            assertEquals(2, parity.matchedElements)
        }

        val deviceEditRefusal = assertIs<OperationOutcome.Unsupported>(
            device.perform(TargetOperation.SetField("btn-submit", "tone", "danger")),
        )
        assertEquals(TargetCapability.FieldEditing, deviceEditRefusal.required)
    }

    private fun buildEditableStudioTarget(onActivate: () -> Unit): LiveSnapshotTarget {
        val target = LiveSnapshotTarget(
            id = "studio-main",
            name = "Studio",
            kind = SurfaceTargetKind.Studio,
            capabilities = setOf(
                TargetCapability.InspectTree,
                TargetCapability.ElementDeltas,
                TargetCapability.SourceAnchors,
                TargetCapability.SemanticActions,
                TargetCapability.FieldEditing,
                TargetCapability.ContractVerification,
            ),
            contracts = sampleContracts,
            handlers = TargetHandlers(onActivate = { _, _ -> onActivate(); true }),
        )
        target.commit(
            nodes = listOf(
                element(
                    id = "btn-save",
                    parentId = null,
                    kind = "Button",
                    bounds = ElementBounds(16f, 16f, 120f, 48f),
                    text = "Save",
                    fields = mapOf("enabled" to "true", "busy" to "false", "tone" to "primary"),
                ),
            ),
        )
        return target
    }

    private fun buildBaselineStudioTarget(): LiveSnapshotTarget {
        val buttonAnchor = SourceAnchor("src/Button.kt", line = 33, symbol = "Button", module = "surface-compose")
        val fieldAnchor = SourceAnchor("src/TextField.kt", line = 61, symbol = "TextField", module = "surface-compose")
        val studio = LiveSnapshotTarget(
            id = "studio-1",
            name = "Studio",
            kind = SurfaceTargetKind.Studio,
            capabilities = TargetCapability.entries.toSet(),
            contracts = sampleContracts,
            initialViewport = ViewportMetrics(412f, 915f),
        )
        studio.commit(
            nodes = listOf(
                element("btn-submit", null, "Button", ElementBounds(16f, 20f, 140f, 48f), text = "Submit")
                    .copy(provenance = ElementProvenance(anchor = buttonAnchor, elementId = "btn-submit")),
                ElementNode(
                    id = "input-email",
                    kind = "TextField",
                    contractId = "surface.text-field",
                    bounds = ElementBounds(16f, 90f, 320f, 48f),
                    semantics = ElementSemantics(role = "textbox", label = "Email", actions = setOf("setText")),
                    fields = mapOf("value" to ""),
                    provenance = ElementProvenance(anchor = fieldAnchor, elementId = "input-email"),
                ),
            ),
        )
        return studio
    }

    private fun buildSelfPeerTarget(nodes: List<ElementNode>): LiveSnapshotTarget = LiveSnapshotTarget(
        id = "self-desktop",
        name = "Self",
        kind = SurfaceTargetKind.Self,
        capabilities = setOf(
            TargetCapability.InspectTree,
            TargetCapability.ElementDeltas,
            TargetCapability.SourceAnchors,
            TargetCapability.SemanticActions,
            TargetCapability.ContractVerification,
        ),
        contracts = sampleContracts,
        initialViewport = ViewportMetrics(412f, 915f),
    ).apply { commit(nodes = nodes) }

    private fun buildDevicePeerTarget(): LiveSnapshotTarget =
        deviceSurfaceTarget("android-1", "Pixel", sampleContracts, ViewportMetrics(412f, 915f, density = 2f)).apply {
            commit(
                nodes = projectDeviceNodes(
                    observations = listOf(
                        DeviceElementObservation(
                            id = "d1",
                            role = "Button",
                            text = "Submit",
                            elementId = "btn-submit",
                            boundsPx = ElementBounds(32f, 40f, 280f, 96f),
                            actions = setOf("click"),
                            source = "Button@src/Button.kt:33",
                        ),
                        DeviceElementObservation(
                            id = "d2",
                            role = "TextField",
                            contentDescription = "Email",
                            elementId = "input-email",
                            boundsPx = ElementBounds(32f, 180f, 640f, 96f),
                            actions = setOf("setText"),
                            source = "TextField@src/TextField.kt:61",
                        ),
                    ),
                    density = 2f,
                    contracts = sampleContracts,
                ),
            )
        }

    private fun buildWebPeerTarget(): LiveSnapshotTarget =
        webSurfaceTarget("web-1", "Browser", sampleContracts, ViewportMetrics(1280f, 800f)).apply {
            commit(
                nodes = projectWebNodes(
                    observations = listOf(
                        WebElementObservation(
                            id = "w1",
                            tagName = "button",
                            surfaceKind = "Button",
                            textContent = "Submit",
                            elementId = "btn-submit",
                            anchorAttribute = "surface-compose::src/Button.kt:33#Button",
                            boundsCssPx = ElementBounds(16f, 20f, 140f, 48f),
                        ),
                        WebElementObservation(
                            id = "w2",
                            tagName = "input",
                            surfaceKind = "TextField",
                            ariaRole = "textbox",
                            ariaLabel = "Email",
                            elementId = "input-email",
                            anchorAttribute = "surface-compose::src/TextField.kt:61#TextField",
                            boundsCssPx = ElementBounds(16f, 90f, 320f, 48f),
                        ),
                    ),
                    contracts = sampleContracts,
                ),
            )
        }

    private fun element(
        id: String,
        parentId: String?,
        kind: String,
        bounds: ElementBounds,
        text: String? = null,
        fields: Map<String, String?> = emptyMap(),
    ): ElementNode {
        val contract = sampleContracts[kind]
        return ElementNode(
            id = id,
            parentId = parentId,
            kind = kind,
            contractId = contract?.id,
            bounds = bounds,
            semantics = ElementSemantics(
                role = contract?.semantics?.role,
                contentText = text,
                actions = contract?.semantics?.actions.orEmpty(),
            ),
            fields = fields,
            provenance = ElementProvenance(anchor = contract?.anchor, elementId = id),
        )
    }

    private fun <T> runImmediate(block: suspend () -> T): T {
        var outcome: Result<T>? = null
        block.startCoroutine(
            object : Continuation<T> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<T>) {
                    outcome = result
                }
            },
        )
        return requireNotNull(outcome) { "Expected immediate coroutine completion" }.getOrThrow()
    }
}
