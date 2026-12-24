package dev.shibasis.reaktor.code.editor.island

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.code.CodeIntelligence
import dev.shibasis.reaktor.code.CodeIntelligenceStatus
import dev.shibasis.reaktor.code.CodeSource
import dev.shibasis.reaktor.code.editor.CodeEditor
import dev.shibasis.reaktor.code.editor.CodeEditorState
import dev.shibasis.reaktor.code.editor.CodeLanguage
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CodeEditorIslandTest {
    @Test
    fun codeEditorExposesIslandIdentityAndObeysEscapeThenTabHatch() = runComposeUiTest {
        val state = CodeEditorState("val answer = 42", CodeLanguage.Kotlin)
        setContent {
            Column {
                CodeEditor(state, Modifier.size(640.dp, 220.dp).testTag("editor-island"), tag = "main")
                Box(Modifier.size(20.dp).testTag("after").focusable())
            }
        }
        val islandNode = onNodeWithTag("editor-island").fetchSemanticsNode()
        assertEquals("code-editor:main", islandNode.config.getOrNull(ReaktorElementIdKey))
        assertEquals(listOf("Kotlin code editor"), islandNode.config.getOrNull(SemanticsProperties.ContentDescription))

        onNodeWithTag("main-surface").requestFocus()
        onNodeWithTag("main-surface").assertIsFocused()
        onRoot().performKeyInput { pressKey(Key.Tab) }
        onNodeWithTag("main-surface").assertIsFocused()

        onRoot().performKeyInput { pressKey(Key.Escape) }
        onRoot().performKeyInput { pressKey(Key.Tab) }
        onNodeWithTag("after").assertIsFocused()
    }

    @Test
    fun intelligenceDocumentLeaseClosesAndReopensAcrossEpochChangesAndDisposal() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val server = object : CodeIntelligence {
            override val status = CodeIntelligenceStatus("Probe LSP", available = true, detail = "island lease test")
            override suspend fun opened(source: CodeSource) { opened += source.uri }
            override suspend fun closed(uri: String) { closed += uri }
        }
        val state = CodeEditorState("fun run() = Unit", CodeLanguage.Kotlin, uri = "file:///tmp/Island.kt")
        var epoch by mutableLongStateOf(1L)
        var mounted by mutableStateOf(true)

        setContent {
            if (mounted) {
                CodeEditor(state, Modifier.size(640.dp, 220.dp), intelligence = server, epoch = epoch)
            }
        }
        waitUntil { opened.size == 1 }
        assertEquals(listOf("file:///tmp/Island.kt"), opened)
        assertEquals(emptyList(), closed)

        epoch = 2L
        waitUntil { opened.size == 2 && closed.size == 1 }
        assertEquals(listOf("file:///tmp/Island.kt"), closed)

        mounted = false
        waitUntil { closed.size == 2 }
        assertEquals(2, opened.size)
        assertEquals(2, closed.size)
    }
}
