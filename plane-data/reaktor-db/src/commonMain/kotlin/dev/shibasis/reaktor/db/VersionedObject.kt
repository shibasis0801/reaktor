package dev.shibasis.reaktor.db

/** Versions belong to the store and change on every replacement, including equal payloads. */
data class VersionedObject<T : Any>(val stored: StoredObject<T>, val version: Long) {
    val value: T get() = stored.value
}

/** A conditional encoded write; null expects an absent key. */
data class VersionedWrite(
    val storeName: String,
    val key: String,
    val payload: String,
    val expectedVersion: Long?,
)

/** All conditions are checked and all writes committed in one database transaction. */
data class WriteBatch(val writes: List<VersionedWrite>) {
    init {
        require(writes.map { ObjectAddress(it.storeName, it.key) }.distinct().size == writes.size)
        require(writes.all { it.expectedVersion == null || it.expectedVersion >= 0 })
    }
}
