package dev.shibasis.reaktor.code.editor

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class MarkdownRenderTest {
    @Test fun previewDrawsTheParsedDocumentWithoutItsMarkup() = runComposeUiTest {
        val source = "## Ship it {#ship}\n\nTotal \\$6.13 for **origin-*.example.com**\n\n" +
            "- [x] [Rail.kt](file:///work/Rail.kt#L53)\n\n| A | B |\n| --- | --- |\n| `x*` | y |"
        setContent { SignalMarkdown(source, Modifier.size(600.dp, 400.dp), tag = "fixture") }
        onNodeWithTag("fixture-preview").assertExists()
        onNodeWithText("Ship it").assertExists()
        onNodeWithText("Total $6.13 for origin-*.example.com").assertExists()
        onNodeWithText("Rail.kt").assertExists()
        onNodeWithText("☑").assertExists()
        onNodeWithText("x*").assertExists()
    }
}
