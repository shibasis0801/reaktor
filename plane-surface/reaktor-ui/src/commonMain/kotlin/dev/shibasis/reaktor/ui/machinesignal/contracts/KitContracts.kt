package dev.shibasis.reaktor.ui.machinesignal.contracts

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SemanticObligations
import dev.shibasis.reaktor.surface.SlotKinds
import dev.shibasis.reaktor.surface.SlotSchema
import dev.shibasis.reaktor.surface.Variant
import dev.shibasis.reaktor.surface.audit.ContractReconciliationReport
import dev.shibasis.reaktor.surface.audit.reconcileContractInventory
import dev.shibasis.reaktor.surface.compose.Appearance
import dev.shibasis.reaktor.surface.compose.AppearanceKey
import dev.shibasis.reaktor.surface.compose.SurfaceContractCatalog
import dev.shibasis.reaktor.surface.compose.SurfaceContracts
import dev.shibasis.reaktor.surface.target.SourceAnchor
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSnapshot
import dev.shibasis.reaktor.ui.machinesignal.auditMachineSignalTokenContrast
import dev.shibasis.reaktor.ui.machinesignal.surface.MachineSignalAppearances

private const val KIT_SOURCE_FILE =
    "reaktor/plane-surface/reaktor-ui/src/commonMain/kotlin/dev/shibasis/reaktor/ui/machinesignal/MachineSignalKit.kt"

private fun kitAnchor(symbol: String): SourceAnchor = SourceAnchor(
    file = KIT_SOURCE_FILE,
    symbol = symbol,
    module = "reaktor-ui",
)

object KitContracts {
    val StatusDot: ComponentContract = ComponentContract(
        id = "machinesignal.status-dot",
        kind = "StatusDot",
        fields = listOf(
            FieldSchema("shape", FieldType.Choice, "rounded", listOf("rounded", "square")),
        ),
        variants = listOf(
            Variant("Rounded", mapOf("shape" to "rounded")),
            Variant("MatrixSquare", mapOf("shape" to "square")),
        ),
        semantics = SemanticObligations(
            name = AccessibleName.None,
            role = "image",
            reason = "Decorative status indicator paired with adjacent status text",
        ),
        anchor = kitAnchor("StatusDot"),
    )

    val RoundDot: ComponentContract = ComponentContract(
        id = "machinesignal.round-dot",
        kind = "RoundDot",
        fields = listOf(
            FieldSchema("ink", FieldType.Ink),
        ),
        variants = listOf(
            Variant("Neutral", mapOf("ink" to "Text")),
            Variant("Muted", mapOf("ink" to "Muted")),
        ),
        semantics = SemanticObligations(
            name = AccessibleName.None,
            role = "image",
            reason = "Decorative circular marker adjacent to labeled content",
        ),
        anchor = kitAnchor("RoundDot"),
    )

    val KeyValueRow: ComponentContract = ComponentContract(
        id = "machinesignal.key-value-row",
        kind = "KeyValueRow",
        fields = listOf(
            FieldSchema("key", FieldType.Text, ""),
            FieldSchema("value", FieldType.Text, ""),
            FieldSchema("truth", FieldType.Text, "Live"),
            FieldSchema("layout", FieldType.Choice, "board", listOf("board", "editor")),
        ),
        variants = listOf(
            Variant("Board", mapOf("layout" to "board")),
            Variant("Editor", mapOf("layout" to "editor")),
        ),
        states = setOf("live", "cached", "unknown"),
        semantics = SemanticObligations(
            name = AccessibleName.Content,
            role = "term",
        ),
        anchor = kitAnchor("KeyValueRow"),
    )

    val NotWiredYet: ComponentContract = ComponentContract(
        id = "machinesignal.not-wired-yet",
        kind = "NotWiredYet",
        fields = listOf(
            FieldSchema("what", FieldType.Text, ""),
            FieldSchema("turnsOnWith", FieldType.Text, ""),
        ),
        variants = listOf(
            Variant("Unavailable", mapOf("what" to "Feature")),
        ),
        states = setOf("unavailable"),
        semantics = SemanticObligations(
            name = AccessibleName.Content,
            role = "status",
        ),
        anchor = kitAnchor("NotWiredYet"),
    )

    val ContextBar: ComponentContract = ComponentContract(
        id = "machinesignal.context-bar",
        kind = "ContextBar",
        fields = listOf(
            FieldSchema("breadcrumb", FieldType.Text, ""),
            FieldSchema("truth", FieldType.Text),
            FieldSchema("density", FieldType.Choice, "board", listOf("board", "editor")),
        ),
        slots = listOf(SlotSchema("trailing", SlotKinds.Controls)),
        variants = listOf(
            Variant("Board", mapOf("density" to "board")),
            Variant("Editor", mapOf("density" to "editor")),
        ),
        semantics = SemanticObligations(
            name = AccessibleName.Content,
            role = "navigation",
        ),
        anchor = kitAnchor("ContextBar"),
    )

    val StatusPill: ComponentContract = ComponentContract(
        id = "machinesignal.status-pill",
        kind = "StatusPill",
        fields = listOf(
            FieldSchema("label", FieldType.Text, ""),
            FieldSchema("ink", FieldType.Ink),
        ),
        variants = listOf(
            Variant("Ok", mapOf("ink" to "Ok")),
            Variant("Warn", mapOf("ink" to "Warn")),
            Variant("Danger", mapOf("ink" to "Danger")),
        ),
        semantics = SemanticObligations(
            name = AccessibleName.Content,
            role = "status",
        ),
        anchor = kitAnchor("StatusPill"),
    )

    val All: List<ComponentContract> = listOf(
        StatusDot,
        RoundDot,
        KeyValueRow,
        NotWiredYet,
        ContextBar,
        StatusPill,
    )

    val ByKind: Map<String, ComponentContract> = All.associateBy(ComponentContract::kind)

    val CombinedContracts: Map<String, ComponentContract> = SurfaceContracts + ByKind
}

data class KitInventoryReport(
    val snapshotId: String,
    val contracts: ContractReconciliationReport,
    val missingAppearances: List<String>,
    val contrastProblems: List<String>,
) {
    val healthy: Boolean
        get() = contracts.reconciled && missingAppearances.isEmpty() && contrastProblems.isEmpty()
}

fun reconcileKitInventory(
    snapshot: MachineSignalSnapshot = MachineSignalSnapshot.Board,
): KitInventoryReport {
    val combined = SurfaceContractCatalog + KitContracts.All
    val expectedKinds = SurfaceContracts.keys + KitContracts.ByKind.keys
    val contractReport = reconcileContractInventory(
        contracts = combined,
        expectedKinds = expectedKinds,
        requireSourceAnchors = true,
    )
    val appearances = MachineSignalAppearances(snapshot)
    val missing = RequiredMachineSignalAppearances.filter { key ->
        key !in appearances || appearances[key] === key.default
    }.map(AppearanceKey<*>::name)
    val contrastProblems = auditMachineSignalTokenContrast(snapshot)
    return KitInventoryReport(
        snapshotId = snapshot.id,
        contracts = contractReport,
        missingAppearances = missing,
        contrastProblems = contrastProblems,
    )
}

private val RequiredMachineSignalAppearances: List<AppearanceKey<*>> = listOf(
    Appearance.Button,
    Appearance.Switch,
    Appearance.Radio,
    Appearance.Tab,
    Appearance.Chip,
    Appearance.MenuPanel,
    Appearance.MenuItem,
    Appearance.Dialog,
    Appearance.Sheet,
    Appearance.Field,
    Appearance.Toast,
    Appearance.Checkbox,
    Appearance.Progress,
    Appearance.ListRow,
    Appearance.Separator,
    Appearance.Tooltip,
    Appearance.Popover,
    Appearance.Command,
    Appearance.StateView,
    Appearance.Badge,
    Appearance.Sparkline,
    Appearance.Bars,
    Appearance.RangeBar,
    Appearance.Row,
    Appearance.Splitter,
    Appearance.DocumentTab,
    Appearance.TabClose,
    Appearance.TableRow,
    Appearance.TableHeader,
    Appearance.Scrollbar,
    Appearance.Island,
    Appearance.Text,
    Appearance.Icon,
    Appearance.Bar,
    Appearance.Section,
    Appearance.Property,
    Appearance.Metric,
    Appearance.Finding,
)
