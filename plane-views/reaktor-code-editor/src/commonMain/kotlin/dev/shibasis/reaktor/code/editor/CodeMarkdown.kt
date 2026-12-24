package dev.shibasis.reaktor.code.editor

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.shibasis.reaktor.code.editor.markdown.MarkdownBlock
import dev.shibasis.reaktor.code.editor.markdown.MarkdownBlocks
import dev.shibasis.reaktor.code.editor.markdown.MarkdownSpan
import dev.shibasis.reaktor.code.editor.markdown.rememberMarkdownLook
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal

enum class CodePresentation { Source, Preview }

internal class MarkdownProjection {
    private var source: CodeDocument? = null
    private var cached = emptyList<MarkdownSpan>()
    private var dirty = 0

    fun invalidate(line: Int) { dirty = minOf(dirty, line) }

    fun blocks(document: CodeDocument): List<MarkdownSpan> {
        if (source === document) return cached
        val touched = cached.indexOfFirst { it.last >= dirty }.let { if (it < 0) cached.size else it }
        val keep = (touched - 1).coerceAtLeast(0)
        val from = if (keep == 0) 0 else cached[keep].first
        cached = cached.take(keep) + MarkdownBlocks.spans(document.lines, from)
        source = document
        dirty = document.lineCount
        return cached
    }
}

@Composable
internal fun MarkdownPreview(
    state: CodeEditorState,
    modifier: Modifier,
    tag: String,
    scrollable: Boolean = false,
    scrollState: ScrollState? = null,
) {
    val look = rememberMarkdownLook()
    val spans = state.markdown.blocks(state.document)
    val gap = Arrangement.spacedBy(MachineSignal.Space.s3)
    SelectionContainer(modifier.testTag("$tag-preview")) {
        if (scrollable) {
            LazyColumn(verticalArrangement = gap) {
                items(spans, key = { it.first }) { span -> MarkdownBlock(span.node, "$tag-code-${span.first}", look) }
            }
        } else {
            val scrolled = if (scrollState != null) Modifier.verticalScroll(scrollState) else Modifier
            Column(Modifier.fillMaxWidth().then(scrolled), verticalArrangement = gap) {
                spans.forEach { span -> key(span.first) { MarkdownBlock(span.node, "$tag-code-${span.first}", look) } }
            }
        }
    }
}
