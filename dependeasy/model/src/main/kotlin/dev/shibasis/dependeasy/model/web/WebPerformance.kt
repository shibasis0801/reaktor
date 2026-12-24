package dev.shibasis.dependeasy.model.web

import dev.shibasis.dependeasy.model.workspace.SizeBudget
import dev.shibasis.dependeasy.model.workspace.SizeMetric
import kotlinx.serialization.Serializable

@Serializable
data class WebPerformance(
    val directory: String,
    val metrics: List<SizeMetric>,
    val budgets: List<SizeBudget>,
    val adapter: String,
    val measurements: String,
    val report: String,
)
