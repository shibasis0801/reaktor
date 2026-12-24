package dev.shibasis.reaktor.tooling.gate

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * The rgate library the policy kernel may load. Only an explicitly configured absolute path is considered,
 * never `java.library.path`, which can include the working directory. The path is canonicalized and loaded
 * only when the file and every directory above it belong to this user or root and no one else can write
 * them, so another account cannot plant or swap the policy arithmetic. A sticky directory such as `/tmp`
 * still protects entries it does not own.
 */
internal object NativeGateLibrary {
    const val PROPERTY = "reaktor.gate.library"
    const val ENVIRONMENT = "REAKTOR_GATE_NATIVE_LIB"

    private const val MIN_FFM_FEATURE = 22
    private const val GROUP_OR_OTHER_WRITE = 0b000_010_010
    private const val STICKY = 0b001_000_000_000
    private val shared = setOf(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)

    fun kernel(
        property: String? = System.getProperty(PROPERTY),
        environment: String? = System.getenv(ENVIRONMENT),
    ): Result<GateKernel> = runCatching {
        check(Runtime.version().feature() >= MIN_FFM_FEATURE) { "rgate needs Java $MIN_FFM_FEATURE or later" }
        val library = checkNotNull(configured(property, environment)) {
            "no library is configured; set the $PROPERTY property or $ENVIRONMENT to its absolute path"
        }
        CppKernel.load(library)
    }.onFailure { failure -> if (failure is VirtualMachineError) throw failure }

    /** The configured library, or null when nothing is configured. A configured but untrusted path throws. */
    fun configured(property: String?, environment: String?): Path? {
        val raw = property?.takeIf(String::isNotBlank) ?: environment?.takeIf(String::isNotBlank) ?: return null
        return trusted(Path.of(raw))
    }

    fun trusted(path: Path): Path {
        require(path.isAbsolute) { "the rgate library path must be absolute: $path" }
        val canonical = path.toRealPath()
        require(Files.isRegularFile(canonical, LinkOption.NOFOLLOW_LINKS)) { "$canonical is not a regular file" }
        require(guarded(canonical, directory = false)) { "$canonical can be changed by another account" }
        generateSequence(canonical.parent) { it.parent }.forEach { directory ->
            require(guarded(directory, directory = true)) { "$directory lets another account replace $canonical" }
        }
        return canonical
    }

    private fun guarded(path: Path, directory: Boolean): Boolean {
        val owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name
        if (owner != System.getProperty("user.name") && owner != "root") return false
        val mode = mode(path)
            ?: return Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).none(shared::contains)
        return mode and GROUP_OR_OTHER_WRITE == 0 || (directory && mode and STICKY != 0)
    }

    private fun mode(path: Path): Int? = try {
        Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}
