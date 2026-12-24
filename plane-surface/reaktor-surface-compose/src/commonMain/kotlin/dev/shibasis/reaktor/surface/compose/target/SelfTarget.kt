package dev.shibasis.reaktor.surface.compose.target

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.SurfaceTarget
import dev.shibasis.reaktor.surface.SurfaceTargetKind
import dev.shibasis.reaktor.surface.audit.TargetSizeStandard
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey
import dev.shibasis.reaktor.surface.compose.ReaktorSourceAnchorKey
import dev.shibasis.reaktor.surface.compose.SurfaceContracts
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
import dev.shibasis.reaktor.surface.target.parseSourceAnchor

private data class CaptureContext(
    val density: Float,
    val anchorsByElementId: Map<String, SourceAnchor>,
    val route: String?,
)

/**
 * In-process Compose semantics [SurfaceTarget] (`SurfaceTargetKind.Self`) reading the canonical
 * [ReaktorElementIdKey] and [ReaktorSourceAnchorKey] from live [SemanticsNode] / [SemanticsOwner] trees.
 */
class SelfTarget(
    override val id: String,
    override val name: String,
    private val contracts: Map<String, ComponentContract> = SurfaceContracts,
    initialViewport: ViewportMetrics = ViewportMetrics(1280f, 800f),
) : SurfaceTarget {
    private val clickHandlers = HashMap<String, () -> Boolean>()
    private val textHandlers = HashMap<String, (AnnotatedString) -> Boolean>()

    private val delegate = LiveSnapshotTarget(
        id = id,
        name = name,
        kind = SurfaceTargetKind.Self,
        capabilities = SelfCapabilities,
        contracts = contracts,
        initialViewport = initialViewport,
        handlers = TargetHandlers(
            onActivate = { node, _ -> clickHandlers[node.id]?.invoke() == true },
            onSetText = { node, text -> textHandlers[node.id]?.invoke(AnnotatedString(text)) == true },
        ),
    )

    override val kind: SurfaceTargetKind get() = SurfaceTargetKind.Self
    override val capabilities: Set<TargetCapability> get() = SelfCapabilities
    override val revision: Long get() = delegate.revision

    fun capture(
        root: SemanticsNode,
        viewport: ViewportMetrics,
        anchorsByElementId: Map<String, SourceAnchor> = emptyMap(),
        route: String? = null,
        themeId: String? = null,
    ): ElementTreeDelta {
        clickHandlers.clear()
        textHandlers.clear()
        val projected = ArrayList<ElementNode>()
        val context = CaptureContext(viewport.density, anchorsByElementId, route)
        walkNode(root, parentId = null, context = context, out = projected)
        return delegate.commit(viewport = viewport, nodes = projected, themeId = themeId)
    }

    fun captureOwners(
        owners: Collection<SemanticsOwner>,
        viewport: ViewportMetrics,
        anchorsByElementId: Map<String, SourceAnchor> = emptyMap(),
        route: String? = null,
        themeId: String? = null,
    ): ElementTreeDelta {
        clickHandlers.clear()
        textHandlers.clear()
        val projected = ArrayList<ElementNode>()
        val context = CaptureContext(viewport.density, anchorsByElementId, route)
        owners.forEach { owner ->
            walkNode(owner.unmergedRootSemanticsNode, parentId = null, context = context, out = projected)
        }
        return delegate.commit(viewport = viewport, nodes = projected, themeId = themeId)
    }

    override suspend fun snapshot(query: SnapshotQuery): InspectionSnapshot = delegate.snapshot(query)

    override suspend fun diff(sinceRevision: Long): ElementTreeDelta = delegate.diff(sinceRevision)

    override suspend fun perform(operation: TargetOperation): OperationOutcome = delegate.perform(operation)

    override suspend fun verify(
        contracts: Map<String, ComponentContract>,
        standard: TargetSizeStandard,
    ): VerificationReport = delegate.verify(contracts, standard)

    private fun walkNode(
        node: SemanticsNode,
        parentId: String?,
        context: CaptureContext,
        out: MutableList<ElementNode>,
    ) {
        val nextParent = if (isInspectableNode(node.config)) {
            val projected = projectNode(node, parentId, context)
            out += projected
            recordHandlers(projected.id, node.config)
            projected.id
        } else {
            parentId
        }
        node.children.forEach { child ->
            walkNode(child, nextParent, context, out)
        }
    }

    private fun recordHandlers(id: String, config: SemanticsConfiguration) {
        config.getOrNull(SemanticsActions.OnClick)?.action?.let { clickHandlers[id] = it }
        config.getOrNull(SemanticsActions.SetText)?.action?.let { textHandlers[id] = it }
    }

    private fun projectNode(
        node: SemanticsNode,
        parentId: String?,
        context: CaptureContext,
    ): ElementNode {
        val config = node.config
        val elementId = config.getOrNull(ReaktorElementIdKey)
        val nodeId = elementId?.takeIf(String::isNotBlank) ?: "semantics:${node.id}"
        val kind = inferComposeKind(config)
        val contract = contracts[kind]
        val anchor = config.getOrNull(ReaktorSourceAnchorKey)?.let(::parseSourceAnchor)
            ?: elementId?.let(context.anchorsByElementId::get)
            ?: contract?.anchor
        return ElementNode(
            id = nodeId,
            parentId = parentId,
            kind = kind,
            contractId = contract?.id,
            bounds = scaledBounds(node, context.density),
            semantics = extractSemantics(config, contract),
            fields = extractFields(config, kind),
            provenance = ElementProvenance(
                anchor = anchor,
                route = context.route,
                elementId = elementId,
            ),
        )
    }

    private companion object {
        val SelfCapabilities = setOf(
            TargetCapability.InspectTree,
            TargetCapability.ElementDeltas,
            TargetCapability.SourceAnchors,
            TargetCapability.SemanticActions,
            TargetCapability.ContractVerification,
        )
    }
}

private fun isInspectableNode(config: SemanticsConfiguration): Boolean =
    config.getOrNull(ReaktorElementIdKey) != null ||
        config.getOrNull(SemanticsProperties.Role) != null ||
        config.getOrNull(SemanticsProperties.Text) != null ||
        config.getOrNull(SemanticsProperties.EditableText) != null ||
        config.getOrNull(SemanticsProperties.ContentDescription) != null ||
        config.getOrNull(SemanticsProperties.TestTag) != null ||
        SemanticsActions.OnClick in config ||
        SemanticsActions.SetText in config

private fun scaledBounds(node: SemanticsNode, density: Float): ElementBounds {
    val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
    val rect = node.boundsInRoot
    return ElementBounds(
        x = rect.left / scale,
        y = rect.top / scale,
        width = rect.width / scale,
        height = rect.height / scale,
    )
}

private fun extractSemantics(
    config: SemanticsConfiguration,
    contract: ComponentContract?,
): ElementSemantics {
    val password = SemanticsProperties.Password in config
    val editableText = config.getOrNull(SemanticsProperties.EditableText)?.text
    val contentText = when {
        password -> null
        !editableText.isNullOrEmpty() -> editableText
        else -> config.getOrNull(SemanticsProperties.Text)
            ?.joinToString(" ") { it.text }
            ?.takeIf(String::isNotBlank)
    }
    val label = config.getOrNull(SemanticsProperties.ContentDescription)
        ?.joinToString(", ")
        ?.takeIf(String::isNotBlank)
    val role = config.getOrNull(SemanticsProperties.Role)?.toString() ?: contract?.semantics?.role
    return ElementSemantics(
        role = role,
        label = label,
        contentText = contentText,
        actions = extractActions(config),
        states = extractStates(config),
        enabled = SemanticsProperties.Disabled !in config,
        focusable = config.getOrNull(SemanticsProperties.Focused) != null || SemanticsActions.OnClick in config,
    )
}

private fun extractActions(config: SemanticsConfiguration): Set<String> = buildSet {
    if (SemanticsActions.OnClick in config) add("click")
    if (SemanticsProperties.ToggleableState in config) add("toggle")
    if (SemanticsActions.SetText in config) add("setText")
    if (SemanticsActions.SetProgress in config) add("setProgress")
    if (SemanticsActions.Expand in config) add("expand")
    if (SemanticsActions.Collapse in config) add("collapse")
    if (SemanticsActions.Dismiss in config) add("dismiss")
}

private fun extractStates(config: SemanticsConfiguration): Set<String> = buildSet {
    if (SemanticsProperties.Disabled in config) add("disabled")
    if (config.getOrNull(SemanticsProperties.Focused) == true) add("focused")
    if (config.getOrNull(SemanticsProperties.Selected) == true) add("selected")
    when (config.getOrNull(SemanticsProperties.ToggleableState)) {
        ToggleableState.On -> add("checked")
        ToggleableState.Indeterminate -> add("mixed")
        ToggleableState.Off, null -> Unit
    }
}

private fun extractFields(config: SemanticsConfiguration, kind: String): Map<String, String?> = buildMap {
    put("enabled", (SemanticsProperties.Disabled !in config).toString())
    val password = SemanticsProperties.Password in config
    if (!password) {
        config.getOrNull(SemanticsProperties.EditableText)?.text?.let { put("value", it) }
        config.getOrNull(SemanticsProperties.Text)
            ?.joinToString(" ") { it.text }
            ?.takeIf(String::isNotBlank)
            ?.let { put("text", it) }
    }
    val toggle = config.getOrNull(SemanticsProperties.ToggleableState)
    if (kind == "Switch" && toggle != null) {
        put("checked", (toggle == ToggleableState.On).toString())
    } else if (toggle != null) {
        val stateName = when (toggle) {
            ToggleableState.On -> "Checked"
            ToggleableState.Off -> "Unchecked"
            ToggleableState.Indeterminate -> "Mixed"
        }
        put("state", stateName)
    }
}

private fun inferComposeKind(config: SemanticsConfiguration): String {
    val role = config.getOrNull(SemanticsProperties.Role)?.toString()?.lowercase()
    return when {
        SemanticsProperties.Password in config -> "SecureTextField"
        SemanticsActions.SetText in config || config.getOrNull(SemanticsProperties.EditableText) != null -> "TextField"
        role != null -> ComposeRoleToKind[role] ?: "Text"
        SemanticsActions.SetProgress in config -> "Slider"
        config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null -> "Progress"
        else -> "Text"
    }
}

private val ComposeRoleToKind = mapOf(
    "button" to "Button",
    "checkbox" to "Checkbox",
    "switch" to "Switch",
    "radiobutton" to "RadioGroup",
    "tab" to "NavigationItem",
    "image" to "Icon",
    "dropdownlist" to "Select",
    "valuepicker" to "Slider",
)
