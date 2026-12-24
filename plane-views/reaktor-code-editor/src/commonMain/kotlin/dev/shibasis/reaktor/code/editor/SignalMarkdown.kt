package dev.shibasis.reaktor.code.editor

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
fun SignalMarkdown(text: String, modifier: Modifier = Modifier, tag: String = "agent-markdown") =
    CodeViewer(text, modifier, language = CodeLanguage.Markdown, showGutter = false,
        presentation = CodePresentation.Preview, tag = tag)
