package dev.shibasis.reaktor.cloud.database.safety

import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Durable owner-only file-backed [MigrationReceiptLedger]. Writes each sealed [MigrationApplyReceipt] atomically
 * as JSON and verifies its SHA-256 [MigrationApplyReceipt.receiptDigest] on every append and read.
 */
class FileMigrationReceiptLedger(private val directory: File) : MigrationReceiptLedger {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Synchronized
    override fun append(receipt: MigrationApplyReceipt): MigrationApplyReceipt {
        require(receipt.verifyIntegrity()) {
            "Migration apply receipt ${receipt.receiptId} failed SHA-256 integrity verification"
        }
        val path = receiptFile(receipt.receiptId)
        if (path.isFile) {
            val existing = decodeVerified(path)
            require(existing == receipt) {
                "Conflicting migration receipt already persisted for ${receipt.receiptId}"
            }
            return existing
        }
        ensureOwnerOnlyDirectory()
        writeAtomically(path, json.encodeToString(MigrationApplyReceipt.serializer(), receipt))
        return receipt
    }

    @Synchronized
    override fun find(receiptId: String): MigrationApplyReceipt? {
        val path = receiptFile(receiptId)
        return if (path.isFile) decodeVerified(path) else null
    }

    @Synchronized
    override fun forPlan(planDigest: String): List<MigrationApplyReceipt> =
        all().filter { it.planDigest == planDigest }

    @Synchronized
    override fun all(
        targetId: String?,
        environment: WriteEnvironment?,
    ): List<MigrationApplyReceipt> {
        if (!directory.isDirectory) return emptyList()
        val files = directory.listFiles { file ->
            file.isFile && file.name.endsWith(".json") && !file.name.startsWith(".")
        }.orEmpty()
        return files
            .map(::decodeVerified)
            .filter {
                (targetId == null || it.target.id == targetId) &&
                    (environment == null || it.environment == environment)
            }
            .sortedByDescending { it.appliedAtEpochMillis }
    }

    private fun ensureOwnerOnlyDirectory() {
        val dirPath = directory.toPath()
        Files.createDirectories(dirPath)
        runCatching { Files.setPosixFilePermissions(dirPath, PosixFilePermissions.fromString("rwx------")) }
    }

    private fun writeAtomically(target: File, content: String) {
        val temp = File(directory, ".${target.name}.tmp")
        val tempPath = temp.toPath()
        Files.writeString(tempPath, content)
        runCatching { Files.setPosixFilePermissions(tempPath, PosixFilePermissions.fromString("rw-------")) }
        try {
            Files.move(tempPath, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(tempPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun decodeVerified(file: File): MigrationApplyReceipt {
        val receipt = json.decodeFromString(MigrationApplyReceipt.serializer(), file.readText())
        check(receipt.verifyIntegrity()) {
            "Persisted migration receipt ${file.name} failed SHA-256 integrity verification"
        }
        return receipt
    }

    private fun receiptFile(receiptId: String): File {
        require(safeId.matches(receiptId)) { "Invalid migration receipt id '$receiptId'" }
        return File(directory, "$receiptId.json")
    }

    private companion object {
        val safeId = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
    }
}
