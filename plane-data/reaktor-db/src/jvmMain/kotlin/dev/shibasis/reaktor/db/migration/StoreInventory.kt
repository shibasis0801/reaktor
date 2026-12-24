package dev.shibasis.reaktor.db.migration

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

enum class StoreFileState { Absent, Shell, Populated, InUse, Unknown }

/** Inspect only caller-inventoried paths. Never create a database, run migrations or replay a sidecar here. */
fun inventoryFile(file: Path): StoreFileState {
    if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return StoreFileState.Absent
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return StoreFileState.Unknown
    if (hasSidecar(file)) return StoreFileState.InUse
    if (Files.size(file) == 0L) return StoreFileState.Shell
    return try {
        val uri = file.toAbsolutePath().toUri().toASCIIString()
        DriverManager.getConnection("jdbc:sqlite:$uri?mode=ro&immutable=1").use { connection ->
            connection.createStatement().use { sql ->
                sql.executeQuery("PRAGMA quick_check(1)").use {
                    if (!it.next() || it.getString(1) != "ok") return StoreFileState.Unknown
                }
                val tables = sql.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
                val objects = tables.filter { it.matches(Regex("object_db_[a-zA-Z0-9_]+")) }
                if (objects.isEmpty() || (tables - objects.toSet()).any { it != "reaktor_retired_versions" }) {
                    return StoreFileState.Unknown
                }
                if ("reaktor_retired_versions" in tables) {
                    sql.executeQuery("SELECT 1 FROM reaktor_retired_versions WHERE floor >= 0 LIMIT 1").use {
                        if (it.next()) return StoreFileState.Populated
                    }
                }
                for (table in objects) {
                    sql.executeQuery("SELECT 1 FROM $table LIMIT 1").use {
                        if (it.next()) return StoreFileState.Populated
                    }
                }
                StoreFileState.Shell
            }
        }
    } catch (_: SQLException) {
        StoreFileState.Unknown
    }
}

private fun hasSidecar(file: Path) = listOf("-wal", "-shm", "-journal").any {
    !Files.notExists(file.resolveSibling("${file.fileName}$it"), LinkOption.NOFOLLOW_LINKS)
}

/** The owner supplies a closed, inactive path while holding its normal exclusive workspace lease. */
fun archiveInactiveShell(file: Path): Path {
    require(file.fileName.toString().endsWith(".db"))
    check(inventoryFile(file) == StoreFileState.Shell && !hasSidecar(file))
    return Files.move(file, file.resolveSibling("${file.fileName}.inactive"))
}

fun restoreInactiveShell(archive: Path): Path {
    val name = archive.fileName.toString()
    require(name.endsWith(".db.inactive"))
    val original = archive.resolveSibling(name.removeSuffix(".inactive"))
    check(inventoryFile(archive) == StoreFileState.Shell && !hasSidecar(original))
    return Files.move(archive, original)
}
