package dev.shibasis.reaktor.blueprint.editor

import dev.shibasis.reaktor.surface.Chord
import dev.shibasis.reaktor.surface.Command
import dev.shibasis.reaktor.surface.CommandId
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.KeyName

/** Typed command vocabulary parsed from [CommandId]s for exhaustive dispatch in [GraphEditor]. */
internal sealed interface GraphEditorAction {
    data object Delete : GraphEditorAction
    data object Undo : GraphEditorAction
    data object Redo : GraphEditorAction
    data object Copy : GraphEditorAction
    data object Cut : GraphEditorAction
    data object Paste : GraphEditorAction
    data object Duplicate : GraphEditorAction
    data object SelectAll : GraphEditorAction
    data object Comment : GraphEditorAction
    data object Straighten : GraphEditorAction
    data class Align(val edge: Edge) : GraphEditorAction
    data object Save : GraphEditorAction
    data object AddNode : GraphEditorAction
    data object OpenPalette : GraphEditorAction
    data object Find : GraphEditorAction
    data object Rename : GraphEditorAction
    data object RenameOrCommit : GraphEditorAction
    data object Tidy : GraphEditorAction
    data object Remark : GraphEditorAction
    data object Describe : GraphEditorAction
    data object ShowKeys : GraphEditorAction
    data object ToggleMinimap : GraphEditorAction
    data object Escape : GraphEditorAction
    data class PickTool(val tool: EditorTool) : GraphEditorAction
    data class PickLinkTool(val relate: Boolean) : GraphEditorAction
    data object ToggleToolLock : GraphEditorAction
    data object Group : GraphEditorAction
    data object Ungroup : GraphEditorAction
    data object ToggleCollapse : GraphEditorAction
    data class Nudge(val dx: Int, val dy: Int, val far: Boolean = false) : GraphEditorAction
    data class Distribute(val horizontal: Boolean) : GraphEditorAction
    data class Flip(val horizontal: Boolean) : GraphEditorAction
    data class Walk(val dx: Int, val dy: Int) : GraphEditorAction
    data class Grow(val dx: Int, val dy: Int) : GraphEditorAction
    data class SetBookmark(val slot: Int) : GraphEditorAction
    data class GoToBookmark(val slot: Int) : GraphEditorAction
}

private val StaticEditorActions: Map<String, GraphEditorAction> = mapOf(
    "edit-delete" to GraphEditorAction.Delete,
    "edit-delete-back" to GraphEditorAction.Delete,
    "edit-undo" to GraphEditorAction.Undo,
    "edit-redo" to GraphEditorAction.Redo,
    "edit-redo-y" to GraphEditorAction.Redo,
    "edit-copy" to GraphEditorAction.Copy,
    "edit-cut" to GraphEditorAction.Cut,
    "edit-paste" to GraphEditorAction.Paste,
    "edit-duplicate" to GraphEditorAction.Duplicate,
    "edit-select-all" to GraphEditorAction.SelectAll,
    "edit-comment" to GraphEditorAction.Comment,
    "edit-straighten" to GraphEditorAction.Straighten,
    "edit-align-top" to GraphEditorAction.Align(Edge.Top),
    "edit-align-middle" to GraphEditorAction.Align(Edge.Middle),
    "edit-align-bottom" to GraphEditorAction.Align(Edge.Bottom),
    "edit-align-left" to GraphEditorAction.Align(Edge.Left),
    "edit-align-centre" to GraphEditorAction.Align(Edge.Centre),
    "edit-align-right" to GraphEditorAction.Align(Edge.Right),
    "edit-save" to GraphEditorAction.Save,
    "edit-add-node" to GraphEditorAction.AddNode,
    "edit-palette" to GraphEditorAction.OpenPalette,
    "edit-palette-p" to GraphEditorAction.OpenPalette,
    "edit-find" to GraphEditorAction.Find,
    "edit-rename" to GraphEditorAction.Rename,
    "edit-rename-enter" to GraphEditorAction.RenameOrCommit,
    "edit-tidy" to GraphEditorAction.Tidy,
    "edit-remark" to GraphEditorAction.Remark,
    "edit-describe" to GraphEditorAction.Describe,
    "edit-keys" to GraphEditorAction.ShowKeys,
    "edit-minimap" to GraphEditorAction.ToggleMinimap,
    "edit-escape" to GraphEditorAction.Escape,
    "tool-select" to GraphEditorAction.PickTool(EditorTool.Select),
    "tool-select-key" to GraphEditorAction.PickTool(EditorTool.Select),
    "tool-hand" to GraphEditorAction.PickTool(EditorTool.Hand),
    "tool-box" to GraphEditorAction.PickTool(EditorTool.Box),
    "tool-box-key" to GraphEditorAction.PickTool(EditorTool.Box),
    "tool-diamond" to GraphEditorAction.PickTool(EditorTool.Diamond),
    "tool-diamond-key" to GraphEditorAction.PickTool(EditorTool.Diamond),
    "tool-ellipse" to GraphEditorAction.PickTool(EditorTool.Ellipse),
    "tool-ellipse-key" to GraphEditorAction.PickTool(EditorTool.Ellipse),
    "tool-arrow" to GraphEditorAction.PickTool(EditorTool.Arrow),
    "tool-arrow-key" to GraphEditorAction.PickTool(EditorTool.Arrow),
    "tool-line" to GraphEditorAction.PickTool(EditorTool.Line),
    "tool-line-key" to GraphEditorAction.PickTool(EditorTool.Line),
    "tool-link" to GraphEditorAction.PickLinkTool(relate = false),
    "tool-relate" to GraphEditorAction.PickLinkTool(relate = true),
    "tool-text" to GraphEditorAction.PickTool(EditorTool.Text),
    "tool-text-key" to GraphEditorAction.PickTool(EditorTool.Text),
    "tool-eraser" to GraphEditorAction.PickTool(EditorTool.Eraser),
    "tool-eraser-key" to GraphEditorAction.PickTool(EditorTool.Eraser),
    "tool-frame" to GraphEditorAction.PickTool(EditorTool.Frame),
    "tool-pencil" to GraphEditorAction.PickTool(EditorTool.Pencil),
    "tool-pencil-x" to GraphEditorAction.PickTool(EditorTool.Pencil),
    "tool-pencil-key" to GraphEditorAction.PickTool(EditorTool.Pencil),
    "tool-image" to GraphEditorAction.PickTool(EditorTool.Image),
    "tool-lock" to GraphEditorAction.ToggleToolLock,
    "edit-group" to GraphEditorAction.Group,
    "edit-ungroup" to GraphEditorAction.Ungroup,
    "edit-collapse" to GraphEditorAction.ToggleCollapse,
    "pan-left" to GraphEditorAction.Nudge(-1, 0),
    "pan-right" to GraphEditorAction.Nudge(1, 0),
    "pan-up" to GraphEditorAction.Nudge(0, -1),
    "pan-down" to GraphEditorAction.Nudge(0, 1),
    "edit-nudge-far-left" to GraphEditorAction.Nudge(-1, 0, far = true),
    "edit-nudge-far-right" to GraphEditorAction.Nudge(1, 0, far = true),
    "edit-nudge-far-up" to GraphEditorAction.Nudge(0, -1, far = true),
    "edit-nudge-far-down" to GraphEditorAction.Nudge(0, 1, far = true),
    "edit-distribute-horizontal" to GraphEditorAction.Distribute(horizontal = true),
    "edit-distribute-vertical" to GraphEditorAction.Distribute(horizontal = false),
    "edit-flip-horizontal" to GraphEditorAction.Flip(horizontal = true),
    "edit-flip-vertical" to GraphEditorAction.Flip(horizontal = false),
    "edit-walk-left" to GraphEditorAction.Walk(-1, 0),
    "edit-walk-right" to GraphEditorAction.Walk(1, 0),
    "edit-walk-up" to GraphEditorAction.Walk(0, -1),
    "edit-walk-down" to GraphEditorAction.Walk(0, 1),
    "edit-grow-left" to GraphEditorAction.Grow(-1, 0),
    "edit-grow-right" to GraphEditorAction.Grow(1, 0),
    "edit-grow-up" to GraphEditorAction.Grow(0, -1),
    "edit-grow-down" to GraphEditorAction.Grow(0, 1),
)

internal fun parseEditorAction(command: CommandId): GraphEditorAction? {
    StaticEditorActions[command.value]?.let { return it }
    if (command.value.startsWith("edit-mark-")) {
        command.value.removePrefix("edit-mark-").toIntOrNull()?.let { return GraphEditorAction.SetBookmark(it) }
    }
    if (command.value.startsWith("edit-go-")) {
        command.value.removePrefix("edit-go-").toIntOrNull()?.let { return GraphEditorAction.GoToBookmark(it) }
    }
    return null
}

internal val ViewCommandIds = setOf(
    "fit", "fit-selection", "zoom-in-primary-shift", "zoom-in", "zoom-out", "reset-zoom",
    "zoom-in-primary", "zoom-out-primary", "reset-zoom-primary", "centre-selection",
    "next-card", "previous-card", "pan-left", "pan-right", "pan-up", "pan-down",
    "page-up", "page-down", "page-left", "page-right",
)

internal val UnimplementedCommandIds = setOf(
    "edit-theme", "edit-load", "edit-clear", "edit-export", "edit-copy-styles",
    "edit-paste-styles", "edit-send-backward", "edit-bring-forward", "edit-copy-png",
    "edit-grid", "edit-zen", "edit-snap", "edit-stats", "edit-view", "edit-hyperlink",
    "edit-lock", "edit-send-to-back", "edit-bring-to-front", "tool-image",
)

internal val InspectionCommandIds = setOf(
    "tool-select", "tool-select-key", "tool-hand", "tool-lock",
    "edit-select-all", "edit-copy", "edit-find", "edit-keys", "edit-escape", "edit-minimap",
)

internal fun viewerCommands(enterOpens: Boolean): CommandSet =
    CommandSet(EditorCommands.commands.filter { it.id.value in ViewCommandIds })

internal val EditorCommands = CommandSet(
    listOf(
        Command(CommandId("edit-theme"), "Toggle theme", Chord.Of(KeyName.D, shift = true, alt = true)),
        Command(CommandId("edit-load"), "Load scene", Chord.Of(KeyName.O, primary = true)),
        Command(CommandId("edit-clear"), "Clear canvas", Chord.Of(KeyName.Delete, primary = true)),
        Command(CommandId("edit-export"), "Export image", Chord.Of(KeyName.E, primary = true, shift = true)),
        Command(CommandId("edit-copy-styles"), "Copy styles", Chord.Of(KeyName.C, primary = true, alt = true)),
        Command(CommandId("edit-paste-styles"), "Paste styles", Chord.Of(KeyName.V, primary = true, alt = true)),
        Command(CommandId("edit-send-backward"), "Send backward", Chord.Of(KeyName.LeftBracket, primary = true)),
        Command(CommandId("edit-bring-forward"), "Bring forward", Chord.Of(KeyName.RightBracket, primary = true)),
        Command(CommandId("edit-copy-png"), "Copy as PNG", Chord.Of(KeyName.C, shift = true, alt = true)),
        Command(CommandId("edit-grid"), "Toggle grid", Chord.Of(KeyName.Apostrophe, primary = true)),
        Command(CommandId("edit-zen"), "Toggle zen mode", Chord.Of(KeyName.Z, alt = true)),
        Command(CommandId("edit-snap"), "Toggle object snapping", Chord.Of(KeyName.S, alt = true)),
        Command(CommandId("edit-stats"), "Toggle statistics", Chord.Of(KeyName.Slash, alt = true)),
        Command(CommandId("edit-view"), "Toggle view mode", Chord.Of(KeyName.R, alt = true)),
        Command(CommandId("edit-hyperlink"), "Hyperlink", Chord.Of(KeyName.K, primary = true)),
        Command(CommandId("edit-lock"), "Toggle element lock", Chord.Of(KeyName.L, primary = true, shift = true)),
        Command(CommandId("edit-send-to-back"), "Send to back", Chord.Platform(Chord.Of(KeyName.LeftBracket, primary = true, alt = true), Chord.Of(KeyName.LeftBracket, primary = true, shift = true))),
        Command(CommandId("edit-bring-to-front"), "Bring to front", Chord.Platform(Chord.Of(KeyName.RightBracket, primary = true, alt = true), Chord.Of(KeyName.RightBracket, primary = true, shift = true))),
        Command(CommandId("zoom-in-primary-shift"), "Zoom in", Chord.Of(KeyName.Equals, primary = true, shift = true)),
        Command(CommandId("fit-selection"), "Fill view with selection", Chord.Of(KeyName.Digit3, shift = true)),
        Command(CommandId("fit"), "Frame everything", Chord.Of(KeyName.Digit1, shift = true)),
        Command(CommandId("zoom-in"), "Zoom in", Chord.Of(KeyName.Equals)),
        Command(CommandId("zoom-out"), "Zoom out", Chord.Of(KeyName.Minus)),
        Command(CommandId("reset-zoom"), "Reset zoom", Chord.Of(KeyName.Digit0, shift = true)),
        Command(CommandId("zoom-in-primary"), "Zoom in", Chord.Of(KeyName.Equals, primary = true)),
        Command(CommandId("zoom-out-primary"), "Zoom out", Chord.Of(KeyName.Minus, primary = true)),
        Command(CommandId("reset-zoom-primary"), "Reset zoom", Chord.Of(KeyName.Digit0, primary = true)),
        Command(CommandId("centre-selection"), "Frame the selection", Chord.Of(KeyName.Digit2, shift = true)),
        Command(CommandId("next-card"), "Next card", Chord.Of(KeyName.RightBracket)),
        Command(CommandId("previous-card"), "Previous card", Chord.Of(KeyName.LeftBracket)),
        Command(CommandId("pan-left"), "Pan left", Chord.Of(KeyName.Left)),
        Command(CommandId("pan-right"), "Pan right", Chord.Of(KeyName.Right)),
        Command(CommandId("pan-up"), "Pan up", Chord.Of(KeyName.Up)),
        Command(CommandId("pan-down"), "Pan down", Chord.Of(KeyName.Down)),
        Command(CommandId("page-up"), "Move a page up", Chord.Of(KeyName.PageUp)),
        Command(CommandId("page-down"), "Move a page down", Chord.Of(KeyName.PageDown)),
        Command(CommandId("page-left"), "Move a page left", Chord.Of(KeyName.PageUp, shift = true)),
        Command(CommandId("page-right"), "Move a page right", Chord.Of(KeyName.PageDown, shift = true)),
        Command(CommandId("tool-select"), "Selection", Chord.Of(KeyName.V)),
        Command(CommandId("tool-select-key"), "Selection", Chord.Of(KeyName.Digit1)),
        Command(CommandId("tool-hand"), "Hand: drag to pan", Chord.Of(KeyName.H)),
        Command(CommandId("tool-box"), "Rectangle: draw a capture", Chord.Of(KeyName.R)),
        Command(CommandId("tool-box-key"), "Rectangle: draw a capture", Chord.Of(KeyName.Digit2)),
        Command(CommandId("tool-diamond"), "Diamond: draw a capture", Chord.Of(KeyName.D)),
        Command(CommandId("tool-diamond-key"), "Diamond: draw a capture", Chord.Of(KeyName.Digit3)),
        Command(CommandId("tool-ellipse"), "Ellipse: draw a capture", Chord.Of(KeyName.O)),
        Command(CommandId("tool-ellipse-key"), "Ellipse: draw a capture", Chord.Of(KeyName.Digit4)),
        Command(CommandId("tool-arrow"), "Arrow: draw a capture", Chord.Of(KeyName.A)),
        Command(CommandId("tool-arrow-key"), "Arrow: draw a capture", Chord.Of(KeyName.Digit5)),
        Command(CommandId("tool-line"), "Line: draw a capture", Chord.Of(KeyName.L)),
        Command(CommandId("tool-line-key"), "Line: draw a capture", Chord.Of(KeyName.Digit6)),
        Command(CommandId("tool-link"), "Link cards", Chord.Of(KeyName.A, shift = true, alt = true)),
        Command(CommandId("tool-relate"), "Relate cards", Chord.Of(KeyName.L, shift = true, alt = true)),
        Command(CommandId("tool-pencil"), "Pencil", Chord.Of(KeyName.P)),
        Command(CommandId("tool-pencil-x"), "Pencil", Chord.Of(KeyName.X)),
        Command(CommandId("tool-pencil-key"), "Pencil", Chord.Of(KeyName.Digit7)),
        Command(CommandId("tool-image"), "Insert image", Chord.Of(KeyName.Digit9)),
        Command(CommandId("tool-text"), "Text: add a comment", Chord.Of(KeyName.T)),
        Command(CommandId("tool-text-key"), "Text: add a comment", Chord.Of(KeyName.Digit8)),
        Command(CommandId("tool-eraser"), "Eraser: click or drag over what to remove", Chord.Of(KeyName.E)),
        Command(CommandId("tool-eraser-key"), "Eraser: click or drag over what to remove", Chord.Of(KeyName.Digit0)),
        Command(CommandId("tool-frame"), "Frame: drag around cards", Chord.Of(KeyName.F)),
        Command(CommandId("tool-lock"), "Keep the tool after use", Chord.Of(KeyName.Q)),
        Command(CommandId("edit-delete"), "Delete", Chord.Of(KeyName.Delete)),
        Command(CommandId("edit-delete-back"), "Delete", Chord.Of(KeyName.Backspace)),
        Command(CommandId("edit-undo"), "Undo", Chord.Of(KeyName.Z, primary = true)),
        Command(CommandId("edit-redo"), "Redo", Chord.Of(KeyName.Z, primary = true, shift = true)),
        Command(CommandId("edit-redo-y"), "Redo", Chord.Of(KeyName.Y, primary = true)),
        Command(CommandId("edit-copy"), "Copy", Chord.Of(KeyName.C, primary = true)),
        Command(CommandId("edit-cut"), "Cut", Chord.Of(KeyName.X, primary = true)),
        Command(CommandId("edit-paste"), "Paste", Chord.Of(KeyName.V, primary = true)),
        Command(CommandId("edit-duplicate"), "Duplicate", Chord.Of(KeyName.D, primary = true)),
        Command(CommandId("edit-select-all"), "Select all", Chord.Of(KeyName.A, primary = true)),
        Command(CommandId("edit-group"), "Group into a frame", Chord.Of(KeyName.G, primary = true)),
        Command(CommandId("edit-ungroup"), "Ungroup", Chord.Of(KeyName.G, primary = true, shift = true)),
        Command(CommandId("edit-collapse"), "Collapse or restore the group", Chord.Of(KeyName.G, primary = true, alt = true)),
        Command(CommandId("edit-align-top"), "Align top", Chord.Of(KeyName.Up, primary = true, shift = true)),
        Command(CommandId("edit-align-bottom"), "Align bottom", Chord.Of(KeyName.Down, primary = true, shift = true)),
        Command(CommandId("edit-align-left"), "Align left", Chord.Of(KeyName.Left, primary = true, shift = true)),
        Command(CommandId("edit-align-right"), "Align right", Chord.Of(KeyName.Right, primary = true, shift = true)),
        Command(CommandId("edit-distribute-horizontal"), "Distribute horizontally", Chord.Of(KeyName.H, alt = true)),
        Command(CommandId("edit-distribute-vertical"), "Distribute vertically", Chord.Of(KeyName.V, alt = true)),
        Command(CommandId("edit-flip-horizontal"), "Flip horizontally", Chord.Of(KeyName.H, shift = true)),
        Command(CommandId("edit-flip-vertical"), "Flip vertically", Chord.Of(KeyName.V, shift = true)),
        Command(CommandId("edit-nudge-far-left"), "Move the selection left", Chord.Of(KeyName.Left, shift = true)),
        Command(CommandId("edit-nudge-far-right"), "Move the selection right", Chord.Of(KeyName.Right, shift = true)),
        Command(CommandId("edit-nudge-far-up"), "Move the selection up", Chord.Of(KeyName.Up, shift = true)),
        Command(CommandId("edit-nudge-far-down"), "Move the selection down", Chord.Of(KeyName.Down, shift = true)),
        Command(CommandId("edit-rename-enter"), "Edit the text", Chord.Of(KeyName.Enter)),
        Command(CommandId("edit-escape"), "Cancel", Chord.Of(KeyName.Escape)),
        Command(CommandId("edit-save"), "Save", Chord.Of(KeyName.S, primary = true)),
        Command(CommandId("edit-find"), "Find on the canvas", Chord.Of(KeyName.F, primary = true)),
        Command(CommandId("edit-add-node"), "Add a node", Chord.Of(KeyName.Tab)),
        Command(CommandId("edit-palette"), "Command palette", Chord.Of(KeyName.Slash, primary = true)),
        Command(CommandId("edit-palette-p"), "Command palette", Chord.Of(KeyName.P, primary = true, shift = true)),
        Command(CommandId("edit-keys"), "Keyboard shortcuts", Chord.Of(KeyName.Slash, shift = true)),
        Command(CommandId("edit-rename"), "Rename", Chord.Of(KeyName.F2)),
        Command(CommandId("edit-comment"), "Comment the selection", Chord.Of(KeyName.C)),
        Command(CommandId("edit-straighten"), "Straighten connections", Chord.Of(KeyName.Q, shift = true)),
        Command(CommandId("edit-align-middle"), "Align middle", Chord.Of(KeyName.W, shift = true, alt = true)),
        Command(CommandId("edit-align-centre"), "Align centre", Chord.Of(KeyName.S, shift = true, alt = true)),
        Command(CommandId("edit-tidy"), "Tidy up the selection", Chord.Of(KeyName.T, shift = true, alt = true)),
        Command(CommandId("edit-remark"), "Note on the node", Chord.Of(KeyName.C, alt = true)),
        Command(CommandId("edit-describe"), "Describe a change for an agent", Chord.Of(KeyName.Slash)),
        Command(CommandId("edit-minimap"), "Show or hide the minimap", Chord.Of(KeyName.M)),
        Command(CommandId("edit-walk-left"), "Go to the card before", Chord.Of(KeyName.Left, alt = true)),
        Command(CommandId("edit-walk-right"), "Go to the card after", Chord.Of(KeyName.Right, alt = true)),
        Command(CommandId("edit-walk-up"), "Go to the card above", Chord.Of(KeyName.Up, alt = true)),
        Command(CommandId("edit-walk-down"), "Go to the card below", Chord.Of(KeyName.Down, alt = true)),
        Command(CommandId("edit-grow-right"), "Add a linked card to the right", Chord.Of(KeyName.Right, primary = true)),
        Command(CommandId("edit-grow-left"), "Add a linked card to the left", Chord.Of(KeyName.Left, primary = true)),
        Command(CommandId("edit-grow-down"), "Add a linked card below", Chord.Of(KeyName.Down, primary = true)),
        Command(CommandId("edit-grow-up"), "Add a linked card above", Chord.Of(KeyName.Up, primary = true)),
    ) + (1..9).flatMap { slot ->
        val key = KeyName.valueOf("Digit$slot")
        listOf(
            Command(CommandId("edit-mark-$slot"), "Set bookmark $slot", Chord.Of(key, control = true)),
            Command(CommandId("edit-go-$slot"), "Go to bookmark $slot", Chord.Of(key, alt = true)),
        )
    },
)
