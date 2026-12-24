package dev.shibasis.reaktor.analytics

import kotlinx.serialization.serializer
import kotlin.test.Test
import kotlin.test.assertEquals

class SerialNamesTest {
    private val canonicalSerialNames = listOf(
        serializer<AnalyticsEvent>() to "reaktor.analytics.AnalyticsEvent",
        serializer<AnonymousEventIdentity>() to "reaktor.analytics.AnonymousEventIdentity",
        serializer<AnonymousInstallIdentity>() to "reaktor.analytics.AnonymousInstallIdentity",
        serializer<AnalyticsQueueSnapshot>() to "reaktor.analytics.AnalyticsQueueSnapshot",
        serializer<EventBatch>() to "reaktor.analytics.EventBatch",
        serializer<AnonymousAnalyticsEvent>() to "reaktor.analytics.AnonymousAnalyticsEvent",
        serializer<AnonymousAnalyticsBatch>() to "reaktor.analytics.AnonymousAnalyticsBatch",
        serializer<AnonymousAnalyticsLink>() to "reaktor.analytics.AnonymousAnalyticsLink",
        serializer<EventsAccepted>() to "reaktor.analytics.EventsAccepted",
        serializer<StoredSession>() to "reaktor.analytics.StoredSession",
        serializer<TelemetryOverheadSample>() to "reaktor.analytics.TelemetryOverheadSample",
        serializer<TelemetryOverheadReport>() to "reaktor.analytics.TelemetryOverheadReport",
    )

    @Test
    fun serializableClassesUseNeutralCanonicalReaktorWireNames() {
        assertEquals(
            canonicalSerialNames.map { it.second },
            canonicalSerialNames.map { it.first.descriptor.serialName },
        )
    }
}
