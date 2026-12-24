package dev.shibasis.reaktor.code.editor

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import dev.shibasis.reaktor.surface.Chord
import dev.shibasis.reaktor.surface.Command
import dev.shibasis.reaktor.surface.CommandId
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.KeyName
import dev.shibasis.reaktor.surface.compose.Island
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.findReaktorElementId
import dev.shibasis.reaktor.surface.compose.reaktorElement

@Composable
fun CodeView(
    text: String,
    modifier: Modifier = Modifier,
    language: CodeLanguage = CodeLanguage.sniff(text),
    tag: String = "code-view",
    epoch: Long = LocalIslandEpoch.current,
) {
    val state = remember(tag, epoch) { CodeEditorState("", language, "reaktor://view/$tag", readOnly = true) }
    LaunchedEffect(state, text, language) { state.load(text, language) }
    val clipboard = LocalClipboardManager.current
    val islandModifier = (if (modifier.findReaktorElementId() == null) {
        modifier.reaktorElement("code-view:$tag")
    } else {
        modifier
    }).semantics { contentDescription = "${language.label} code view" }
    Island(
        CodeViewCommands,
        { id ->
            when (id) {
                CopyCode -> clipboard.setText(AnnotatedString(state.selectedText ?: state.text))
                FindInCode -> state.openFind(state.selectedText)
            }
        },
        islandModifier,
        epoch = epoch,
    ) {
        CodeEditor(state, Modifier.fillMaxSize(), showStatusBar = false, tag = tag, epoch = epoch)
    }
}

private val CopyCode = CommandId("copy")

private val FindInCode = CommandId("find")

private val CodeViewCommands = CommandSet(
    listOf(
        Command(CopyCode, "Copy", Chord.Of(KeyName.C, primary = true)),
        Command(FindInCode, "Find", Chord.Of(KeyName.F, primary = true)),
    ),
)
