package dev.shibasis.reaktor.ffi.tier1

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** The signature covers the exact file bytes. Only the private copy is ever handed to the loader. */
internal class SignedLibrary private constructor(val path: Path) : AutoCloseable {
    override fun close() {
        Files.deleteIfExists(path)
        Files.deleteIfExists(path.parent)
    }

    companion object {
        private const val MAX_LIBRARY_BYTES = 128L * 1024 * 1024

        fun configured(source: Path): SignedLibrary {
            val encoded = checkNotNull(System.getProperty("reaktor.ffi.ed25519")) {
                "A trusted Ed25519 X.509 public key is required for native RFFI"
            }
            val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded)))
            val signature = Files.newInputStream(source.resolveSibling("${source.fileName}.sig")).use { it.readNBytes(65) }
            return verify(source, key, signature)
        }

        fun verify(source: Path, trustedKey: PublicKey, signature: ByteArray): SignedLibrary {
            require(signature.size == 64 && Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
            val verifier = Signature.getInstance("Ed25519").apply { initVerify(trustedKey) }
            val directory = Files.createTempDirectory("rffi-")
            val library = SignedLibrary(directory.resolve(source.fileName))
            try {
                Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use { input ->
                    Files.newOutputStream(library.path, StandardOpenOption.CREATE_NEW).use { output ->
                        val chunk = ByteArray(64 * 1024)
                        var length = 0L
                        while (true) {
                            val n = input.read(chunk)
                            if (n < 0) break
                            length += n
                            require(length <= MAX_LIBRARY_BYTES)
                            verifier.update(chunk, 0, n)
                            output.write(chunk, 0, n)
                        }
                        require(length > 0)
                    }
                }
                check(verifier.verify(signature)) { "RFFI library signature mismatch" }
                return library
            } catch (failure: Throwable) {
                runCatching(library::close).exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }
}
