package dev.shibasis.reaktor.blueprint.product

/**
 * A frame reserves every visible resident before its first miss. A rejected picture costs no bytes and
 * creates no future work. The caller can draw its vector commands directly for as long as demand is unchanged.
 */
internal class PictureCache(val maxBytes: Long = DEFAULT_MAX_BYTES) {
    init {
        require(maxBytes > 0L) { "Picture cache maxBytes must be positive" }
    }

    private data class Entry(val bytes: Long, var lastFrame: Long)

    private val entries = LinkedHashMap<Int, Entry>(64)
    private var activeFrame = Long.MIN_VALUE
    private var protectedBytes = 0L

    var totalBytes = 0L
        private set
    var admissions = 0L
        private set
    var evictions = 0L
        private set
    var visibleEvictions = 0L
        private set
    var rejections = 0L
        private set
    val size: Int get() = entries.size
    val evictionRate: Double get() = evictions.toDouble() / admissions.coerceAtLeast(1L)

    private fun begin(frame: Long) {
        if (frame == activeFrame) return
        activeFrame = frame
        protectedBytes = 0L
    }

    fun touch(key: Int, frame: Long) {
        begin(frame)
        val existing = entries[key] ?: return
        if (existing.lastFrame == frame) return
        entries.remove(key)
        protectedBytes += existing.bytes
        existing.lastFrame = frame
        entries[key] = existing
    }

    fun canAdmit(key: Int, bytes: Long, frame: Long): Boolean {
        begin(frame)
        val replaced = entries[key]?.takeIf { it.lastFrame == frame }?.bytes ?: 0L
        return bytes in 0L..(maxBytes - protectedBytes + replaced)
    }

    fun put(key: Int, bytes: Long, frame: Long, onEvict: (Int) -> Unit): Boolean {
        if (!canAdmit(key, bytes, frame)) {
            rejections++
            return false
        }
        remove(key)
        while (totalBytes > maxBytes - bytes) {
            // Touching moves all protected entries to the tail, so the head is always a safe victim.
            val victim = entries.entries.first()
            if (victim.value.lastFrame == frame) visibleEvictions++
            val victimKey = victim.key
            remove(victimKey)
            evictions++
            onEvict(victimKey)
        }
        entries[key] = Entry(bytes, frame)
        totalBytes += bytes
        protectedBytes += bytes
        admissions++
        return true
    }

    fun remove(key: Int) {
        val removed = entries.remove(key) ?: return
        totalBytes -= removed.bytes
        if (removed.lastFrame == activeFrame) protectedBytes -= removed.bytes
    }

    fun clear() {
        entries.clear()
        totalBytes = 0L
        protectedBytes = 0L
    }

    fun remap(previousCards: IntArray) {
        if (entries.isEmpty()) return
        val destinations = HashMap<Int, Int>(previousCards.size)
        previousCards.forEachIndexed { next, old -> if (old >= 0) destinations[old] = next }
        val kept = LinkedHashMap<Int, Entry>(entries.size)
        for ((key, entry) in entries) {
            val next = destinations[key / 2] ?: continue
            kept[next * 2 + key % 2] = entry
        }
        clear()
        entries.putAll(kept)
        totalBytes = kept.values.sumOf { it.bytes }
        protectedBytes = kept.values.sumOf { if (it.lastFrame == activeFrame) it.bytes else 0L }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024L * 1024L
    }
}
