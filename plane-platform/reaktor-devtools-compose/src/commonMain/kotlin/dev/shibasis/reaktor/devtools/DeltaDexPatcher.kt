package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.surface.compose.prototype.LiveReloadKeyRegistry

/** Request to apply a single-file delta DEX hot-patch in dev builds on Android ART. */
data class DeltaDexPatchRequest(
    val patchId: String,
    val dexBytes: ByteArray,
    val classNames: List<String> = emptyList(),
    val entryClass: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeltaDexPatchRequest) return false
        return patchId == other.patchId &&
            dexBytes.contentEquals(other.dexBytes) &&
            classNames == other.classNames &&
            entryClass == other.entryClass
    }

    override fun hashCode(): Int {
        var result = patchId.hashCode()
        result = 31 * result + dexBytes.contentHashCode()
        result = 31 * result + classNames.hashCode()
        result = 31 * result + (entryClass?.hashCode() ?: 0)
        return result
    }
}

/** Result of applying a delta DEX patch via [DeltaDexPatcher]. */
data class DeltaDexPatchResult(
    val accepted: Boolean,
    val revision: Long,
    val loadedClasses: Int,
    val invalidatedSymbols: Int,
    val detail: String,
)

/** Platform hook installed on Android debug builds to load in-memory delta DEX patches. */
fun interface DeltaDexPatcher {
    fun apply(request: DeltaDexPatchRequest): DeltaDexPatchResult
}

/**
 * Coordinates single-file delta DEX hot-patching (`studio.dex`) across platform runtimes.
 *
 * On Android (API 26+), `AndroidDeltaDexPatcher` registers itself automatically from
 * `rememberPlatformInspector()` using `InMemoryDexClassLoader`. On non-Android targets
 * where JVMTI or Live Blueprint handles reloads, `apply` cleanly reports unsupported.
 */
object DeltaDexRegistry {
    const val MAX_DEX_BYTES: Int = 2 * 1024 * 1024
    private val DEX_MAGIC = byteArrayOf(0x64, 0x65, 0x78, 0x0A) // "dex\n"

    private var patcher: DeltaDexPatcher? = null
    private var revision: Long = 0L
    private var lastPatchId: String? = null

    fun register(handler: DeltaDexPatcher?) {
        patcher = handler
    }

    fun currentRevision(): Long = revision

    fun lastPatchId(): String? = lastPatchId

    fun hasValidDexHeader(bytes: ByteArray): Boolean =
        bytes.size >= 112 &&
            bytes[0] == DEX_MAGIC[0] &&
            bytes[1] == DEX_MAGIC[1] &&
            bytes[2] == DEX_MAGIC[2] &&
            bytes[3] == DEX_MAGIC[3]

    fun apply(request: DeltaDexPatchRequest): DeltaDexPatchResult {
        if (request.dexBytes.isEmpty() || request.dexBytes.size > MAX_DEX_BYTES) {
            return DeltaDexPatchResult(
                accepted = false,
                revision = revision,
                loadedClasses = 0,
                invalidatedSymbols = 0,
                detail = "Delta DEX size ${request.dexBytes.size} outside 1..$MAX_DEX_BYTES byte budget",
            )
        }
        if (!hasValidDexHeader(request.dexBytes)) {
            return DeltaDexPatchResult(
                accepted = false,
                revision = revision,
                loadedClasses = 0,
                invalidatedSymbols = 0,
                detail = "Invalid DEX header (expected dex\\n magic)",
            )
        }
        val active = patcher ?: return DeltaDexPatchResult(
            accepted = false,
            revision = revision,
            loadedClasses = 0,
            invalidatedSymbols = 0,
            detail = "Delta DEX patcher is only registered on Android ART debug runtimes",
        )
        val result = active.apply(request)
        if (result.accepted) {
            revision = result.revision.coerceAtLeast(revision + 1L)
            lastPatchId = request.patchId
            if (request.classNames.isNotEmpty()) {
                LiveReloadKeyRegistry.invalidateClasses(request.classNames.toSet())
            }
        }
        return result
    }

    fun clear() {
        revision = 0L
        lastPatchId = null
    }
}
