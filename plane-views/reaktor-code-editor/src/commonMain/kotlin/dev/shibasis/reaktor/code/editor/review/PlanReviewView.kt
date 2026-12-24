package dev.shibasis.reaktor.code.editor.review

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.code.editor.CodeChromeAction
import dev.shibasis.reaktor.code.editor.CodeEditor
import dev.shibasis.reaktor.code.editor.CodeEditorState
import dev.shibasis.reaktor.code.editor.CodeLanguage
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.colors

internal val LocalEvidenceGutter = compositionLocalOf<EvidenceGutter?> { null }

/** Shows the proposal's source and the replacement for the selected hunk. */
@Composable
fun PlanReviewView(
    review: PlanReview,
    modifier: Modifier = Modifier,
    language: CodeLanguage = CodeLanguage.forPath(review.proposal.path),
    tag: String = "plan-review",
) {
    val state = remember(review.proposal, language) {
        CodeEditorState(review.source, language, review.proposal.path, readOnly = true)
    }
    var selected by remember(review.proposal) { mutableIntStateOf(0) }
    val index = selected.coerceAtMost(review.hunks.lastIndex)
    val hunk = review.hunks[index]
    LaunchedEffect(state, hunk.span) {
        state.moveTo(hunk.span.start)
        state.moveTo(hunk.span.end, extend = true)
    }
    Column(modifier) {
        HunkPanel(hunk, review.verdicts[index], index, review.hunks.size, tag) { selected = it }
        CompositionLocalProvider(LocalEvidenceGutter provides review.gutter) {
            CodeEditor(state, Modifier.fillMaxWidth().weight(1f), showStatusBar = false, tag = tag)
        }
    }
}

@Composable
private fun HunkPanel(
    hunk: PlanHunk,
    verdict: HunkVerdict,
    index: Int,
    count: Int,
    tag: String,
    select: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(MachineSignal.Space.s2)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Hunk ${index + 1} of $count", role = Type.Meta)
            Spacer(Modifier.width(MachineSignal.Space.s2))
            Text(verdict.label, role = Type.Meta, ink = if (verdict.semantic) Ink.Ok else Ink.Warn)
            Spacer(Modifier.weight(1f))
            if (index > 0) CodeChromeAction("Previous hunk", "$tag-previous") { select(index - 1) }
            if (index < count - 1) CodeChromeAction("Next hunk", "$tag-next") { select(index + 1) }
        }
        key(hunk) { ReplacementPreview(hunk.replacement) }
    }
}

@Composable
private fun ReplacementPreview(text: String) {
    if (text.isEmpty()) {
        Text("Proposed deletion", role = Type.Data, ink = Ink.Muted)
    } else {
        Text("Proposed replacement", role = Type.Data, ink = Ink.Muted)
        Text(
            text,
            Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState()),
            role = Type.Data.code,
        )
    }
}

@Composable
internal fun EvidenceGutterMark(verdict: HunkVerdict, modifier: Modifier) {
    val warning = !verdict.semantic
    val colors = MachineSignal.colors
    Box(
        modifier.padding(start = 2.dp).width(3.dp).height(if (warning) 12.dp else 6.dp)
            .background(if (warning) colors.warn else colors.ok)
            .semantics { contentDescription = verdict.label },
    )
}

private val HunkVerdict.label: String
    get() = when (this) {
        HunkVerdict.ParsedWarning -> "Parsed evidence only"
        HunkVerdict.UnboundWarning -> "Evidence not sealed into this proposal"
        HunkVerdict.Verified.Resolved -> "Resolved evidence verified"
        HunkVerdict.Verified.Compiled -> "Compiled evidence verified"
    }
