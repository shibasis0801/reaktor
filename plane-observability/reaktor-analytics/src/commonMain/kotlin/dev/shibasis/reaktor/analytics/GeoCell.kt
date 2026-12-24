package dev.shibasis.reaktor.analytics

import kotlin.math.floor

/**
 * Coarse geo bucket for analytics events. We deliberately avoid shipping
 * raw lat/lon — the bucket is a fixed-size lat/lon grid (default 0.5°,
 * roughly a 50 km square at the equator) which is enough signal for
 * city-level recommendation grouping without tracking individuals.
 *
 * If you need a finer cell later, swap in an H3 implementation; the
 * `geo_cell` event field already accepts arbitrary string IDs.
 */
fun geoCell(latitude: Double?, longitude: Double?, gridDegrees: Double = 0.5): String? {
    if (latitude == null || longitude == null) return null
    if (latitude.isNaN() || longitude.isNaN()) return null
    val latBucket = floor(latitude / gridDegrees).toInt()
    val lonBucket = floor(longitude / gridDegrees).toInt()
    return "g0.5:$latBucket:$lonBucket"
}
