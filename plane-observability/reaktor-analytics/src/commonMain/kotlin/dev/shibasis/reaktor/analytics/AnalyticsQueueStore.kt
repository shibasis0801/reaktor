package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.db.core.ObjectState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import dev.shibasis.reaktor.graph.core.GraphShape

@Serializable
@SerialName("reaktor.analytics.AnalyticsQueueSnapshot")
data class AnalyticsQueueSnapshot(
    val events: List<AnalyticsEvent> = emptyList(),
    val inFlightIds: List<String> = emptyList(),
    val dropped: Long = 0,
    val failedBatches: Long = 0,
    val persistenceFailures: Long = 0,
    val installation: String = "",
    val graphDefinitions: List<GraphShape> = emptyList(),
)

class AnalyticsQueueStore(
    private val state: ObjectState<AnalyticsQueueSnapshot>,
) {
    suspend fun load(): AnalyticsQueueSnapshot = state.get() ?: AnalyticsQueueSnapshot()

    suspend fun save(snapshot: AnalyticsQueueSnapshot) {
        require(snapshot.events.size <= MaxRetained)
        state.set(snapshot)
    }

    companion object {
        const val DEFAULT_KEY = "analytics_pending_v1"
        internal const val MaxRetained = 500
    }
}
