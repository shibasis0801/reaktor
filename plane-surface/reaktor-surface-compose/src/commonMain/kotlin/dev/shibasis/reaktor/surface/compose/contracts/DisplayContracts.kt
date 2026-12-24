package dev.shibasis.reaktor.surface.compose.contracts

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SemanticObligations
import dev.shibasis.reaktor.surface.SlotKinds
import dev.shibasis.reaktor.surface.SlotSchema
import dev.shibasis.reaktor.surface.Variant

internal fun displayContracts(): List<ComponentContract> = listOf(
    textContract,
    iconContract,
    badgeContract,
    separatorContract,
    progressContract,
    sectionContract,
    barContract,
    propertyContract,
    metricContract,
    findingContract,
    stateViewContract,
)

private val textContract = ComponentContract(
    id = "surface.text",
    kind = "Text",
    fields = listOf(
        FieldSchema("text", FieldType.Text, ""),
        FieldSchema("role", FieldType.Role),
        FieldSchema("ink", FieldType.Ink),
        FieldSchema("lines", FieldType.Count, "1"),
    ),
    variants = listOf(
        Variant("Body", mapOf("role" to "body")),
        Variant("Heading", mapOf("role" to "title")),
        Variant("Code", mapOf("role" to "code")),
    ),
    states = setOf("truncated", "selectable"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "text"),
    anchor = composeAnchor("Text.kt", "Text"),
)

private val iconContract = ComponentContract(
    id = "surface.icon",
    kind = "Icon",
    fields = listOf(
        FieldSchema("ink", FieldType.Ink),
        FieldSchema("description", FieldType.Text),
        FieldSchema("decorative", FieldType.Flag, "true"),
    ),
    variants = listOf(
        Variant("Decorative", mapOf("decorative" to "true")),
        Variant("Labeled", mapOf("decorative" to "false")),
    ),
    states = setOf("disabled"),
    semantics = SemanticObligations(
        name = AccessibleName.None,
        role = "image",
        reason = "Decorative glyph when adjacent to a visible label",
    ),
    anchor = composeAnchor("Icon.kt", "Icon"),
)

private val badgeContract = ComponentContract(
    id = "surface.badge",
    kind = "Badge",
    fields = listOf(
        FieldSchema("shape", FieldType.Choice, "pill", listOf("pill", "tone")),
    ),
    slots = listOf(SlotSchema("content", SlotKinds.Label, max = 2)),
    variants = listOf(
        Variant("Pill", mapOf("shape" to "pill")),
        Variant("Tone", mapOf("shape" to "tone")),
    ),
    states = setOf("muted", "highlighted"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "status"),
    anchor = composeAnchor("Badge.kt", "Badge"),
)

private val separatorContract = ComponentContract(
    id = "surface.separator",
    kind = "Separator",
    fields = listOf(
        FieldSchema("axis", FieldType.Choice, "Horizontal", listOf("Horizontal", "Vertical")),
    ),
    variants = listOf(
        Variant("Horizontal", mapOf("axis" to "Horizontal")),
        Variant("Vertical", mapOf("axis" to "Vertical")),
    ),
    states = emptySet(),
    semantics = SemanticObligations(
        name = AccessibleName.None,
        role = "separator",
        reason = "Visual divider between sibling sections",
    ),
    anchor = composeAnchor("Separator.kt", "Separator"),
)

private val progressContract = ComponentContract(
    id = "surface.progress",
    kind = "Progress",
    fields = listOf(
        FieldSchema("value", FieldType.Fraction),
        FieldSchema("mode", FieldType.Choice, "determinate", listOf("determinate", "indeterminate")),
    ),
    variants = listOf(
        Variant("Determinate", mapOf("mode" to "determinate")),
        Variant("Indeterminate", mapOf("mode" to "indeterminate")),
    ),
    states = setOf("running", "complete"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "progressbar"),
    anchor = composeAnchor("Progress.kt", "Progress"),
)

private val sectionContract = ComponentContract(
    id = "surface.section",
    kind = "Section",
    fields = listOf(
        FieldSchema("density", FieldType.Choice, "default", listOf("default", "compact")),
    ),
    slots = listOf(
        SlotSchema("heading", SlotKinds.Label, max = 2),
        SlotSchema("trailing", SlotKinds.Controls, max = 2),
        SlotSchema("content"),
    ),
    variants = listOf(
        Variant("Default", mapOf("density" to "default")),
        Variant("Compact", mapOf("density" to "compact")),
    ),
    states = setOf("collapsed", "expanded"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "region"),
    anchor = composeAnchor("Frames.kt", "Section"),
)

private val barContract = ComponentContract(
    id = "surface.bar",
    kind = "Bar",
    fields = listOf(
        FieldSchema("role", FieldType.Choice, "toolbar", listOf("toolbar", "segmented")),
    ),
    slots = listOf(SlotSchema("content", SlotKinds.Controls)),
    variants = listOf(
        Variant("Toolbar", mapOf("role" to "toolbar")),
        Variant("SegmentTrack", mapOf("role" to "segmented")),
    ),
    states = setOf("overflowing"),
    semantics = SemanticObligations(name = AccessibleName.Label, role = "toolbar"),
    anchor = composeAnchor("Frames.kt", "Bar"),
)

private val propertyContract = ComponentContract(
    id = "surface.property",
    kind = "Property",
    fields = listOf(
        FieldSchema("layout", FieldType.Choice, "inline", listOf("inline", "stacked")),
    ),
    slots = listOf(
        SlotSchema("label", SlotKinds.Label, max = 2),
        SlotSchema("value"),
    ),
    variants = listOf(
        Variant("Inline", mapOf("layout" to "inline")),
        Variant("Stacked", mapOf("layout" to "stacked")),
    ),
    states = setOf("copied", "editable"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "term"),
    anchor = composeAnchor("Frames.kt", "Property"),
)

private val metricContract = ComponentContract(
    id = "surface.metric",
    kind = "Metric",
    fields = listOf(
        FieldSchema("trend", FieldType.Choice, "none", listOf("none", "delta")),
    ),
    slots = listOf(
        SlotSchema("label", SlotKinds.Label, max = 2),
        SlotSchema("value", SlotKinds.Status, max = 2),
        SlotSchema("trend", SlotKinds.Status, max = 1),
        SlotSchema("detail", SlotKinds.Label, max = 2),
    ),
    variants = listOf(
        Variant("Scalar", mapOf("trend" to "none")),
        Variant("Delta", mapOf("trend" to "delta")),
    ),
    states = setOf("loading", "stale"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "status"),
    anchor = composeAnchor("Frames.kt", "Metric"),
)

private val findingContract = ComponentContract(
    id = "surface.finding",
    kind = "Finding",
    fields = listOf(
        FieldSchema("selected", FieldType.Flag, "false"),
        FieldSchema("severity", FieldType.Choice, "info", listOf("info", "warn", "danger")),
    ),
    slots = listOf(
        SlotSchema("mark", SlotKinds.Glyph + SlotKinds.Status, max = 1),
        SlotSchema("title", SlotKinds.Label, max = 2),
        SlotSchema("aside", SlotKinds.Status),
        SlotSchema("detail"),
        SlotSchema("evidence"),
        SlotSchema("fix"),
    ),
    variants = listOf(
        Variant("Info", mapOf("severity" to "info")),
        Variant("Warning", mapOf("severity" to "warn")),
        Variant("Error", mapOf("severity" to "danger")),
    ),
    states = setOf("expanded", "resolved"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "alert"),
    anchor = composeAnchor("Frames.kt", "Finding"),
)

private val stateViewContract = ComponentContract(
    id = "surface.state-view",
    kind = "StateView",
    fields = listOf(
        FieldSchema(
            "state",
            FieldType.Choice,
            "Empty",
            listOf("Empty", "Loading", "Failed", "Unavailable", "Gone", "Stale"),
        ),
        FieldSchema("surface", FieldType.Choice, "full", listOf("full", "strip")),
    ),
    slots = listOf(
        SlotSchema("reason", SlotKinds.Label, max = 2),
        SlotSchema("action", setOf("Button"), max = 2),
    ),
    variants = listOf(
        Variant("Full", mapOf("surface" to "full")),
        Variant("Strip", mapOf("surface" to "strip")),
    ),
    states = setOf("empty", "loading", "failed", "unavailable", "gone", "stale"),
    semantics = SemanticObligations(name = AccessibleName.Content, role = "status"),
    anchor = composeAnchor("StateView.kt", "StateView"),
)
