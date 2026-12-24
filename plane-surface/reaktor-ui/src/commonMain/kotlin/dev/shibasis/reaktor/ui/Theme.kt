package dev.shibasis.reaktor.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonElevation
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature

@Suppress("ABSTRACT_COMPOSABLE_DEFAULT_PARAMETER_VALUE")
open class Theme {
    open val colors: ColorScheme @Composable get() = MaterialTheme.colorScheme
    open val text: Typography @Composable get() = MaterialTheme.typography
    open val shapes: Shapes @Composable get() = MaterialTheme.shapes
    open val sizes: Sizes get() = Sizes()

    /**
     * Wraps the whole application, inside the Material theme. Override to provide app-specific
     * `CompositionLocal`s — a design system's own colour tokens, for instance — so every screen
     * can read them without threading anything through the graph. Defaults to no wrapping.
     */
    @Composable
    open fun Wrap(content: @Composable () -> Unit) = content()

    @Composable
    open fun ButtonPrimary(
        modifier: Modifier = Modifier,
        onClick: () -> Unit = {},
        enabled: Boolean = true,
        shape: Shape = ButtonDefaults.shape,
        colors: ButtonColors = ButtonDefaults.buttonColors(),
        elevation: ButtonElevation? = ButtonDefaults.buttonElevation(),
        contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
        content: @Composable RowScope.() -> Unit = {},
    ) {
        Button(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            shape = shape,
            colors = colors,
            elevation = elevation,
            contentPadding = contentPadding,
            content = content,
        )
    }

    @Composable
    open fun TextView(
        modifier: Modifier = Modifier,
        text: String = "",
        style: TextStyle = this.text.bodyMedium,
    ) {
        Text(text, style = style, modifier = modifier)
    }
}

var Feature.Theme by CreateSlot<Theme>()

@Composable
inline fun themed(block: Theme.() -> Unit) {
    block(Feature.Theme ?: Theme())
}

data class Sizes(
    val extraSmall: Dp = 4.dp,
    val small: Dp = 8.dp,
    val medium: Dp = 16.dp,
    val large: Dp = 24.dp,
    val extraLarge: Dp = 32.dp,
)

val Color.Companion.Teal: Color
    get() = Color(0, 128, 128)

val Color.Companion.BlackText: Color
    get() = Color(0xFF282c3f)
