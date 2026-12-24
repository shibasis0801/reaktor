package dev.shibasis.reaktor.surface.target

import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.SurfaceTarget
import dev.shibasis.reaktor.surface.SurfaceTargetKind
import dev.shibasis.reaktor.surface.audit.TargetSizeStandard
import dev.shibasis.reaktor.surface.defaultTargetSizeStandard

data class TargetHandlers(
    val onActivate: ((ElementNode, String) -> Boolean)? = null,
    val onSetText: ((ElementNode, String) -> Boolean)? = null,
    val onSetField: ((ElementNode, String, String?) -> Boolean)? = null,
    val onViewportChange: ((ViewportMetrics) -> Boolean)? = null,
)

/**
 * Revisioned in-memory [SurfaceTarget] backing Studio, Device, Self, and Web inspection sessions
 * with incremental [ElementTreeDelta] history, capability enforcement, and contract validation.
 */
class LiveSnapshotTarget(
    override val id: String,
    override val name: String,
    override val kind: SurfaceTargetKind,
    override val capabilities: Set<TargetCapability>,
    private val contracts: Map<String, ComponentContract>,
    initialViewport: ViewportMetrics = ViewportMetrics(1280f, 800f),
    private val handlers: TargetHandlers = TargetHandlers(),
    private val maxHistory: Int = 32,
) : SurfaceTarget {
    private val history = ArrayDeque<InspectionSnapshot>()
    private var current: InspectionSnapshot = InspectionSnapshot(
        targetId = id,
        targetKind = kind,
        revision = 0L,
        viewport = initialViewport,
        nodes = emptyList(),
    )

    init {
        require(maxHistory >= 1) { "maxHistory must be >= 1" }
        history.addLast(current)
    }

    override val revision: Long get() = current.revision

    fun commit(
        viewport: ViewportMetrics = current.viewport,
        nodes: List<ElementNode>,
        themeId: String? = current.themeId,
        truncated: Boolean = false,
    ): ElementTreeDelta {
        val next = InspectionSnapshot(
            targetId = id,
            targetKind = kind,
            revision = current.revision + 1L,
            viewport = viewport,
            nodes = nodes,
            truncated = truncated,
            themeId = themeId,
        )
        val delta = computeElementDelta(current, next)
        current = next
        history.addLast(next)
        while (history.size > maxHistory) {
            history.removeFirst()
        }
        return delta
    }

    override suspend fun snapshot(query: SnapshotQuery): InspectionSnapshot = current.filter(query)

    override suspend fun diff(sinceRevision: Long): ElementTreeDelta {
        val base = history.firstOrNull { it.revision == sinceRevision }
        return computeElementDelta(base, current)
    }

    override suspend fun perform(operation: TargetOperation): OperationOutcome {
        if (operation.requiredCapability !in capabilities) {
            return OperationOutcome.Unsupported(
                targetKind = kind,
                required = operation.requiredCapability,
                reason = "$kind target '$name' does not advertise ${operation.requiredCapability}",
            )
        }
        val rejection = validateTargetOperation(operation, current, contracts)
        if (rejection != null) return rejection
        return executeValidated(operation)
    }

    override suspend fun verify(
        contracts: Map<String, ComponentContract>,
        standard: TargetSizeStandard,
    ): VerificationReport = verifyInspectionSnapshot(
        snapshot = current,
        contracts = contracts,
        standard = standard,
        requireSourceAnchors = TargetCapability.SourceAnchors in capabilities,
    )

    private fun executeValidated(operation: TargetOperation): OperationOutcome = when (operation) {
        is TargetOperation.Inspect -> OperationOutcome.SnapshotResult(current.filter(operation.query))
        is TargetOperation.HitTest -> OperationOutcome.HitResult(current.hitTest(operation.x, operation.y))
        is TargetOperation.ResolveAnchor -> {
            val node = current.node(operation.elementId)
            val anchor = node?.provenance?.anchor ?: node?.let { contracts[it.kind]?.anchor }
            OperationOutcome.AnchorResult(anchor)
        }
        is TargetOperation.Activate -> applyActivate(operation)
        is TargetOperation.SetText -> applySetText(operation)
        is TargetOperation.SetField -> applyFieldEdit(operation.elementId, mapOf(operation.field to operation.value))
        is TargetOperation.ApplyVariant -> applyVariant(operation)
        is TargetOperation.SetViewport -> applyViewport(operation.viewport)
        is TargetOperation.VerifyContracts -> OperationOutcome.Verified(
            verifyInspectionSnapshot(
                snapshot = current,
                contracts = contracts,
                standard = operation.standard ?: defaultTargetSizeStandard(kind),
                requireSourceAnchors = TargetCapability.SourceAnchors in capabilities,
            ),
        )
    }

    private fun applyActivate(operation: TargetOperation.Activate): OperationOutcome {
        val node = current.node(operation.elementId)!!
        val invoked = handlers.onActivate?.invoke(node, operation.action) ?: true
        if (!invoked) {
            return OperationOutcome.Rejected(
                OperationRejectionCode.ActionNotAllowed,
                "Target handler refused '${operation.action}' on '${node.stableElementId}'",
            )
        }
        val delta = ElementTreeDelta(id, current.revision, current.revision, emptyList(), emptyList(), emptyList())
        return OperationOutcome.Applied(current.revision, delta)
    }

    private fun applySetText(operation: TargetOperation.SetText): OperationOutcome {
        val node = current.node(operation.elementId)!!
        val handled = handlers.onSetText?.invoke(node, operation.text) ?: true
        if (!handled) {
            return OperationOutcome.Rejected(
                OperationRejectionCode.ActionNotAllowed,
                "Target handler refused text update on '${node.stableElementId}'",
            )
        }
        val fieldKey = if ("value" in node.fields) "value" else "text"
        val updated = current.nodes.map { candidate ->
            if (candidate.id != node.id) {
                candidate
            } else {
                candidate.copy(
                    semantics = candidate.semantics.copy(contentText = operation.text),
                    fields = candidate.fields + (fieldKey to operation.text),
                )
            }
        }
        val delta = commit(nodes = updated)
        return OperationOutcome.Applied(current.revision, delta)
    }

    private fun applyVariant(operation: TargetOperation.ApplyVariant): OperationOutcome {
        val node = current.node(operation.elementId)!!
        val variant = contracts.getValue(node.kind).variants.first { it.name == operation.variantName }
        return applyFieldEdit(operation.elementId, variant.values)
    }

    private fun applyFieldEdit(elementId: String, changes: Map<String, String?>): OperationOutcome {
        val node = current.node(elementId)!!
        for ((field, value) in changes) {
            val accepted = handlers.onSetField?.invoke(node, field, value) ?: true
            if (!accepted) {
                return OperationOutcome.Rejected(
                    OperationRejectionCode.InvalidFieldValue,
                    "Target handler rejected field '$field' on '${node.stableElementId}'",
                )
            }
        }
        val updated = current.nodes.map { candidate ->
            if (candidate.id != node.id) {
                candidate
            } else {
                val mergedFields = candidate.fields + changes
                val nextText = changes["text"] ?: changes["value"] ?: candidate.semantics.contentText
                val nextEnabled = changes["enabled"]?.toBooleanStrictOrNull() ?: candidate.semantics.enabled
                candidate.copy(
                    fields = mergedFields,
                    semantics = candidate.semantics.copy(contentText = nextText, enabled = nextEnabled),
                )
            }
        }
        val delta = commit(nodes = updated)
        return OperationOutcome.Applied(current.revision, delta)
    }

    private fun applyViewport(viewport: ViewportMetrics): OperationOutcome {
        val accepted = handlers.onViewportChange?.invoke(viewport) ?: true
        if (!accepted) {
            return OperationOutcome.Rejected(
                OperationRejectionCode.ActionNotAllowed,
                "Viewport change rejected by target '$name'",
            )
        }
        val delta = commit(viewport = viewport, nodes = current.nodes)
        return OperationOutcome.Applied(current.revision, delta)
    }
}

data class DeviceElementObservation(
    val id: String,
    val parentId: String? = null,
    val kind: String? = null,
    val role: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val elementId: String = "",
    val boundsPx: ElementBounds = ElementBounds.Zero,
    val actions: Set<String> = emptySet(),
    val enabled: Boolean = true,
    val source: String = "",
)

data class WebElementObservation(
    val id: String,
    val parentId: String? = null,
    val tagName: String,
    val surfaceKind: String? = null,
    val ariaRole: String? = null,
    val ariaLabel: String? = null,
    val textContent: String? = null,
    val elementId: String? = null,
    val anchorAttribute: String? = null,
    val boundsCssPx: ElementBounds = ElementBounds.Zero,
    val disabled: Boolean = false,
)

fun projectDeviceNodes(
    observations: List<DeviceElementObservation>,
    density: Float,
    contracts: Map<String, ComponentContract>,
    route: String? = null,
): List<ElementNode> {
    val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
    return observations.map { obs ->
        val resolvedKind = obs.kind?.takeIf(String::isNotBlank) ?: inferKindFromRole(obs.role)
        val contract = contracts[resolvedKind]
        val parsedAnchor = parseSourceAnchor(obs.source) ?: contract?.anchor
        val boundsDp = ElementBounds(
            x = obs.boundsPx.x / scale,
            y = obs.boundsPx.y / scale,
            width = obs.boundsPx.width / scale,
            height = obs.boundsPx.height / scale,
        )
        ElementNode(
            id = obs.id,
            parentId = obs.parentId,
            kind = resolvedKind,
            contractId = contract?.id,
            bounds = boundsDp,
            semantics = ElementSemantics(
                role = obs.role.ifBlank { contract?.semantics?.role },
                label = obs.contentDescription.takeIf(String::isNotBlank),
                contentText = obs.text.takeIf(String::isNotBlank),
                actions = obs.actions,
                enabled = obs.enabled,
                focusable = obs.actions.isNotEmpty(),
            ),
            provenance = ElementProvenance(
                anchor = parsedAnchor,
                route = route,
                elementId = obs.elementId.takeIf(String::isNotBlank),
            ),
        )
    }
}

fun projectWebNodes(
    observations: List<WebElementObservation>,
    contracts: Map<String, ComponentContract>,
    route: String? = null,
): List<ElementNode> = observations.map { obs ->
    val resolvedKind = obs.surfaceKind?.takeIf(String::isNotBlank) ?: inferKindFromTagOrRole(obs.tagName, obs.ariaRole)
    val contract = contracts[resolvedKind]
    val role = obs.ariaRole?.takeIf(String::isNotBlank) ?: implicitAriaRole(obs.tagName) ?: contract?.semantics?.role
    val actions = inferWebActions(obs.tagName, role)
    val anchor = obs.anchorAttribute?.let(::parseSourceAnchor) ?: contract?.anchor
    ElementNode(
        id = obs.id,
        parentId = obs.parentId,
        kind = resolvedKind,
        contractId = contract?.id,
        bounds = obs.boundsCssPx,
        semantics = ElementSemantics(
            role = role,
            label = obs.ariaLabel?.takeIf(String::isNotBlank),
            contentText = obs.textContent?.takeIf(String::isNotBlank),
            actions = actions,
            enabled = !obs.disabled,
            focusable = actions.isNotEmpty(),
        ),
        provenance = ElementProvenance(
            anchor = anchor,
            route = route,
            elementId = obs.elementId?.takeIf(String::isNotBlank),
        ),
    )
}

fun deviceSurfaceTarget(
    id: String,
    name: String,
    contracts: Map<String, ComponentContract>,
    viewport: ViewportMetrics = ViewportMetrics(412f, 915f, density = 2.625f),
    handlers: TargetHandlers = TargetHandlers(),
): LiveSnapshotTarget = LiveSnapshotTarget(
    id = id,
    name = name,
    kind = SurfaceTargetKind.Device,
    capabilities = DeviceCapabilities,
    contracts = contracts,
    initialViewport = viewport,
    handlers = handlers,
)

fun webSurfaceTarget(
    id: String,
    name: String,
    contracts: Map<String, ComponentContract>,
    viewport: ViewportMetrics = ViewportMetrics(1280f, 800f, density = 1f),
    handlers: TargetHandlers = TargetHandlers(),
): LiveSnapshotTarget = LiveSnapshotTarget(
    id = id,
    name = name,
    kind = SurfaceTargetKind.Web,
    capabilities = WebCapabilities,
    contracts = contracts,
    initialViewport = viewport,
    handlers = handlers,
)

private val DeviceCapabilities = setOf(
    TargetCapability.InspectTree,
    TargetCapability.ElementDeltas,
    TargetCapability.SourceAnchors,
    TargetCapability.SemanticActions,
    TargetCapability.ContractVerification,
)

private val WebCapabilities = setOf(
    TargetCapability.InspectTree,
    TargetCapability.ElementDeltas,
    TargetCapability.SourceAnchors,
    TargetCapability.SemanticActions,
    TargetCapability.ViewportControl,
    TargetCapability.ContractVerification,
)

private fun inferKindFromRole(role: String): String =
    RoleToKind[role.trim().lowercase()] ?: "Text"

private fun inferKindFromTagOrRole(tagName: String, ariaRole: String?): String {
    ariaRole?.trim()?.lowercase()?.let { RoleToKind[it] }?.let { return it }
    return TagToKind[tagName.trim().lowercase()] ?: "Text"
}

private fun implicitAriaRole(tagName: String): String? =
    TagToAriaRole[tagName.trim().lowercase()]

private fun inferWebActions(tagName: String, role: String?): Set<String> {
    val tag = tagName.trim().lowercase()
    return when {
        tag == "button" || role == "button" -> setOf("click")
        role == "checkbox" || role == "switch" -> setOf("toggle", "click")
        tag == "input" || tag == "textarea" || role == "textbox" || role == "password" -> setOf("setText")
        role == "tab" || role == "listitem" || role == "combobox" -> setOf("select", "click")
        role == "slider" -> setOf("setProgress")
        else -> emptySet()
    }
}

private val RoleToKind = mapOf(
    "button" to "Button",
    "checkbox" to "Checkbox",
    "switch" to "Switch",
    "slider" to "Slider",
    "textbox" to "TextField",
    "textfield" to "TextField",
    "edittext" to "TextField",
    "password" to "SecureTextField",
    "securetextfield" to "SecureTextField",
    "combobox" to "Select",
    "dropdownlist" to "Select",
    "tab" to "NavigationItem",
    "tablist" to "Tabs",
    "dialog" to "Dialog",
    "alertdialog" to "AlertDialog",
    "separator" to "Separator",
    "progressbar" to "Progress",
    "status" to "Badge",
    "image" to "Icon",
    "img" to "Icon",
    "listitem" to "ListRow",
    "listbox" to "ListBox",
    "tree" to "Tree",
    "table" to "DataTable",
    "tooltip" to "Tooltip",
    "menu" to "Menu",
)

private val TagToKind = mapOf(
    "button" to "Button",
    "input" to "TextField",
    "textarea" to "TextField",
    "select" to "Select",
    "dialog" to "Dialog",
    "hr" to "Separator",
    "progress" to "Progress",
    "nav" to "NavigationBar",
    "table" to "DataTable",
    "img" to "Icon",
    "span" to "Text",
    "p" to "Text",
)

private val TagToAriaRole = mapOf(
    "button" to "button",
    "input" to "textbox",
    "textarea" to "textbox",
    "select" to "combobox",
    "dialog" to "dialog",
    "hr" to "separator",
    "progress" to "progressbar",
    "nav" to "navigation",
    "table" to "table",
    "img" to "image",
    "span" to "text",
    "p" to "text",
)
