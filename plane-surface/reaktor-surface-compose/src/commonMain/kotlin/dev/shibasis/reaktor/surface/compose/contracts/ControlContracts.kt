package dev.shibasis.reaktor.surface.compose.contracts

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SemanticObligations
import dev.shibasis.reaktor.surface.SlotKinds
import dev.shibasis.reaktor.surface.SlotSchema
import dev.shibasis.reaktor.surface.Variant
import dev.shibasis.reaktor.surface.target.SourceAnchor

internal fun controlContracts(): List<ComponentContract> = listOf(
    buttonContract,
    actionGroupContract,
    checkboxContract,
    switchContract,
    radioGroupContract,
    toggleGroupContract,
    sliderContract,
    textFieldContract,
    secureTextFieldContract,
    draftFieldContract,
    selectContract,
    datePickerContract,
)

internal fun composeAnchor(file: String, symbol: String): SourceAnchor = SourceAnchor(
    file = "$COMPOSE_SOURCE_ROOT/$file",
    symbol = symbol,
    module = "reaktor-surface-compose",
)

private const val COMPOSE_SOURCE_ROOT =
    "reaktor/plane-surface/reaktor-surface-compose/src/commonMain/kotlin/dev/shibasis/reaktor/surface/compose"

private val buttonContract = ComponentContract(
    id = "surface.button",
    kind = "Button",
    fields = listOf(
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("busy", FieldType.Flag, "false"),
        FieldSchema("tone", FieldType.Choice, "primary", listOf("primary", "secondary", "ghost", "danger")),
    ),
    events = listOf("onActivate", "onClick"),
    slots = listOf(SlotSchema("content", SlotKinds.Label, max = 3)),
    variants = listOf(
        Variant("Primary", mapOf("tone" to "primary")),
        Variant("Secondary", mapOf("tone" to "secondary")),
        Variant("Ghost", mapOf("tone" to "ghost")),
        Variant("Danger", mapOf("tone" to "danger")),
    ),
    states = setOf("hovered", "pressed", "focused", "disabled", "busy"),
    semantics = SemanticObligations(
        name = AccessibleName.Content,
        role = "button",
        actions = setOf("click"),
    ),
    anchor = composeAnchor("Button.kt", "Button"),
)

private val actionGroupContract = ComponentContract(
    id = "surface.action-group",
    kind = "ActionGroup",
    fields = listOf(
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("axis", FieldType.Choice, "Horizontal", listOf("Horizontal", "Vertical")),
    ),
    events = listOf("onSelect"),
    slots = listOf(SlotSchema("content", SlotKinds.Controls)),
    variants = listOf(
        Variant("Horizontal", mapOf("axis" to "Horizontal")),
        Variant("Vertical", mapOf("axis" to "Vertical")),
    ),
    states = setOf("focused", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "group",
        actions = setOf("select"),
    ),
    anchor = composeAnchor("ActionGroup.kt", "ActionGroup"),
)

private val checkboxContract = ComponentContract(
    id = "surface.checkbox",
    kind = "Checkbox",
    fields = listOf(
        FieldSchema("state", FieldType.Choice, "Unchecked", listOf("Unchecked", "Checked", "Mixed")),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("triState", FieldType.Flag, "false"),
    ),
    events = listOf("onCheckedChange"),
    slots = listOf(SlotSchema("content", SlotKinds.Label, max = 2)),
    variants = listOf(
        Variant("Binary", mapOf("triState" to "false")),
        Variant("TriState", mapOf("triState" to "true")),
    ),
    states = setOf("checked", "mixed", "hovered", "pressed", "focused", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Content,
        role = "checkbox",
        actions = setOf("toggle"),
    ),
    anchor = composeAnchor("Checkbox.kt", "Checkbox"),
)

private val switchContract = ComponentContract(
    id = "surface.switch",
    kind = "Switch",
    fields = listOf(
        FieldSchema("checked", FieldType.Flag, "false"),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("size", FieldType.Choice, "default", listOf("default", "compact")),
    ),
    events = listOf("onCheckedChange"),
    slots = listOf(SlotSchema("content", SlotKinds.Label, max = 2)),
    variants = listOf(
        Variant("Default", mapOf("size" to "default")),
        Variant("Compact", mapOf("size" to "compact")),
    ),
    states = setOf("checked", "hovered", "pressed", "focused", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Content,
        role = "switch",
        actions = setOf("toggle"),
    ),
    anchor = composeAnchor("Switch.kt", "Switch"),
)

private val radioGroupContract = ComponentContract(
    id = "surface.radio-group",
    kind = "RadioGroup",
    fields = listOf(
        FieldSchema("selected", FieldType.Text),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("presentation", FieldType.Choice, "list", listOf("list", "segmented")),
    ),
    events = listOf("onSelectedChange"),
    slots = listOf(SlotSchema("content", SlotKinds.Controls)),
    variants = listOf(
        Variant("RadioList", mapOf("presentation" to "list")),
        Variant("Segmented", mapOf("presentation" to "segmented")),
    ),
    states = setOf("selected", "focused", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "radiogroup",
        actions = setOf("select"),
    ),
    anchor = composeAnchor("RadioGroup.kt", "RadioGroup"),
)

private val toggleGroupContract = ComponentContract(
    id = "surface.toggle-group",
    kind = "ToggleGroup",
    fields = listOf(
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("mode", FieldType.Choice, "multiple", listOf("multiple", "single")),
    ),
    events = listOf("onSelectionChange"),
    slots = listOf(SlotSchema("content", SlotKinds.Controls)),
    variants = listOf(
        Variant("Multi", mapOf("mode" to "multiple")),
        Variant("Single", mapOf("mode" to "single")),
    ),
    states = setOf("selected", "focused", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "group",
        actions = setOf("toggle"),
    ),
    anchor = composeAnchor("ToggleGroup.kt", "ToggleGroup"),
)

private val sliderContract = ComponentContract(
    id = "surface.slider",
    kind = "Slider",
    fields = listOf(
        FieldSchema("value", FieldType.Fraction),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("steps", FieldType.Count, "0"),
    ),
    events = listOf("onValueChange", "onValueChangeFinished"),
    variants = listOf(
        Variant("Continuous", mapOf("steps" to "0")),
        Variant("Discrete", mapOf("steps" to "10")),
    ),
    states = setOf("hovered", "pressed", "focused", "dragging", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "slider",
        actions = setOf("setProgress"),
    ),
    anchor = composeAnchor("Slider.kt", "Slider"),
)

private val textFieldContract = ComponentContract(
    id = "surface.text-field",
    kind = "TextField",
    fields = listOf(
        FieldSchema("label", FieldType.Text),
        FieldSchema("value", FieldType.Text, ""),
        FieldSchema("placeholder", FieldType.Text),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("error", FieldType.Flag, "false"),
        FieldSchema("readOnly", FieldType.Flag, "false"),
        FieldSchema("multiline", FieldType.Flag, "false"),
    ),
    events = listOf("onValueChange", "onSubmit"),
    slots = listOf(
        SlotSchema("placeholder", SlotKinds.Words, max = 1),
        SlotSchema("leading", SlotKinds.Glyph, max = 1),
        SlotSchema("trailing", SlotKinds.Controls, max = 2),
    ),
    variants = listOf(
        Variant("SingleLine", mapOf("multiline" to "false")),
        Variant("Multiline", mapOf("multiline" to "true")),
    ),
    states = setOf("focused", "hovered", "error", "disabled", "readOnly"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "textbox",
        actions = setOf("setText"),
    ),
    anchor = composeAnchor("TextField.kt", "TextField"),
)

private val secureTextFieldContract = ComponentContract(
    id = "surface.secure-text-field",
    kind = "SecureTextField",
    fields = listOf(
        FieldSchema("label", FieldType.Text),
        FieldSchema("placeholder", FieldType.Text),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("error", FieldType.Flag, "false"),
        FieldSchema("revealed", FieldType.Flag, "false"),
    ),
    events = listOf("onSubmit"),
    slots = listOf(
        SlotSchema("placeholder", SlotKinds.Words, max = 1),
        SlotSchema("leading", SlotKinds.Glyph, max = 1),
        SlotSchema("trailing", SlotKinds.Controls, max = 1),
    ),
    variants = listOf(
        Variant("Masked", mapOf("revealed" to "false")),
        Variant("Revealed", mapOf("revealed" to "true")),
    ),
    states = setOf("focused", "error", "disabled", "masked"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "password",
        actions = setOf("setText"),
    ),
    anchor = composeAnchor("TextField.kt", "SecureTextField"),
)

private val draftFieldContract = ComponentContract(
    id = "surface.draft-field",
    kind = "DraftField",
    fields = listOf(
        FieldSchema("dirty", FieldType.Flag, "false"),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("layout", FieldType.Choice, "inline", listOf("inline", "explicit")),
    ),
    events = listOf("onCommit", "onRevert"),
    slots = listOf(SlotSchema("content", SlotKinds.Controls, max = 2)),
    variants = listOf(
        Variant("Inline", mapOf("layout" to "inline")),
        Variant("ExplicitCommit", mapOf("layout" to "explicit")),
    ),
    states = setOf("focused", "dirty", "invalid", "saving", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "textbox",
        actions = setOf("setText", "commit"),
    ),
    anchor = composeAnchor("DraftField.kt", "rememberDraftState"),
)

private val selectContract = ComponentContract(
    id = "surface.select",
    kind = "Select",
    fields = listOf(
        FieldSchema("selected", FieldType.Text),
        FieldSchema("enabled", FieldType.Flag, "true"),
        FieldSchema("presentation", FieldType.Choice, "dropdown", listOf("dropdown", "compact")),
    ),
    events = listOf("onSelectedChange"),
    slots = listOf(
        SlotSchema("trigger", SlotKinds.Label, max = 2),
        SlotSchema("content", SlotKinds.Controls),
    ),
    variants = listOf(
        Variant("Dropdown", mapOf("presentation" to "dropdown")),
        Variant("Compact", mapOf("presentation" to "compact")),
    ),
    states = setOf("open", "closed", "focused", "hovered", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "combobox",
        actions = setOf("expand", "select"),
    ),
    anchor = composeAnchor("Select.kt", "Select"),
)

private val datePickerContract = ComponentContract(
    id = "surface.date-picker",
    kind = "DatePicker",
    fields = listOf(
        FieldSchema("selected", FieldType.Text),
        FieldSchema("entry", FieldType.Choice, "Calendar", listOf("Calendar", "Typed")),
    ),
    events = listOf("onDateSelected"),
    variants = listOf(
        Variant("Calendar", mapOf("entry" to "Calendar")),
        Variant("Typed", mapOf("entry" to "Typed")),
    ),
    states = setOf("open", "focused", "invalid", "disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.Label,
        role = "dialog",
        actions = setOf("selectDate"),
    ),
    anchor = composeAnchor("DatePicker.kt", "DatePicker"),
)
