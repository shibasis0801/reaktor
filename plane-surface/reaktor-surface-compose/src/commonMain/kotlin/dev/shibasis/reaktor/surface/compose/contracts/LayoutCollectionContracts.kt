package dev.shibasis.reaktor.surface.compose.contracts

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SemanticObligations
import dev.shibasis.reaktor.surface.SlotKinds
import dev.shibasis.reaktor.surface.SlotSchema
import dev.shibasis.reaktor.surface.Variant

internal fun layoutCollectionContracts(): List<ComponentContract> = listOf(
    listRowContract,
    listBoxContract,
    treeContract,
    dataTableContract,
    splitContract,
    paneHostContract,
    pullToRefreshContract,
    treemapContract,
)

private val listRowContract = ComponentContract(
    id = "surface.list-row",
    kind = "ListRow",
    fields = listOf(
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("density", FieldType.Choice, "standard", listOf("standard", "compact")),
    ),
    events = listOf("onClick"),
    slots = listOf(
        SlotSchema("headline", SlotKinds.Label, max = 2),
        SlotSchema("supporting", SlotKinds.Label, max = 2),
        SlotSchema("leading", SlotKinds.Glyph + SlotKinds.Status, max = 1),
        SlotSchema("trailing", SlotKinds.Controls, max = 2),
    ),
    variants = listOf(
        Variant("Standard", mapOf("density" to "standard")),
        Variant("Compact", mapOf("density" to "compact")),
    ),
    states = setOf("hovered", "pressed", "selected", "focused", "disabled"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "listitem", actions = setOf("click")),
    anchor = composeAnchor("ListRow.kt", "ListRow"),
)

private val listBoxContract = ComponentContract(
    id = "surface.list-box",
    kind = "ListBox",
    fields = listOf(
        FieldSchema("mode", FieldType.Choice, "Single", listOf("Single", "Multiple")),
    ),
    events = listOf("onSelectionChange", "onActivate"),
    slots = listOf(SlotSchema("row")),
    variants = listOf(
        Variant("SingleSelect", mapOf("mode" to "Single")),
        Variant("MultiSelect", mapOf("mode" to "Multiple")),
    ),
    states = setOf("focused", "scrolling", "empty"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "listbox", actions = setOf("select")),
    anchor = composeAnchor("Collections.kt", "ListBox"),
)

private val treeContract = ComponentContract(
    id = "surface.tree",
    kind = "Tree",
    fields = listOf(
        FieldSchema("mode", FieldType.Choice, "Single", listOf("Single", "Multiple")),
        FieldSchema("reorderable", FieldType.Flag, "false"),
    ),
    events = listOf("onSelectionChange", "onExpandChange", "onActivate", "onReorder"),
    slots = listOf(SlotSchema("row")),
    variants = listOf(
        Variant("Static", mapOf("reorderable" to "false")),
        Variant("Reorderable", mapOf("reorderable" to "true")),
    ),
    states = setOf("expanded", "collapsed", "selected", "focused", "dragging"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "tree",
        actions = setOf("select", "expand"),
    ),
    anchor = composeAnchor("Collections.kt", "Tree"),
)

private val dataTableContract = ComponentContract(
    id = "surface.data-table",
    kind = "DataTable",
    fields = listOf(
        FieldSchema("sortable", FieldType.Flag, "true"),
        FieldSchema("resizable", FieldType.Flag, "true"),
        FieldSchema("density", FieldType.Choice, "comfortable", listOf("compact", "comfortable")),
    ),
    events = listOf("onSelectionChange", "onSortChange", "onColumnResize"),
    slots = listOf(
        SlotSchema("header", SlotKinds.Label),
        SlotSchema("cell"),
    ),
    variants = listOf(
        Variant("Dense", mapOf("density" to "compact")),
        Variant("Comfortable", mapOf("density" to "comfortable")),
    ),
    states = setOf("sorted", "selected", "focused", "resizing", "empty"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "table", actions = setOf("select", "sort")),
    anchor = composeAnchor("DataTable.kt", "DataTable"),
)

private val splitContract = ComponentContract(
    id = "surface.split",
    kind = "Split",
    fields = listOf(
        FieldSchema("axis", FieldType.Choice, "Horizontal", listOf("Horizontal", "Vertical")),
        FieldSchema("ratio", FieldType.Fraction, "0.5"),
    ),
    events = listOf("onRatioChange"),
    slots = listOf(
        SlotSchema("first", max = 1),
        SlotSchema("second", max = 1),
    ),
    variants = listOf(
        Variant("Horizontal", mapOf("axis" to "Horizontal")),
        Variant("Vertical", mapOf("axis" to "Vertical")),
    ),
    states = setOf("dragging", "focused"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "separator", actions = setOf("resize")),
    anchor = composeAnchor("Split.kt", "Split"),
)

private val paneHostContract = ComponentContract(
    id = "surface.pane-host",
    kind = "PaneHost",
    fields = listOf(
        FieldSchema("overlay", FieldType.Flag, "false"),
    ),
    events = listOf("onPreferencesChange"),
    slots = listOf(
        SlotSchema("main", max = 1),
        SlotSchema("region"),
    ),
    variants = listOf(
        Variant("Docked", mapOf("overlay" to "false")),
        Variant("Overlay", mapOf("overlay" to "true")),
    ),
    states = setOf("resizing", "collapsed", "focused"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "region", actions = setOf("resize")),
    anchor = composeAnchor("PaneHost.kt", "PaneHost"),
)

private val pullToRefreshContract = ComponentContract(
    id = "surface.pull-to-refresh",
    kind = "PullToRefresh",
    fields = listOf(
        FieldSchema("refreshing", FieldType.Flag, "false"),
        FieldSchema("enabled", FieldType.Flag, "true"),
    ),
    events = listOf("onRefresh"),
    slots = listOf(SlotSchema("content")),
    variants = listOf(Variant("Standard", mapOf("enabled" to "true"))),
    states = setOf("idle", "pulling", "armed", "refreshing", "disabled"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "region", actions = setOf("refresh")),
    anchor = composeAnchor("PullToRefresh.kt", "PullToRefresh"),
)

private val treemapContract = ComponentContract(
    id = "surface.treemap",
    kind = "Treemap",
    fields = listOf(
        FieldSchema("nested", FieldType.Flag, "false"),
    ),
    events = listOf("onSelect"),
    slots = listOf(SlotSchema("tile")),
    variants = listOf(
        Variant("Flat", mapOf("nested" to "false")),
        Variant("Nested", mapOf("nested" to "true")),
    ),
    states = setOf("hovered", "selected", "empty"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "region", actions = setOf("select")),
    anchor = composeAnchor("Treemap.kt", "Treemap"),
)
