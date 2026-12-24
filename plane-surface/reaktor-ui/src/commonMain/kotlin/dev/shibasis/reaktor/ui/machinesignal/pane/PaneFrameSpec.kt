@file:OptIn(kotlin.time.ExperimentalTime::class)

package dev.shibasis.reaktor.ui.machinesignal.pane

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.shibasis.reaktor.core.truth.TruthClass
import dev.shibasis.reaktor.surface.PanePlan
import dev.shibasis.reaktor.surface.PanePreferences
import dev.shibasis.reaktor.surface.PaneSpec
import dev.shibasis.reaktor.surface.Region
import dev.shibasis.reaktor.surface.RegionEdge
import dev.shibasis.reaktor.surface.ViewState
import dev.shibasis.reaktor.surface.compose.mobile.TruthChip
import dev.shibasis.reaktor.surface.compose.mobile.TruthTone
import dev.shibasis.reaktor.surface.plan
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

enum class PaneReadPolicy {
    OnOpen,
    Manual,
    Live,
}

@Stable
class PaneReadState(
    val policy: PaneReadPolicy = PaneReadPolicy.OnOpen,
    val staleAfter: Duration = 30.seconds,
) {
    var scope by mutableStateOf<String?>(null)
        private set
    var readAt by mutableStateOf<Instant?>(null)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun changeScope(value: String): Boolean {
        if (scope == value) return false
        scope = value
        readAt = null
        error = null
        refreshing = false
        return true
    }

    fun shouldRead(now: Instant): Boolean =
        !refreshing && policy == PaneReadPolicy.OnOpen && (readAt == null || isStale(now))

    fun isStale(now: Instant): Boolean {
        val last = readAt ?: return false
        return (now - last) >= staleAfter
    }

    fun begin(value: String): Boolean {
        if (scope == value && refreshing) return false
        scope = value
        refreshing = true
        error = null
        return true
    }

    fun finish(value: String, at: Instant, failure: String? = null) {
        if (scope != value) return
        refreshing = false
        if (failure == null) {
            readAt = at
            error = null
        } else {
            error = failure
        }
    }

    fun viewState(now: Instant, hasData: Boolean): ViewState? = when {
        error != null -> ViewState.Failed
        refreshing && !hasData -> ViewState.Loading
        !hasData -> ViewState.Empty
        isStale(now) -> ViewState.Stale
        else -> null
    }
}

@Immutable
data class PaneRefresh(
    val onRefresh: () -> Unit,
    val label: String = "Refresh",
    val busy: Boolean = false,
)

@Immutable
data class PaneMetrics(
    val inspectorWidth: Float = 360f,
    val inspectorMinWidth: Float = 280f,
    val inspectorMaxWidth: Float = 440f,
    val mainMinWidth: Float = 320f,
    val mainMinHeight: Float = 240f,
    val endOverlayBelow: Float = 960f,
)

object PaneRegions {
    const val InspectorId = "inspector"

    fun inspector(metrics: PaneMetrics = PaneMetrics()): Region = Region(
        id = InspectorId,
        edge = RegionEdge.End,
        preferred = metrics.inspectorWidth,
        min = metrics.inspectorMinWidth,
        max = metrics.inspectorMaxWidth,
        collapse = 1,
        label = "Inspector",
        collapsible = true,
    )

    fun spec(metrics: PaneMetrics = PaneMetrics()): PaneSpec = PaneSpec(
        regions = listOf(inspector(metrics)),
        mainMinWidth = metrics.mainMinWidth,
        mainMinHeight = metrics.mainMinHeight,
        endOverlayBelow = metrics.endOverlayBelow,
    )

    fun planFor(
        width: Float,
        height: Float,
        metrics: PaneMetrics = PaneMetrics(),
        textScale: Float = 1f,
        preferences: PanePreferences = PanePreferences(),
    ): PanePlan = spec(metrics).plan(width, height, textScale, preferences)
}

@Immutable
data class PaneFrameSpec(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val truth: TruthClass = TruthClass.Live,
    val hasData: Boolean = true,
    val readState: PaneReadState? = null,
    val metrics: PaneMetrics = PaneMetrics(),
    val emptyTitle: String = "Nothing here yet",
    val emptyDetail: String = "",
)

data class PaneSlots(
    val headerActions: (@Composable RowScope.() -> Unit)? = null,
    val banner: (@Composable () -> Unit)? = null,
    val refresh: PaneRefresh? = null,
    val footer: (@Composable () -> Unit)? = null,
)

enum class InspectorLayout {
    Docked,
    Overlay,
    Hidden,
}

@Immutable
data class InspectorState(
    val open: Boolean = false,
    val title: String = "Inspector",
    val subtitle: String? = null,
    val onClose: () -> Unit = {},
)

data class InspectorContent(
    val headerTrailing: (@Composable RowScope.() -> Unit)? = null,
    val body: @Composable ColumnScope.() -> Unit,
)

fun TruthClass.toTruthTone(): TruthTone = when (this) {
    TruthClass.Live -> TruthTone.Live
    TruthClass.Source -> TruthTone.Source
    TruthClass.Inferred -> TruthTone.Inferred
    TruthClass.Imported -> TruthTone.Imported
    TruthClass.Partial -> TruthTone.Partial
    TruthClass.Stale -> TruthTone.Stale
    TruthClass.Failed -> TruthTone.Failed
    TruthClass.Fixture -> TruthTone.Fixture
    TruthClass.Unknown -> TruthTone.Unknown
}

@Composable
fun TruthChip(
    truth: TruthClass,
    modifier: Modifier = Modifier,
    label: String = truth.name,
) = TruthChip(tone = truth.toTruthTone(), modifier = modifier, label = label)
