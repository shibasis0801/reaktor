package dev.shibasis.reaktor.cloud.api

import kotlinx.serialization.Serializable

/** One recorded revision of a resource: its number and the object that records it. */
@Serializable
data class Revision(val number: Long, val source: String, val uid: String? = null)

/** Restores one resource from [from] to [to]. [write] is the exact request, digest-bound like any other write. */
@Serializable
data class RollbackPlan(val write: WritePlan, val from: Revision, val to: Revision)
