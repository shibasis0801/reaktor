package dev.shibasis.reaktor.exemplar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.exemplar.model.BoardIntent
import dev.shibasis.reaktor.exemplar.model.TaskBoardState
import dev.shibasis.reaktor.surface.compose.foundation.Column

/**
 * Layer 0 Fractal Orchestrator for the exemplar task board.
 *
 * Reads like a table of contents at one uniform level of abstraction: Cmd+Click any call to
 * descend into Layer 1 ([TaskBoardSections.kt]) and then Layer 2 ([TaskRow.kt]).
 */
@Composable
fun TaskBoardScreen(
    state: TaskBoardState,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TaskBoardHeader(summary = state.summary, onIntent = onIntent)
        state.notice?.let { message ->
            NoticeStrip(message = message, onDismiss = { onIntent(BoardIntent.DismissNotice) })
        }
        FilterBar(selected = state.filter, onSelect = { onIntent(BoardIntent.SelectFilter(it)) })
        TaskBoardContent(state = state, onIntent = onIntent)
        TaskBoardOverlayHost(state = state, onIntent = onIntent)
    }
}
