package dev.shibasis.reaktor.media.gallery

internal data class VideoEncoding(val width: Int, val height: Int, val bitrate: Int, val frameRate: Int) {
    val longestEdge: Int get() = maxOf(width, height)
}

internal fun videoEncoding(
    width: Int,
    height: Int,
    durationUs: Long,
    frameRate: Int?,
    maximumBytes: Long,
    audioBitrate: Int,
): VideoEncoding? {
    if (width < 2 || height < 2 || durationUs !in 1L..600_000_000L || maximumBytes <= 0L) return null
    val availableBitrate = maximumBytes * 8_000_000.0 * 0.92 / durationUs - audioBitrate
    val bitrate = availableBitrate.toInt().coerceAtMost(3_000_000)
    if (bitrate < 160_000) return null

    val maximumEdge = when {
        bitrate >= 1_400_000 -> 1280
        bitrate >= 600_000 -> 960
        else -> 640
    }
    val edge = maxOf(width, height)
    fun dimension(value: Int): Int = ((value.toLong() * minOf(edge, maximumEdge) / edge).toInt() and -2).coerceAtLeast(2)
    return VideoEncoding(dimension(width), dimension(height), bitrate, (frameRate ?: 30).coerceIn(1, 30))
}
