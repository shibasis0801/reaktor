package dev.shibasis.reaktor.surface.compose.target

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.SurfaceTarget
import dev.shibasis.reaktor.surface.SurfaceTargetKind
import dev.shibasis.reaktor.surface.audit.TargetSizeStandard
import dev.shibasis.reaktor.surface.compose.LocalSourceAnchor
import dev.shibasis.reaktor.surface.compose.SurfaceCall
import dev.shibasis.reaktor.surface.compose.SurfaceContracts
import dev.shibasis.reaktor.surface.compose.SurfaceEdits
import dev.shibasis.reaktor.surface.compose.SurfaceStudio
import dev.shibasis.reaktor.surface.compose.findReaktorElementId
import dev.shibasis.reaktor.surface.compose.findSourceAnchor
import dev.shibasis.reaktor.surface.target.ElementBounds
import dev.shibasis.reaktor.surface.target.ElementNode
import dev.shibasis.reaktor.surface.target.ElementProvenance
import dev.shibasis.reaktor.surface.target.ElementSemantics
import dev.shibasis.reaktor.surface.target.ElementTreeDelta
import dev.shibasis.reaktor.surface.target.InspectionSnapshot
import dev.shibasis.reaktor.surface.target.LiveSnapshotTarget
import dev.shibasis.reaktor.surface.target.OperationOutcome
import dev.shibasis.reaktor.surface.target.SnapshotQuery
import dev.shibasis.reaktor.surface.target.SourceAnchor
import dev.shibasis.reaktor.surface.target.TargetCapability
import dev.shibasis.reaktor.surface.target.TargetHandlers
import dev.shibasis.reaktor.surface.target.TargetOperation
import dev.shibasis.reaktor.surface.target.VerificationReport
import dev.shibasis.reaktor.surface.target.ViewportMetrics

private val LocalStudioParentId = compositionLocalOf<String?> { null }

/**
 * Live Compose [SurfaceStudio] implementing [SurfaceTarget] for Studio inspection, live field/variant
 * editing, source anchor attribution, incremental [ElementTreeDelta] emission, and shared verification.
 */
class StudioTarget(
    override val id: String,
    override val name: String,
    private val contracts: Map<String, ComponentContract> = SurfaceContracts,
    initialViewport: ViewportMetrics = ViewportMetrics(1280f, 800f),
    private val themeId: String? = null,
    private val route: String? = null,
) : SurfaceTarget, SurfaceStudio {
    private val fieldOverrides = mutableStateMapOf<String, Map<String, String?>>()
    private val entries = LinkedHashMap<String, CapturedElement>()
    private val actions = HashMap<String, MutableMap<String, () -> Unit>>()
    private val booleanHandlers = HashMap<String, MutableMap<String, (Boolean) -> Unit>>()
    private val stringHandlers = HashMap<String, MutableMap<String, (String) -> Unit>>()
    private var nextSequence = 0
    private var viewport = initialViewport
    private var lastCommittedNodes: List<ElementNode> = emptyList()
    private var lastCommittedViewport: ViewportMetrics = initialViewport

    private val delegate = LiveSnapshotTarget(
        id = id,
        name = name,
        kind = SurfaceTargetKind.Studio,
        capabilities = StudioCapabilities,
        contracts = contracts,
        initialViewport = initialViewport,
        handlers = TargetHandlers(
            onActivate = ::dispatchActivate,
            onSetText = ::dispatchSetText,
            onSetField = ::applyFieldOverride,
            onViewportChange = ::applyViewportChange,
        ),
    )

    override val kind: SurfaceTargetKind get() = SurfaceTargetKind.Studio
    override val capabilities: Set<TargetCapability> get() = StudioCapabilities
    override val revision: Long get() = delegate.revision

    @Composable
    override fun Element(call: SurfaceCall, render: @Composable (SurfaceEdits) -> Unit) {
        val density = LocalDensity.current.density
        val parentId = LocalStudioParentId.current
        val explicitId = call.elementId ?: call.modifier.findReaktorElementId()
        val nodeId = explicitId ?: remember(call.kind, parentId) { allocateNodeId(call.kind) }
        val ambientAnchor = LocalSourceAnchor.current
        val overrides = fieldOverrides[nodeId].orEmpty()
        val captured = buildCapturedElement(nodeId, parentId, explicitId, call, ambientAnchor, overrides)

        SideEffect {
            val existingBounds = entries[nodeId]?.bounds ?: ElementBounds.Zero
            entries[nodeId] = captured.copy(bounds = existingBounds)
        }
        DisposableEffect(nodeId) {
            onDispose { removeNode(nodeId) }
        }

        val positionedModifier = call.modifier.onGloballyPositioned { coordinates ->
            recordBounds(nodeId, coordinates.boundsInRoot(), density)
        }
        val edits = StudioNodeEdits(
            nodeId = nodeId,
            modifier = positionedModifier,
            overrides = overrides,
            onAction = ::registerAction,
            onHandler = ::registerHandler,
        )
        CompositionLocalProvider(LocalStudioParentId provides nodeId) {
            render(edits)
        }
    }

    fun commitFrame(): ElementTreeDelta {
        val nodes = entries.values.map(CapturedElement::toNode)
        lastCommittedNodes = nodes
        lastCommittedViewport = viewport
        return delegate.commit(viewport = viewport, nodes = nodes, themeId = themeId)
    }

    override suspend fun snapshot(query: SnapshotQuery): InspectionSnapshot {
        syncIfChanged()
        return delegate.snapshot(query)
    }

    override suspend fun diff(sinceRevision: Long): ElementTreeDelta {
        syncIfChanged()
        return delegate.diff(sinceRevision)
    }

    override suspend fun perform(operation: TargetOperation): OperationOutcome {
        syncIfChanged()
        val outcome = delegate.perform(operation)
        if (outcome is OperationOutcome.Applied) {
            lastCommittedNodes = entries.values.map(CapturedElement::toNode)
            lastCommittedViewport = viewport
        }
        return outcome
    }

    override suspend fun verify(
        contracts: Map<String, ComponentContract>,
        standard: TargetSizeStandard,
    ): VerificationReport {
        syncIfChanged()
        return delegate.verify(contracts, standard)
    }

    private fun syncIfChanged() {
        val nodes = entries.values.map(CapturedElement::toNode)
        if (nodes != lastCommittedNodes || viewport != lastCommittedViewport || delegate.revision == 0L) {
            lastCommittedNodes = nodes
            lastCommittedViewport = viewport
            delegate.commit(viewport = viewport, nodes = nodes, themeId = themeId)
        }
    }

    private fun allocateNodeId(kind: String): String = "${kind.lowercase()}#${++nextSequence}"

    private fun removeNode(nodeId: String) {
        entries.remove(nodeId)
        actions.remove(nodeId)
        booleanHandlers.remove(nodeId)
        stringHandlers.remove(nodeId)
    }

    private fun recordBounds(nodeId: String, boundsPx: Rect, density: Float) {
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val boundsDp = ElementBounds(
            x = boundsPx.left / scale,
            y = boundsPx.top / scale,
            width = boundsPx.width / scale,
            height = boundsPx.height / scale,
        )
        entries[nodeId]?.let { existing ->
            if (existing.bounds != boundsDp) {
                entries[nodeId] = existing.copy(bounds = boundsDp)
            }
        }
    }

    private fun registerAction(nodeId: String, name: String, callback: () -> Unit) {
        actions.getOrPut(nodeId) { HashMap() }[name] = callback
    }

    @Suppress("UNCHECKED_CAST")
    private fun registerHandler(nodeId: String, name: String, callback: Any) {
        if (name == "onCheckedChange") {
            booleanHandlers.getOrPut(nodeId) { HashMap() }[name] = callback as (Boolean) -> Unit
        } else if (name == "onValueChange") {
            stringHandlers.getOrPut(nodeId) { HashMap() }[name] = callback as (String) -> Unit
        }
    }

    private fun dispatchActivate(node: ElementNode, action: String): Boolean {
        val nodeActions = actions[node.id].orEmpty()
        val direct = nodeActions[action] ?: nodeActions["onActivate"] ?: nodeActions["onClick"]
        if (direct != null) {
            direct()
            return true
        }
        val toggle = booleanHandlers[node.id]?.get("onCheckedChange")
        if (toggle != null) {
            val currentChecked = node.fields["checked"]?.toBooleanStrictOrNull()
                ?: (node.fields["state"] == "Checked")
            toggle(!currentChecked)
            return true
        }
        return false
    }

    private fun dispatchSetText(node: ElementNode, text: String): Boolean {
        stringHandlers[node.id]?.get("onValueChange")?.invoke(text)
        applyFieldOverride(node, if ("value" in node.fields) "value" else "text", text)
        return true
    }

    private fun applyFieldOverride(node: ElementNode, field: String, value: String?): Boolean {
        fieldOverrides[node.id] = fieldOverrides[node.id].orEmpty() + (field to value)
        entries[node.id]?.let { existing ->
            entries[node.id] = existing.copy(fields = existing.fields + (field to value))
        }
        return true
    }

    private fun applyViewportChange(next: ViewportMetrics): Boolean {
        viewport = next
        return true
    }

    private fun buildCapturedElement(
        nodeId: String,
        parentId: String?,
        explicitId: String?,
        call: SurfaceCall,
        ambientAnchor: SourceAnchor?,
        overrides: Map<String, String?>,
    ): CapturedElement {
        val contract = call.contract ?: contracts[call.kind]
        val anchor = call.anchor ?: call.modifier.findSourceAnchor() ?: ambientAnchor ?: contract?.anchor
        val mergedFields = LinkedHashMap<String, String?>()
        for (field in call.fields) {
            mergedFields[field.name] = overrides[field.name] ?: field.value
        }
        for ((key, value) in overrides) {
            mergedFields[key] = value
        }
        return CapturedElement(
            id = nodeId,
            parentId = parentId,
            kind = call.kind,
            contract = contract,
            fields = mergedFields,
            slots = call.slots,
            anchor = anchor,
            elementId = explicitId,
            route = route,
            bounds = ElementBounds.Zero,
        )
    }

    private companion object {
        val StudioCapabilities = setOf(
            TargetCapability.InspectTree,
            TargetCapability.ElementDeltas,
            TargetCapability.SourceAnchors,
            TargetCapability.SemanticActions,
            TargetCapability.FieldEditing,
            TargetCapability.ViewportControl,
            TargetCapability.HotReload,
            TargetCapability.ContractVerification,
        )
    }
}

private data class CapturedElement(
    val id: String,
    val parentId: String?,
    val kind: String,
    val contract: ComponentContract?,
    val fields: Map<String, String?>,
    val slots: List<String>,
    val anchor: SourceAnchor?,
    val elementId: String?,
    val route: String?,
    val bounds: ElementBounds,
) {
    fun toNode(): ElementNode {
        val enabled = fields["enabled"]?.toBooleanStrictOrNull() ?: true
        val contentText = fields["text"] ?: fields["value"]
        val label = fields["label"] ?: fields["description"]
        val declaredActions = contract?.semantics?.actions.orEmpty()
        return ElementNode(
            id = id,
            parentId = parentId,
            kind = kind,
            contractId = contract?.id,
            bounds = bounds,
            semantics = ElementSemantics(
                role = contract?.semantics?.role,
                label = label?.takeIf(String::isNotBlank),
                contentText = contentText?.takeIf(String::isNotBlank),
                actions = declaredActions,
                enabled = enabled,
                focusable = declaredActions.isNotEmpty(),
            ),
            fields = fields,
            slots = slots,
            provenance = ElementProvenance(
                anchor = anchor,
                route = route,
                elementId = elementId,
            ),
        )
    }
}

private class StudioNodeEdits(
    private val nodeId: String,
    override val modifier: Modifier,
    private val overrides: Map<String, String?>,
    private val onAction: (String, String, () -> Unit) -> Unit,
    private val onHandler: (String, String, Any) -> Unit,
) : SurfaceEdits {
    override fun value(field: String): String? = overrides[field]

    override fun <A : Any> appearance(original: A): A = original

    override fun action(name: String, original: () -> Unit): () -> Unit {
        onAction(nodeId, name, original)
        return original
    }

    override fun <T> handler(name: String, original: (T) -> Unit): (T) -> Unit {
        onHandler(nodeId, name, original)
        return original
    }

    override fun slot(name: String, content: @Composable () -> Unit): @Composable () -> Unit = content

    override fun <S> scoped(name: String, content: @Composable S.() -> Unit): @Composable S.() -> Unit = content
}
