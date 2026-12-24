package dev.shibasis.reaktor.code

import java.nio.file.Path

/**
 * Canonical on-disk layout under `~/.reaktor/index/<workspaceId>/` for out-of-process index layers,
 * ABI summaries, active editor overlays, and sidecar coordination lockfiles.
 */
class IndexStorageLayout(
    val workspaceId: String,
    baseDir: Path = defaultBaseDir(),
) {
    val rootDir: Path
    val manifestFile: Path
    val layersDir: Path
    val abiDir: Path
    val overlaysDir: Path
    val sidecarLockFile: Path

    init {
        require(SAFE_SEGMENT.matches(workspaceId)) {
            "workspaceId must match [A-Za-z0-9._-]{1,128} without path separators: '$workspaceId'"
        }
        val canonicalBase = baseDir.toAbsolutePath().normalize()
        rootDir = canonicalBase.resolve(workspaceId).normalize()
        require(rootDir.startsWith(canonicalBase) && rootDir != canonicalBase) {
            "workspaceId escapes index storage root"
        }
        manifestFile = rootDir.resolve("manifest.json")
        layersDir = rootDir.resolve("layers")
        abiDir = rootDir.resolve("abi")
        overlaysDir = rootDir.resolve("overlays")
        sidecarLockFile = rootDir.resolve("sidecar.lock")
    }

    fun layerFile(key: LayerKey): Path = layersDir.resolve("${key.hex}.rstruct")

    fun abiFile(moduleId: String): Path {
        require(SAFE_SEGMENT.matches(moduleId)) { "Unsafe moduleId segment: '$moduleId'" }
        return abiDir.resolve("$moduleId.abi")
    }

    fun overlayFile(revision: String): Path {
        require(SAFE_SEGMENT.matches(revision)) { "Unsafe overlay revision segment: '$revision'" }
        return overlaysDir.resolve("$revision.rstruct")
    }

    companion object {
        private val SAFE_SEGMENT = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

        fun defaultBaseDir(): Path = Path.of(System.getProperty("user.home"), ".reaktor", "index")

        fun workspaceIdFor(workspaceRoot: Path): String =
            sha256Hex(workspaceRoot.toAbsolutePath().normalize().toString().encodeToByteArray()).take(32)
    }
}
