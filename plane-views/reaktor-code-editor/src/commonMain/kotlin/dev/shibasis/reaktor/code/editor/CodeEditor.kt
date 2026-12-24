package dev.shibasis.reaktor.code.editor

import dev.shibasis.reaktor.ui.machinesignal.shapes

import dev.shibasis.reaktor.ui.machinesignal.colors

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isShiftPressed as isPointerShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setText
import androidx.compose.ui.semantics.insertTextAtCursor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import dev.shibasis.reaktor.code.CodeDiagnostic
import dev.shibasis.reaktor.code.CodeHover
import dev.shibasis.reaktor.code.CodeIntelligence
import dev.shibasis.reaktor.code.CodePosition
import dev.shibasis.reaktor.code.CodeSeverity
import dev.shibasis.reaktor.code.CodeSpan
import dev.shibasis.reaktor.code.editor.review.EvidenceGutterMark
import dev.shibasis.reaktor.code.editor.review.LocalEvidenceGutter
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.surface.compose.Island
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.findReaktorElementId
import dev.shibasis.reaktor.surface.compose.reaktorElement
import dev.shibasis.reaktor.surface.compose.rememberLease
import dev.shibasis.reaktor.ui.machinesignal.LocalMachineSignalFonts
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Character advance and line box in pixels. The plane is monospaced, so both are constants. */
data class CodeMetrics(val charWidth: Float, val lineHeight: Float)

object CodePalette {
    fun color(token: CodeToken): Color = with(MachineSignal.Editor.Code) {
        when (token) {
            CodeToken.Keyword -> Keyword
            CodeToken.Type -> Type
            CodeToken.Function -> Function
            CodeToken.Builtin -> Builtin
            CodeToken.Number -> Number
            CodeToken.Text -> Text
            CodeToken.Comment -> Comment
            CodeToken.Doc -> Doc
            CodeToken.Annotation -> Annotation
            CodeToken.Operator -> Operator
            CodeToken.Bracket -> Bracket
            CodeToken.Plain -> MachineSignal.Editor.Text
        }
    }

    fun color(severity: CodeSeverity): Color = when (severity) {
        CodeSeverity.Error -> MachineSignal.Status.Error
        CodeSeverity.Warning -> MachineSignal.Status.Warn
        else -> MachineSignal.Editor.Source
    }
}

@Composable
fun rememberCodeEditorState(
    text: String = "",
    language: CodeLanguage = CodeLanguage.Plain,
    uri: String = "reaktor://scratch",
    readOnly: Boolean = false,
): CodeEditorState = remember(uri) { CodeEditorState(text, language, uri, readOnly) }

/**
 * The code plane used everywhere in reaktor: a virtualised line list with its own caret, so a
 * 20k-line file scrolls at the cost of the viewport rather than the document. Deliberately a
 * scan-and-quick-edit surface — refactoring stays in the IDE that [onOpenExternally] jumps to.
 */
@Composable
fun CodeEditor(
    state: CodeEditorState,
    modifier: Modifier = Modifier,
    intelligence: CodeIntelligence = CodeIntelligence.None,
    showGutter: Boolean = true,
    showStatusBar: Boolean = true,
    fontSize: TextUnit = MachineSignal.Editor.Code.fontSize,
    onRun: (() -> Unit)? = null,
    onOpenExternally: (() -> Unit)? = null,
    tag: String = "code-editor",
    softWrap: Boolean = state.language === CodeLanguage.Markdown,
    focusRequester: FocusRequester? = null,
    epoch: Long = LocalIslandEpoch.current,
) {
    val markdown = state.language === CodeLanguage.Markdown
    if (markdown && state.readOnly && state.presentation == CodePresentation.Preview) {
        MarkdownPreview(state, modifier, tag)
        return
    }
    val lifecycleScope = rememberCoroutineScope()
    val islandModifier = (if (modifier.findReaktorElementId() == null) {
        modifier.reaktorElement("code-editor:$tag")
    } else {
        modifier
    }).semantics { contentDescription = "${state.language.label} code editor" }
    Island(
        commands = CommandSet(emptyList()),
        onInvoke = {},
        modifier = islandModifier,
        focusable = false,
        epoch = epoch,
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column {
                if (markdown && !state.readOnly) Row(
                    Modifier.fillMaxWidth().padding(MachineSignal.Space.s2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Markdown", role = Type.Meta, ink = Ink.Muted)
                    Spacer(Modifier.weight(1f))
                    CodeChromeAction(
                        if (state.presentation == CodePresentation.Source) "Preview" else "Edit source",
                        "$tag-presentation",
                    ) {
                        state.presentation = if (state.presentation == CodePresentation.Source) {
                            CodePresentation.Preview
                        } else {
                            CodePresentation.Source
                        }
                    }
                }
                if (markdown && state.presentation == CodePresentation.Preview) {
                    MarkdownPreview(
                        state,
                        Modifier.fillMaxWidth().weight(1f).padding(MachineSignal.Space.s3),
                        tag,
                        scrollable = true,
                    )
                } else {
                    EditorSurface(
                        state,
                        Modifier.fillMaxWidth().weight(1f),
                        intelligence,
                        showGutter,
                        showStatusBar,
                        fontSize,
                        onRun,
                        onOpenExternally,
                        tag,
                        softWrap,
                        focusRequester,
                        lifecycleScope,
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorSurface(
    state: CodeEditorState,
    modifier: Modifier,
    intelligence: CodeIntelligence,
    showGutter: Boolean,
    showStatusBar: Boolean,
    fontSize: TextUnit,
    onRun: (() -> Unit)?,
    onOpenExternally: (() -> Unit)?,
    tag: String,
    softWrap: Boolean,
    focusRequester: FocusRequester?,
    lifecycleScope: CoroutineScope,
) {
    val signalColors = MachineSignal.colors
    val fonts = LocalMachineSignalFonts.current
    val density = LocalDensity.current
    val clipboard = LocalClipboardManager.current
    val measurer = rememberTextMeasurer()
    val localFocus = remember { FocusRequester() }
    val focus = focusRequester ?: localFocus
    val listState = rememberLazyListState()
    val hScroll = remember { CodeHorizontalViewport() }

    val style = remember(fontSize, fonts, signalColors.textStrong) {
        TextStyle(
            fontFamily = fonts.mono,
            fontSize = fontSize,
            lineHeight = fontSize * MachineSignal.Editor.Code.lineHeight,
            color = signalColors.textStrong,
        )
    }
    val metrics = remember(style, measurer, density) {
        val probe = measurer.measure(AnnotatedString("0".repeat(64)), style)
        CodeMetrics(probe.size.width / 64f, max(probe.size.height.toFloat(), with(density) { style.lineHeight.roundToPx().toFloat() }))
    }
    val lineHeightDp = with(density) { metrics.lineHeight.toDp() }
    val gutterWidth = with(density) {
        if (!showGutter) 0.dp
        else ((state.document.lineCount.toString().length * metrics.charWidth).toDp() +
            MachineSignal.Editor.Code.gutterPaddingX * 2).coerceAtLeast(MachineSignal.Editor.Code.lineNumberWidth)
    }
    var focused by remember { mutableStateOf(false) }
    var viewportWidth by remember { mutableIntStateOf(0) }
    val columns = if (softWrap && viewportWidth > 0) maxOf(1, (viewportWidth / metrics.charWidth).toInt()) else Int.MAX_VALUE
    val rows = remember(state.document, columns) { CodeRows(state.document, columns) }
    val contentWidth = remember(state.document, metrics, density, softWrap, viewportWidth) {
        if (softWrap) viewportWidth.toFloat() else state.document.longestLine * metrics.charWidth +
            with(density) { MachineSignal.Editor.Code.gutterPaddingX.toPx() * 2 }
    }
    LaunchedEffect(contentWidth, viewportWidth) {
        hScroll.resize(contentWidth, viewportWidth)
    }
    var caretOn by remember { mutableStateOf(true) }
    var completionItems by remember { mutableStateOf<List<CodeCompletionItem>>(emptyList()) }
    var completionSelected by remember { mutableIntStateOf(0) }
    var completionTick by remember { mutableIntStateOf(0) }
    var hover by remember { mutableStateOf<CodeHover?>(null) }

    val prefix = state.document.prefixAt(state.caret)
    val completions = remember(completionItems, prefix) { filterCompletions(completionItems, prefix) }
    val occurrences = rememberOccurrences(state)

    fun closeCompletions() {
        completionItems = emptyList()
        completionSelected = 0
    }

    fun requestCompletions() {
        if (state.editingLanguage !== CodeLanguage.Markdown) completionTick++
    }

    val leaseEpoch = LocalIslandEpoch.current
    val intelligenceLease = key(intelligence, state.uri) {
        rememberLease(leaseEpoch) {
            AutoCloseable {
                if (intelligence !== CodeIntelligence.None) {
                    val uri = state.uri
                    if (lifecycleScope.isActive) {
                        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            runCatchingCancellable { intelligence.closed(uri) }
                        }
                    } else {
                        val interceptor = lifecycleScope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext
                        val closeScope = CoroutineScope(SupervisorJob() + interceptor)
                        closeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            runCatchingCancellable { intelligence.closed(uri) }
                        }.invokeOnCompletion { closeScope.cancel() }
                    }
                }
            }
        }
    }
    LaunchedEffect(intelligenceLease) {
        if (intelligence !== CodeIntelligence.None) runCatchingCancellable { intelligence.opened(state.source) }
    }
    LaunchedEffect(intelligence, state.uri, state.version) {
        if (state.version > 0 && intelligence !== CodeIntelligence.None) {
            delay(180)
            runCatching { intelligence.changed(state.source) }
        }
    }
    LaunchedEffect(intelligence, state.uri) {
        runCatching { intelligence.diagnostics(state.uri).collect { state.diagnostics = it } }
    }
    LaunchedEffect(completionTick) {
        if (completionTick == 0) return@LaunchedEffect
        val at = state.caret
        val local = documentCompletions(state)
        completionItems = local
        completionSelected = 0
        val remote = runCatching { intelligence.completions(state.uri, at) }.getOrDefault(emptyList())
        if (remote.isNotEmpty() && state.caret.line == at.line) {
            completionItems = mergeCompletions(remote, local)
            completionSelected = 0
        }
    }
    LaunchedEffect(intelligence, state.uri, state.caret, state.version) {
        hover = null
        if (!intelligence.status.available) return@LaunchedEffect
        delay(HoverDelayMillis)
        hover = runCatching { intelligence.hover(state.uri, state.caret) }.getOrNull()
    }
    LaunchedEffect(focused, state.caret) {
        caretOn = true
        if (!focused) return@LaunchedEffect
        while (true) {
            delay(CaretBlinkMillis)
            caretOn = !caretOn
        }
    }
    LaunchedEffect(state.caret, if (state.readOnly) null else rows, metrics, viewportWidth) {
        val visible = listState.layoutInfo.visibleItemsInfo
        val first = visible.firstOrNull()?.index ?: 0
        val last = visible.lastOrNull()?.index ?: 0
        val page = max(1, last - first)
        val caretRow = rows.indexOf(state.caret)
        when {
            caretRow <= first -> listState.scrollToItem(max(0, caretRow - 1))
            caretRow >= last -> listState.scrollToItem(max(0, caretRow - page + 1))
        }
        if (!softWrap && viewportWidth > 0) {
            val x = (state.caret.column * metrics.charWidth).toInt()
            val margin = (metrics.charWidth * 6).toInt()
            when {
                x - margin < hScroll.value -> hScroll.scrollTo(max(0, x - margin))
                x + margin > hScroll.value + viewportWidth -> hScroll.scrollTo(x + margin - viewportWidth)
            }
        }
    }

    val onKey: (KeyEvent) -> Boolean = handler@{ event ->
        if (event.type != KeyEventType.KeyDown) return@handler false
        val command = event.isCtrlPressed || event.isMetaPressed
        val shift = event.isShiftPressed
        val alt = event.isAltPressed
        val pageLines = max(1, listState.layoutInfo.visibleItemsInfo.size - 1)

        if (completions.isNotEmpty()) when (event.key) {
            Key.DirectionDown -> {
                completionSelected = (completionSelected + 1) % completions.size
                return@handler true
            }
            Key.DirectionUp -> {
                completionSelected = (completionSelected + completions.size - 1) % completions.size
                return@handler true
            }
            Key.Enter, Key.Tab -> if (!command) {
                completions.getOrNull(completionSelected)?.let { state.applyCompletion(it.completion) }
                closeCompletions()
                return@handler true
            }
            Key.Escape -> {
                closeCompletions()
                return@handler true
            }
        }

        when (event.key) {
            Key.Escape -> {
                if (shift || command || alt) return@handler false
                if (state.findVisible) state.closeFind() else state.clearSelection()
                return@handler true
            }
            Key.Enter, Key.NumPadEnter -> {
                if (command) {
                    onRun?.invoke()
                    return@handler onRun != null
                }
                return@handler state.newline()
            }
            Key.Tab -> return@handler !command && !alt && state.indent(add = !shift)
            Key.Backspace -> {
                val handled = if (command || alt) state.deleteWord(forward = false) else state.backspace()
                if (completionItems.isNotEmpty()) requestCompletions()
                return@handler handled
            }
            Key.Delete -> return@handler if (alt) state.deleteWord(forward = true) else state.deleteForward()
            Key.DirectionLeft -> {
                closeCompletions()
                when {
                    command -> state.moveLineEdge(toStart = true, extend = shift)
                    alt -> state.moveWord(forward = false, extend = shift)
                    else -> state.moveHorizontal(forward = false, extend = shift)
                }
                return@handler true
            }
            Key.DirectionRight -> {
                closeCompletions()
                when {
                    command -> state.moveLineEdge(toStart = false, extend = shift)
                    alt -> state.moveWord(forward = true, extend = shift)
                    else -> state.moveHorizontal(forward = true, extend = shift)
                }
                return@handler true
            }
            Key.DirectionUp -> {
                if (alt) return@handler state.moveLines(up = true)
                closeCompletions()
                if (command) state.moveDocumentEdge(toStart = true, extend = shift) else state.moveVertical(-1, shift, rows)
                return@handler true
            }
            Key.DirectionDown -> {
                if (alt) return@handler state.moveLines(up = false)
                closeCompletions()
                if (command) state.moveDocumentEdge(toStart = false, extend = shift) else state.moveVertical(1, shift, rows)
                return@handler true
            }
            Key.MoveHome -> {
                if (command) state.moveDocumentEdge(toStart = true, extend = shift)
                else state.moveLineEdge(toStart = true, extend = shift)
                return@handler true
            }
            Key.MoveEnd -> {
                if (command) state.moveDocumentEdge(toStart = false, extend = shift)
                else state.moveLineEdge(toStart = false, extend = shift)
                return@handler true
            }
            Key.PageUp -> {
                state.moveVertical(-pageLines, shift, rows)
                return@handler true
            }
            Key.PageDown -> {
                state.moveVertical(pageLines, shift, rows)
                return@handler true
            }
        }

        if (command) when (event.key) {
            Key.A -> {
                state.selectAll()
                return@handler true
            }
            Key.C -> {
                state.selectedText?.let { clipboard.setText(AnnotatedString(it)) }
                return@handler true
            }
            Key.X -> {
                val cut = state.selectedText ?: state.document.line(state.caret.line)
                clipboard.setText(AnnotatedString(cut))
                return@handler state.selection?.let { state.edit(it, "") } ?: state.deleteLines()
            }
            Key.V -> {
                val pasted = clipboard.getText()?.text ?: return@handler true
                closeCompletions()
                return@handler state.edit(state.selection ?: CodeSpan.at(state.caret), pasted)
            }
            Key.Z -> return@handler if (shift) state.redo() else state.undo()
            Key.Y -> return@handler state.redo()
            Key.F -> {
                state.openFind(state.selectedText)
                return@handler true
            }
            Key.G -> {
                state.findNext(forward = !shift)
                return@handler true
            }
            Key.D -> return@handler state.duplicateLines()
            Key.K -> return@handler state.deleteLines()
            Key.Slash -> return@handler state.toggleComment()
            Key.Spacebar -> {
                requestCompletions()
                return@handler true
            }
            Key.B -> {
                onOpenExternally?.invoke()
                return@handler onOpenExternally != null
            }
            else -> return@handler false
        }

        val codePoint = event.utf16CodePoint
        if (!alt && codePoint >= 32 && codePoint != 127) {
            val typed = if (codePoint <= 0xffff) codePoint.toChar().toString() else {
                val pair = codePoint - 0x10000
                "${(0xd800 + (pair shr 10)).toChar()}${(0xdc00 + (pair and 0x3ff)).toChar()}"
            }
            if (!state.type(typed)) return@handler false
            if (typed[0].isWordChar() || typed == ".") requestCompletions() else closeCompletions()
            return@handler true
        }
        false
    }

    Column(
        modifier.background(signalColors.canvas)
            .border(MachineSignal.Space.s0_25, if (focused) signalColors.accentLine else signalColors.lineSubtle)
            // The editor keeps its own document and caret rather than wrapping a text field, so
            // no `SetText` action reached it and no harness could fill it in — which is how the
            // desktop MCP flow ended up unable to supply a tool's arguments. Reading is already
            // covered: every line is its own Text node. `editableText` is deliberately left off,
            // because publishing the whole buffer here would duplicate those lines under every
            // text query.
            .semantics {
                setText { value ->
                    if (state.readOnly) false else { state.replaceAll(value.text); true }
                }
            }
            .testTag(tag),
    ) {
        if (state.findVisible) CodeFindBar(state, Modifier.fillMaxWidth(), tag)
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f)
                .focusRequester(focus)
                .onFocusChanged { focused = it.isFocused }
                .onPreviewKeyEvent(onKey)
                .focusable(interactionSource = remember { MutableInteractionSource() })
                .semantics {
                    contentDescription = "${state.language.label} editor, ${state.document.lineCount} lines"
                    setText { value ->
                        if (state.readOnly) false else { state.replaceAll(value.text); true }
                    }
                    insertTextAtCursor { value -> state.type(value.text) }
                }
                .testTag("$tag-surface"),
        ) {
            val gutterWidthPx = with(density) { gutterWidth.roundToPx() }
            val measuredViewportWidth = if (constraints.hasBoundedWidth) {
                (constraints.maxWidth - gutterWidthPx).coerceAtLeast(0)
            } else 0
            val effectiveViewportWidth = if (measuredViewportWidth > 0) measuredViewportWidth else viewportWidth
            val effectiveColumns = if (softWrap && effectiveViewportWidth > 0) {
                maxOf(1, (effectiveViewportWidth / metrics.charWidth).toInt())
            } else Int.MAX_VALUE
            val effectiveRows = remember(state.document, effectiveColumns) {
                if (effectiveColumns == columns) rows else CodeRows(state.document, effectiveColumns)
            }
            LaunchedEffect(measuredViewportWidth) {
                if (measuredViewportWidth > 0 && viewportWidth != measuredViewportWidth) {
                    viewportWidth = measuredViewportWidth
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().pointerInput(state, metrics, effectiveRows) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
                        if (!down.isConsumed) {
                            focus.requestFocus()
                            val row = listState.layoutInfo.visibleItemsInfo.lastOrNull { it.offset <= down.position.y }
                            val at = if (row == null || down.position.y >= row.offset + row.size) state.document.end
                                else positionOf(Offset(down.position.x - gutterWidth.toPx() + hScroll.value, 0f), row.index, effectiveRows, metrics)
                            state.moveTo(at, currentEvent.keyboardModifiers.isPointerShiftPressed)
                        }
                    }
                },
            ) {
                items(effectiveRows.size) { index ->
                    CodeLine(
                        rowIndex = index,
                        rows = effectiveRows,
                        state = state,
                        metrics = metrics,
                        style = style,
                        lineHeight = lineHeightDp,
                        gutterWidth = gutterWidth,
                        showGutter = showGutter,
                        occurrences = occurrences,
                        caretVisible = focused && caretOn,
                        hScroll = hScroll,
                        viewportWidth = effectiveViewportWidth,
                        onViewportWidth = { measured -> if (measured > 0 && viewportWidth != measured) viewportWidth = measured },
                        onPress = { focus.requestFocus() },
                    )
                }
            }
            if (completions.isNotEmpty() && focused) {
                CodeCompletionPopup(
                    items = completions,
                    selected = completionSelected,
                    offset = completionOffset(state, effectiveRows, listState, metrics, hScroll.value, gutterWidth, density),
                    onPick = { item -> state.applyCompletion(item.completion); closeCompletions() },
                    tag = tag,
                )
            }
            val problem = state.diagnostics.firstOrNull { state.caret in it.span.ordered }
            when {
                problem != null -> CodeTip(problem.message, problem.source, CodePalette.color(problem.severity).syntaxInk(signalColors), "$tag-diagnostic")
                else -> hover?.let { CodeTip(it.text, intelligence.status.name, signalColors.textMuted, "$tag-hover") }
            }
        }
        if (showStatusBar) CodeStatusBar(state, intelligence, onOpenExternally, tag)
    }
}

@Composable
private fun LineGutterMark(line: Int, startColumn: Int, problems: List<CodeDiagnostic>, modifier: Modifier) {
    val verdict = LocalEvidenceGutter.current?.get(line)
    if (startColumn == 0 && verdict != null) {
        EvidenceGutterMark(verdict, modifier)
        return
    }
    val worst = problems.minByOrNull { it.severity.ordinal } ?: return
    val color = CodePalette.color(worst.severity).syntaxInk(MachineSignal.colors)
    Box(modifier.padding(start = 2.dp).width(3.dp).fillMaxHeight().background(color))
}

@Composable
private fun CodeLine(
    rowIndex: Int,
    rows: CodeRows,
    state: CodeEditorState,
    metrics: CodeMetrics,
    style: TextStyle,
    lineHeight: Dp,
    gutterWidth: Dp,
    showGutter: Boolean,
    occurrences: List<CodeSpan>,
    caretVisible: Boolean,
    hScroll: CodeHorizontalViewport,
    viewportWidth: Int,
    onViewportWidth: (Int) -> Unit,
    onPress: () -> Unit,
) {
    val signalColors = MachineSignal.colors
    val row = rows[rowIndex]
    val index = row.line
    val text = state.document.line(index)
    val spans = state.spans(index)
    val firstColumn = (row.start + (hScroll.value / metrics.charWidth).toInt()).coerceIn(row.start, row.end)
    val visibleColumns = if (viewportWidth > 0 && metrics.charWidth > 0f) {
        (viewportWidth / metrics.charWidth).toInt() + 2
    } else {
        UnmeasuredVisibleColumns
    }
    val lastColumn = (firstColumn + visibleColumns).coerceAtMost(row.end)
    val annotated = remember(text, spans, firstColumn, lastColumn, signalColors) {
        AnnotatedString(
            text = text.substring(firstColumn, lastColumn),
            spanStyles = spans.mapNotNull {
                val start = maxOf(it.start, firstColumn)
                val end = minOf(it.end, lastColumn)
                if (start < end) AnnotatedString.Range(SpanStyle(color = codeInk(it.token, signalColors)),
                    start - firstColumn, end - firstColumn) else null
            },
        )
    }
    val selection = state.selectionOn(index)
    val onCaretLine = state.caret.line == index
    val onCaretRow = rows.indexOf(state.caret) == rowIndex
    val matches = state.findMatches.filter { it.start.line == index }
    val marks = occurrences.filter { it.start.line == index }
    val problems = state.diagnostics.filter { index >= it.span.ordered.start.line && index <= it.span.ordered.end.line }
    val clicks = remember { ClickTracker() }

    Row(Modifier.height(lineHeight).fillMaxWidth()) {
        if (showGutter) {
            Box(
                Modifier.width(gutterWidth).fillMaxHeight().background(signalColors.surface),
                contentAlignment = Alignment.CenterEnd,
            ) {
                androidx.compose.material3.Text(
                    text = if (row.start == 0) "${index + 1}" else "",
                    style = style.copy(
                        color = if (onCaretLine) signalColors.text else signalColors.textMuted,
                        fontWeight = if (onCaretLine) FontWeight.Medium else FontWeight.Normal,
                    ),
                    maxLines = 1,
                    modifier = Modifier.padding(end = MachineSignal.Editor.Code.gutterPaddingX),
                )
                LineGutterMark(index, row.start, problems, Modifier.align(Alignment.CenterStart))
            }
        }
        Box(
            Modifier.weight(1f).fillMaxHeight().clipToBounds()
                .onSizeChanged { if (it.width > 0) onViewportWidth(it.width) }
                .scrollable(hScroll.scrollState, Orientation.Horizontal),
        ) {
            Box(
                Modifier.fillMaxSize()
                    .pointerHoverIcon(PointerIcon.Text)
                    .drawWithContent {
                        if (onCaretLine && selection == null) {
                            drawRect(signalColors.rowSelected, size = Size(size.width, size.height))
                        }
                        translate(left = -hScroll.value.toFloat() - row.start * metrics.charWidth) {
                        marks.forEach { fillColumns(it.start.column, it.end.column, metrics, signalColors.textMuted.copy(alpha = .13f)) }
                        matches.forEach { fillColumns(it.start.column, it.end.column, metrics, signalColors.warn.copy(alpha = .24f)) }
                        selection?.let { fillColumns(it.first, it.last + 1, metrics, signalColors.selection) }
                        }
                        drawContent()
                        translate(left = -hScroll.value.toFloat() - row.start * metrics.charWidth) {
                        problems.forEach { problem ->
                            val span = problem.span.ordered
                            val from = if (span.start.line == index) span.start.column else 0
                            val to = if (span.end.line == index) span.end.column else text.length
                            squiggle(from, maxOf(to, from + 1), metrics, CodePalette.color(problem.severity).syntaxInk(signalColors))
                        }
                        if (caretVisible && onCaretRow) {
                            drawRect(
                                color = signalColors.controlAccent,
                                topLeft = Offset(state.caret.column * metrics.charWidth, 1f),
                                size = Size(MachineSignal.Editor.Code.caretWidth.toPx(), size.height - 2f),
                            )
                        }
                        }
                    }
                    .pointerInput(state, metrics, rowIndex, rows) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            onPress()
                            val extend = currentEvent.keyboardModifiers.isPointerShiftPressed
                            val at = positionOf(down.position + Offset(hScroll.value.toFloat(), 0f), rowIndex, rows, metrics)
                            when (clicks.register(at)) {
                                2 -> state.selectWordAt(at)
                                3 -> state.selectLines(at.line, at.line)
                                else -> state.moveTo(at, extend)
                            }
                            down.consume()
                            drag(down.id) { change ->
                                state.moveTo(positionOf(change.position + Offset(hScroll.value.toFloat(), 0f), rowIndex, rows, metrics), extend = true)
                                change.consume()
                            }
                        }
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                androidx.compose.material3.Text(text = annotated, style = style, softWrap = false, maxLines = 1,
                    modifier = Modifier.graphicsLayer { translationX = (firstColumn - row.start) * metrics.charWidth - hScroll.value })
            }
        }
    }
}

@Composable
private fun CodeFindBar(state: CodeEditorState, modifier: Modifier, tag: String) = Row(
    modifier.height(MachineSignal.Editor.controlHeight + MachineSignal.Space.s2)
        .background(MachineSignal.colors.surface)
        .padding(horizontal = MachineSignal.Space.s3),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
) {
    val fonts = LocalMachineSignalFonts.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Text("FIND", role = Type.Eyebrow, ink = Ink.Unknown)
    BasicTextField(
        value = state.findQuery,
        onValueChange = { state.findQuery = it; state.findIndex = 0 },
        singleLine = true,
        modifier = Modifier.weight(1f).focusRequester(focus).testTag("$tag-find-query")
            .onPreviewKeyEvent {
                when {
                    it.type != KeyEventType.KeyDown -> false
                    it.key == Key.Enter || it.key == Key.NumPadEnter -> { state.findNext(forward = !it.isShiftPressed); true }
                    it.key == Key.Escape -> { state.closeFind(); true }
                    else -> false
                }
            },
        textStyle = TextStyle(
            color = MachineSignal.colors.textStrong,
            fontFamily = fonts.mono,
            fontSize = MachineSignal.Type.dataStrong,
        ),
        cursorBrush = SolidColor(MachineSignal.colors.source),
    )
    val matches = state.findMatches
    Text(if (matches.isEmpty()) "no matches" else "${state.findIndex + 1} of ${matches.size}", Modifier.testTag("$tag-find-count"),
        role = Type.Data.code, ink = if (matches.isEmpty()) Ink.Unknown else Ink.Muted)
    CodeChromeAction("Prev", "$tag-find-prev") { state.findNext(forward = false) }
    CodeChromeAction("Next", "$tag-find-next") { state.findNext(forward = true) }
    CodeChromeAction("Close", "$tag-find-close") { state.closeFind() }
}

@Composable
private fun CodeStatusBar(
    state: CodeEditorState,
    intelligence: CodeIntelligence,
    onOpenExternally: (() -> Unit)?,
    tag: String,
) = Row(
    Modifier.fillMaxWidth().height(MachineSignal.Editor.statusHeight)
        .background(MachineSignal.colors.surface)
        .padding(horizontal = MachineSignal.Space.s3)
        .testTag("$tag-status"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s3),
) {
    val errors = state.diagnostics.count { it.severity == CodeSeverity.Error }
    val warnings = state.diagnostics.count { it.severity == CodeSeverity.Warning }
    Text("Ln ${state.caret.line + 1}, Col ${state.caret.column + 1}", Modifier.testTag("$tag-caret"), role = Type.Data.code, ink = Ink.Muted)
    state.selection?.let { Text("${state.selectedText?.length ?: 0} selected", role = Type.Data.code, ink = Ink.Unknown) }
    if (errors > 0) Text("$errors error${if (errors == 1) "" else "s"}", Modifier.testTag("$tag-errors"), role = Type.Data.code, ink = Ink.Danger)
    if (warnings > 0) Text("$warnings warning${if (warnings == 1) "" else "s"}", role = Type.Data.code, ink = Ink.Warn)
    Spacer(Modifier.weight(1f))
    if (state.readOnly) Text("read only", Modifier.testTag("$tag-readonly"), role = Type.Data.code, ink = Ink.Unknown)
    Text(intelligence.status.name.lowercase(), Modifier.testTag("$tag-intelligence"), role = Type.Data.code,
        ink = if (intelligence.status.available) Ink.Ok else Ink.Unknown)
    Text(state.language.label, role = Type.Data.code, ink = Ink.Muted)
    onOpenExternally?.let { CodeChromeAction("Open in IDE", "$tag-open-ide", it) }
}

@Composable
internal fun CodeChromeAction(label: String, tag: String, onClick: () -> Unit) =
    Text(label, Modifier.clickable(onClick = onClick).testTag(tag).padding(horizontal = MachineSignal.Space.s1), role = Type.Data, ink = Ink.Source)

@Composable
private fun CodeTip(message: String, origin: String?, accent: Color, tag: String) = Box(
    Modifier.fillMaxWidth().padding(MachineSignal.Space.s3),
    contentAlignment = Alignment.BottomStart,
) {
    Column(
        Modifier.background(MachineSignal.colors.raised, MachineSignal.shapes.panel)
            .border(1.dp, accent, MachineSignal.shapes.panel)
            .padding(MachineSignal.Space.s2)
            // One node, so the tip is announced as a sentence rather than two fragments.
            .semantics(mergeDescendants = true) {}
            .testTag(tag),
    ) {
        Text(message, role = Type.Data, ink = Ink.Text, lines = 6)
        origin?.let { Text(it, role = Type.Micro.code, ink = Ink.Unknown) }
    }
}

/** Other appearances of the selected word, which is how a scan finds the rest of a symbol. */
@Composable
private fun rememberOccurrences(state: CodeEditorState): List<CodeSpan> {
    val selection = state.selection
    val word = selection?.takeIf { it.singleLine }?.let { state.document.slice(it) }
    return remember(state.document, word) {
        if (word == null || word.length < 2 || !word.all { it.isWordChar() }) emptyList()
        else state.document.matches(word, caseSensitive = true, wholeWord = true)
    }
}

private fun positionOf(offset: Offset, row: Int, rows: CodeRows, metrics: CodeMetrics): CodePosition =
    rows.positionAt(row + floor(offset.y / metrics.lineHeight).toInt(), ((offset.x / metrics.charWidth) + 0.5f).toInt())

private fun completionOffset(
    state: CodeEditorState,
    rows: CodeRows,
    listState: androidx.compose.foundation.lazy.LazyListState,
    metrics: CodeMetrics,
    scrollX: Int,
    gutterWidth: Dp,
    density: androidx.compose.ui.unit.Density,
): IntOffset {
    val index = rows.indexOf(state.caret)
    val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    val y = (row?.offset ?: 0) + metrics.lineHeight
    val x = with(density) { gutterWidth.toPx() } + (state.caret.column - rows[index].start) * metrics.charWidth - scrollX
    return IntOffset(max(0f, x).toInt(), y.toInt())
}

private class ClickTracker {
    private var last: CodePosition? = null
    private var mark: TimeMark? = null
    private var count = 0

    fun register(at: CodePosition): Int {
        val previous = last
        val quick = mark?.elapsedNow()?.let { it < DoubleClickWindow } == true
        count = if (quick && previous != null && previous.line == at.line && abs(previous.column - at.column) <= 1) count + 1 else 1
        last = at
        mark = TimeSource.Monotonic.markNow()
        return count
    }

    companion object {
        private val DoubleClickWindow = 400.milliseconds
    }
}

private const val CaretBlinkMillis = 530L
private const val HoverDelayMillis = 320L
private const val UnmeasuredVisibleColumns = 256

internal fun DrawScope.fillColumns(from: Int, to: Int, metrics: CodeMetrics, color: Color) {
    if (to <= from) return
    drawRect(
        color = color,
        topLeft = Offset(from * metrics.charWidth, 0f),
        size = Size((to - from) * metrics.charWidth, size.height),
    )
}

internal fun DrawScope.squiggle(from: Int, to: Int, metrics: CodeMetrics, color: Color) {
    val baseline = size.height - 1.5f
    val step = metrics.charWidth / 2f
    val end = to * metrics.charWidth
    var x = from * metrics.charWidth
    var up = true
    while (x < end && step > 0f) {
        val next = minOf(x + step, end)
        drawLine(
            color = color,
            start = Offset(x, if (up) baseline else baseline - 2.5f),
            end = Offset(next, if (up) baseline - 2.5f else baseline),
            strokeWidth = 1f,
        )
        x = next
        up = !up
    }
}

private fun codeInk(token: CodeToken, colors: dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors): Color =
    if (colors == dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors.Matrix) when (token) {
        CodeToken.Keyword, CodeToken.Builtin, CodeToken.Annotation -> colors.accent
        CodeToken.Type, CodeToken.Function -> colors.source
        CodeToken.Text, CodeToken.Number -> colors.entities.service
        CodeToken.Comment, CodeToken.Doc -> colors.textMuted
        CodeToken.Operator, CodeToken.Bracket -> colors.entities.container
        CodeToken.Plain -> colors.textStrong
    } else CodePalette.color(token).syntaxInk(colors)

private fun Color.syntaxInk(colors: dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors): Color =
    if (colors.canvas.luminance() > .5f) Color(red * .45f, green * .45f, blue * .45f, alpha) else this
