package dev.shibasis.reaktor.code.editor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch

/**
 * A read-only code plane over text a pane already holds: payloads, plans, responses, command
 * output. Reloads when [text] changes, and brings the gutter, find and virtualisation with it, so
 * a caller never needs to truncate a large payload by hand.
 *
 * It scrolls vertically like [CodeEditor], so it needs a bounded height — inside a `LazyColumn`
 * item or an unbounded `Column`, give it an explicit one.
 */
@Composable
fun CodeViewer(
    text: String,
    modifier: Modifier = Modifier,
    language: CodeLanguage = CodeLanguage.sniff(text),
    showGutter: Boolean = true,
    showStatusBar: Boolean = false,
    tag: String = "code-viewer",
    presentation: CodePresentation = CodePresentation.Source,
    scrollState: androidx.compose.foundation.ScrollState? = null,
    epoch: Long = LocalIslandEpoch.current,
) {
    val state = remember(tag, epoch) { CodeEditorState(text, language, "reaktor://view/$tag", readOnly = true) }
    state.presentation = presentation
    remember(state, text, language) { state.update(text, language) }
    if (language === CodeLanguage.Markdown && presentation == CodePresentation.Preview && scrollState != null) {
        MarkdownPreview(state, modifier, tag, scrollState = scrollState)
    } else {
        CodeEditor(state, modifier, showGutter = showGutter, showStatusBar = showStatusBar, tag = tag, epoch = epoch)
    }
}
