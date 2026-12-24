package dev.shibasis.reaktor.conductor.workspace.plan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanDependencyReview")
data class PlanDependencyReview(val item: String, val dependency: String, val reason: String, val replacement: String? = null)
