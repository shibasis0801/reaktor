package dev.shibasis.reaktor.surface.compose.contracts

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SemanticObligations
import dev.shibasis.reaktor.surface.SlotKinds
import dev.shibasis.reaktor.surface.SlotSchema
import dev.shibasis.reaktor.surface.Variant

internal fun navigationOverlayContracts(): List<ComponentContract> = listOf(
    navigationBarContract,
    navigationItemContract,
    tabsContract,
    tabSetContract,
    menuContract,
    contextMenuContract,
    dialogContract,
    alertDialogContract,
    popoverContract,
    sheetContract,
    tooltipContract,
    toastHostContract,
)

private val navigationBarContract = ComponentContract(
    id = "surface.navigation-bar",
    kind = "NavigationBar",
    fields = listOf(
        FieldSchema("selected", FieldType.Text),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("edge", FieldType.Choice, "bottom", listOf("bottom", "rail")),
    ),
    events = listOf("onSelectedChange"),
    slots = listOf(SlotSchema("content", setOf("NavigationItem"))),
    variants = listOf(
        Variant("Bottom", mapOf("edge" to "bottom")),
        Variant("Rail", mapOf("edge" to "rail")),
    ),
    states = setOf("focused", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "navigation",
        actions = setOf("select"),
    ),
    anchor = composeAnchor("Navigation.kt", "NavigationBar"),
)

private val navigationItemContract = ComponentContract(
    id = "surface.navigation-item",
    kind = "NavigationItem",
    fields = listOf(
        FieldSchema("key", FieldType.Text),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("showLabel", FieldType.Flag, "true"),
    ),
    events = listOf("onSelect"),
    slots = listOf(
        SlotSchema("icon", SlotKinds.Glyph, max = 1),
        SlotSchema("label", SlotKinds.Label, max = 1),
    ),
    variants = listOf(
        Variant("Labeled", mapOf("showLabel" to "true")),
        Variant("IconOnly", mapOf("showLabel" to "false")),
    ),
    states = setOf("selected", "hovered", "focused", "disabled"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "tab", actions = setOf("select")),
    anchor = composeAnchor("Navigation.kt", "NavigationItem"),
)

private val tabsContract = ComponentContract(
    id = "surface.tabs",
    kind = "Tabs",
    fields = listOf(
        FieldSchema("selected", FieldType.Text),
        FieldSchema("style", FieldType.Choice, "underline", listOf("underline", "pill")),
    ),
    events = listOf("onSelectedChange"),
    slots = listOf(SlotSchema("content", SlotKinds.Controls)),
    variants = listOf(
        Variant("Underline", mapOf("style" to "underline")),
        Variant("Pill", mapOf("style" to "pill")),
    ),
    states = setOf("selected", "focused", "disabled"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "tablist", actions = setOf("select")),
    anchor = composeAnchor("Tabs.kt", "Tabs"),
)

private val tabSetContract = ComponentContract(
    id = "surface.tab-set",
    kind = "TabSet",
    fields = listOf(
        FieldSchema("selected", FieldType.Text),
        FieldSchema("closable", FieldType.Flag, "true"),
    ),
    events = listOf("onSelect", "onClose", "onReorder"),
    slots = listOf(
        SlotSchema("tabs", SlotKinds.Controls),
        SlotSchema("trailing", SlotKinds.Controls, max = 2),
    ),
    variants = listOf(
        Variant("Document", mapOf("closable" to "true")),
        Variant("Pinned", mapOf("closable" to "false")),
    ),
    states = setOf("selected", "dragging", "focused", "overflowing"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "tablist",
        actions = setOf("select", "close"),
    ),
    anchor = composeAnchor("TabSet.kt", "TabSet"),
)

private val menuContract = ComponentContract(
    id = "surface.menu",
    kind = "Menu",
    fields = listOf(
        FieldSchema("open", FieldType.Flag, "false"),
        FieldSchema("kind", FieldType.Choice, "dropdown", listOf("dropdown", "submenu")),
    ),
    events = listOf("onOpenChange", "onInvoke"),
    slots = listOf(
        SlotSchema("trigger", SlotKinds.Controls, max = 1),
        SlotSchema("content", SlotKinds.Controls),
    ),
    variants = listOf(
        Variant("Dropdown", mapOf("kind" to "dropdown")),
        Variant("Submenu", mapOf("kind" to "submenu")),
    ),
    states = setOf("open", "closed", "focused"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "menu",
        actions = setOf("expand", "dismiss"),
    ),
    anchor = composeAnchor("Menu.kt", "Menu"),
)

private val contextMenuContract = ComponentContract(
    id = "surface.context-menu",
    kind = "ContextMenu",
    fields = listOf(
        FieldSchema("trigger", FieldType.Choice, "secondaryClick", listOf("secondaryClick", "longPress")),
    ),
    events = listOf("onOpenChange", "onInvoke"),
    slots = listOf(
        SlotSchema("anchor"),
        SlotSchema("content", SlotKinds.Controls),
    ),
    variants = listOf(Variant("Pointer", mapOf("trigger" to "secondaryClick"))),
    states = setOf("open", "closed"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "menu", actions = setOf("dismiss")),
    anchor = composeAnchor("ContextMenu.kt", "ContextMenu"),
)

private val dialogContract = ComponentContract(
    id = "surface.dialog",
    kind = "Dialog",
    fields = listOf(
        FieldSchema("open", FieldType.Flag, "false"),
        FieldSchema("modal", FieldType.Flag, "true"),
    ),
    events = listOf("onDismiss"),
    slots = listOf(
        SlotSchema("heading", SlotKinds.Label, max = 2),
        SlotSchema("content"),
        SlotSchema("actions", SlotKinds.Controls),
    ),
    variants = listOf(
        Variant("Modal", mapOf("modal" to "true")),
        Variant("Inline", mapOf("modal" to "false")),
    ),
    states = setOf("open", "exiting", "closed"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "dialog", actions = setOf("dismiss")),
    anchor = composeAnchor("Dialog.kt", "Dialog"),
)

private val alertDialogContract = ComponentContract(
    id = "surface.alert-dialog",
    kind = "AlertDialog",
    fields = listOf(
        FieldSchema("open", FieldType.Flag, "false"),
        FieldSchema("tone", FieldType.Choice, "default", listOf("default", "danger")),
    ),
    events = listOf("onConfirm", "onDismiss"),
    slots = listOf(
        SlotSchema("heading", SlotKinds.Label, max = 2),
        SlotSchema("body"),
        SlotSchema("actions", setOf("Button"), max = 3),
    ),
    variants = listOf(
        Variant("Confirm", mapOf("tone" to "default")),
        Variant("Destructive", mapOf("tone" to "danger")),
    ),
    states = setOf("open", "exiting", "closed"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "alertdialog",
        actions = setOf("confirm", "dismiss"),
    ),
    anchor = composeAnchor("Dialog.kt", "AlertDialog"),
)

private val popoverContract = ComponentContract(
    id = "surface.popover",
    kind = "Popover",
    fields = listOf(
        FieldSchema("open", FieldType.Flag, "false"),
        FieldSchema("placement", FieldType.Choice, "bottomStart", listOf("bottomStart", "topStart")),
    ),
    events = listOf("onOpenChange"),
    slots = listOf(
        SlotSchema("trigger", SlotKinds.Controls, max = 1),
        SlotSchema("content"),
    ),
    variants = listOf(
        Variant("Anchored", mapOf("placement" to "bottomStart")),
        Variant("Compact", mapOf("placement" to "topStart")),
    ),
    states = setOf("open", "closed"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "dialog", actions = setOf("dismiss")),
    anchor = composeAnchor("Popover.kt", "Popover"),
)

private val sheetContract = ComponentContract(
    id = "surface.sheet",
    kind = "Sheet",
    fields = listOf(
        FieldSchema("open", FieldType.Flag, "false"),
        FieldSchema("edge", FieldType.Choice, "bottom", listOf("bottom", "end")),
    ),
    events = listOf("onDismiss"),
    slots = listOf(SlotSchema("content")),
    variants = listOf(
        Variant("Bottom", mapOf("edge" to "bottom")),
        Variant("Side", mapOf("edge" to "end")),
    ),
    states = setOf("open", "dragging", "exiting", "closed"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "dialog", actions = setOf("dismiss")),
    anchor = composeAnchor("Sheet.kt", "Sheet"),
)

private val tooltipContract = ComponentContract(
    id = "surface.tooltip",
    kind = "Tooltip",
    fields = listOf(
        FieldSchema("style", FieldType.Choice, "plain", listOf("plain", "rich")),
    ),
    slots = listOf(
        SlotSchema("anchor"),
        SlotSchema("tip", SlotKinds.Label),
    ),
    variants = listOf(
        Variant("Plain", mapOf("style" to "plain")),
        Variant("Rich", mapOf("style" to "rich")),
    ),
    states = setOf("visible", "hidden"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "tooltip"),
    anchor = composeAnchor("Tooltip.kt", "Tooltip"),
)

private val toastHostContract = ComponentContract(
    id = "surface.toast-host",
    kind = "ToastHost",
    fields = listOf(
        FieldSchema("placement", FieldType.Choice, "bottomEnd", listOf("bottomEnd", "topCenter")),
    ),
    events = listOf("onDismiss"),
    slots = listOf(SlotSchema("message", SlotKinds.Label)),
    variants = listOf(
        Variant("Corner", mapOf("placement" to "bottomEnd")),
        Variant("Banner", mapOf("placement" to "topCenter")),
    ),
    states = setOf("visible", "exiting", "idle"),
    semantics = SemanticObligations(
        name = AccessibleName.Content,
        role = "status",
        actions = setOf("dismiss"),
    ),
    anchor = composeAnchor("Toast.kt", "ToastHost"),
)
