package dev.shibasis.reaktor.surface

/** Constraints supplied by a renderer. A route or selection never changes when these change. */
data class SurfaceConstraints(
    val widthDp: Float,
    val heightDp: Float,
    val textScale: Float = 1f,
    val hasFinePointer: Boolean = false,
)

enum class PaneLayout { Compact, Medium, Expanded }
enum class PaneRole { Navigation, Primary, Supporting }

data class EntryPresentation(val entryId: String, val role: PaneRole)

data class PresentationPlan(
    val layout: PaneLayout,
    val panes: List<EntryPresentation>,
    val focusedEntryId: String,
)

fun SurfaceConstraints.layout(breakpoints: Breakpoints = Breakpoints.Default): PaneLayout {
    val usableWidth = widthDp / textScale.coerceAtLeast(1f)
    return when {
        usableWidth >= breakpoints.expanded && heightDp >= 480f -> PaneLayout.Expanded
        usableWidth >= breakpoints.medium -> PaneLayout.Medium
        else -> PaneLayout.Compact
    }
}

fun presentationPlan(
    routeEntryId: String,
    supportingEntryId: String?,
    constraints: SurfaceConstraints,
    breakpoints: Breakpoints = Breakpoints.Desktop,
): PresentationPlan {
    val layout = constraints.layout(breakpoints)
    val panes = buildList {
        if (layout != PaneLayout.Compact) add(EntryPresentation("navigation", PaneRole.Navigation))
        add(EntryPresentation(routeEntryId, PaneRole.Primary))
        if (layout == PaneLayout.Expanded && supportingEntryId != null) {
            add(EntryPresentation(supportingEntryId, PaneRole.Supporting))
        }
    }
    return PresentationPlan(layout, panes, routeEntryId)
}
