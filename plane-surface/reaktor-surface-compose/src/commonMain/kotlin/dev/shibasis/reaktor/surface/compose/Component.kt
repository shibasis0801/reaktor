package dev.shibasis.reaktor.surface.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.audit.ContractReconciliationReport
import dev.shibasis.reaktor.surface.audit.reconcileContractInventory
import dev.shibasis.reaktor.surface.compose.contracts.controlContracts
import dev.shibasis.reaktor.surface.compose.contracts.displayContracts
import dev.shibasis.reaktor.surface.compose.contracts.layoutCollectionContracts
import dev.shibasis.reaktor.surface.compose.contracts.navigationOverlayContracts
import dev.shibasis.reaktor.surface.target.SourceAnchor

@Composable
fun Component(
    contract: ComponentContract,
    modifier: Modifier,
    values: Map<String, String?>,
    elementId: String? = null,
    anchor: SourceAnchor? = null,
    content: @Composable (SurfaceEdits) -> Unit,
) {
    val taggedModifier = if (elementId != null) modifier.reaktorElement(elementId) else modifier
    val studio = LocalSurfaceStudio.current
    if (studio == null) {
        content(Unedited(taggedModifier))
    } else {
        val resolvedAnchor = anchor ?: taggedModifier.findSourceAnchor() ?: LocalSourceAnchor.current ?: contract.anchor
        studio.Element(
            SurfaceCall(
                kind = contract.kind,
                modifier = taggedModifier,
                fields = contract.fields.map { schema ->
                    SurfaceField(
                        name = schema.name,
                        type = schema.type,
                        value = values[schema.name] ?: schema.default,
                        choices = schema.choices,
                    )
                },
                slots = contract.slots.map { it.name },
                contract = contract,
                anchor = resolvedAnchor,
                elementId = elementId ?: taggedModifier.findReaktorElementId(),
            ),
            content,
        )
    }
}

val SurfaceContractCatalog: List<ComponentContract> =
    controlContracts() + displayContracts() + navigationOverlayContracts() + layoutCollectionContracts()

val SurfaceContracts: Map<String, ComponentContract> =
    SurfaceContractCatalog.associateBy { it.kind }

val SurfaceContractsById: Map<String, ComponentContract> =
    SurfaceContractCatalog.associateBy { it.id }

fun reconcileSurfaceContracts(requireSourceAnchors: Boolean = true): ContractReconciliationReport =
    reconcileContractInventory(
        contracts = SurfaceContractCatalog,
        expectedKinds = SurfaceContracts.keys,
        requireSourceAnchors = requireSourceAnchors,
    )
