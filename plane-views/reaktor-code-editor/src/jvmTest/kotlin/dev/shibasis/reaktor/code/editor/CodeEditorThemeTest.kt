package dev.shibasis.reaktor.code.editor

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSnapshot
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CodeEditorThemeTest {
    @Test
    fun openCodeDocumentRemainsReadableWhenTheThemeChanges() = runComposeUiTest {
        val mode = mutableStateOf(MachineSignalMode.Light)
        setContent {
            MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = mode.value) {
                CodeEditor(
                    rememberCodeEditorState("unchanged document"),
                    Modifier.size(480.dp, 160.dp),
                    showGutter = false,
                    showStatusBar = false,
                )
            }
        }
        for (next in MachineSignalMode.entries + MachineSignalMode.Light) {
            runOnIdle { mode.value = next }
            waitForIdle()
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText("unchanged document", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val theme = MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = next)
            assertEquals(theme.colors.textStrong, layouts.single().layoutInput.style.color)
        }
    }
}
