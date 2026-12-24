package dev.shibasis.reaktor.blueprint.product.trace

import dev.shibasis.reaktor.blueprint.product.PictureCache

internal enum class RepaintReason {
    External,
    Camera,
    Scene,
    Interaction,
    Appearance,
    DeferredPicture,
    DeferredMesh,
    DeferredLabel,
    Retirement,
}

/** UI-thread counters only. Sampling these never subscribes composition or drawing to another frame. */
internal class RenderTrace(private val cache: PictureCache) {
    private val reasons = LongArray(RepaintReason.entries.size)
    var frames = 0L
    var sceneRevision = 0L
    var invalidations = 0L
    var scheduledFrames = 0L
    var versionChanges = 0L
    var idleFrames = 0L
        private set
    var idleVersionChanges = 0L
        private set
    private var previousVersion = 0L
    private var previousInvalidations = 0L
    var pictureDemand = 0L
    var bypassedAdmissions = 0L
    var pictureRecords = 0L
    var faceMeasurements = 0L
    var directDraws = 0L
    var placeholders = 0L
    var meshRecords = 0L
    var actionablePendingWork = false
    var lastReason = RepaintReason.External
        private set
    val residentBytes get() = cache.totalBytes
    val admissions get() = cache.admissions
    val evictions get() = cache.evictions
    val visibleEvictions get() = cache.visibleEvictions
    val evictionRate get() = cache.evictionRate

    /** An idle sample starts and ends with no work, camera motion or new external invalidation. */
    fun finishFrame(displaced: Boolean, pending: Boolean) {
        if (!displaced && !pending && !actionablePendingWork && invalidations == previousInvalidations) {
            idleFrames++
            idleVersionChanges += versionChanges - previousVersion
        }
        previousVersion = versionChanges
        previousInvalidations = invalidations
        actionablePendingWork = pending
    }

    fun count(reason: RepaintReason) = reasons[reason.ordinal]

    fun note(reason: RepaintReason) {
        reasons[reason.ordinal]++
        lastReason = reason
    }
}
