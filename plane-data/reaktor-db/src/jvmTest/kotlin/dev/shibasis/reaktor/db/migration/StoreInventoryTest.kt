package dev.shibasis.reaktor.db.migration

import dev.shibasis.reaktor.db.core.createSqliteObjectDatabase
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoreInventoryTest {
    @Test
    fun closingUnusedStoresCreatesNothingAndOnlyClosedEmptyShellsCanMove() = runTest {
        val folder = Files.createTempDirectory("store-inventory")
        val name = folder.resolve("history").toString()
        val file = folder.resolve("history.db")
        try {
            createSqliteObjectDatabase(name).close()
            assertEquals(StoreFileState.Absent, inventoryFile(file))
            createSqliteObjectDatabase(name).use { it.ready() }
            assertEquals(StoreFileState.Shell, inventoryFile(file))
            val sidecar = Files.createFile(folder.resolve("history.db-wal"))
            assertEquals(StoreFileState.InUse, inventoryFile(file))
            assertFailsWith<IllegalStateException> { archiveInactiveShell(file) }
            Files.delete(sidecar)
            val archive = archiveInactiveShell(file)
            assertFalse(Files.exists(file))
            assertEquals(file, restoreInactiveShell(archive))
            val saved = archiveInactiveShell(file)
            createSqliteObjectDatabase(name).use { db ->
                db.put("ledger", "one", "preserved", String.serializer())
                assertEquals(1, db.inventory().single().count)
            }
            assertEquals(StoreFileState.Populated, inventoryFile(file))
            assertFailsWith<IllegalStateException> { archiveInactiveShell(file) }
            assertFailsWith<FileAlreadyExistsException> { restoreInactiveShell(saved) }
            assertTrue(Files.exists(saved))
            val damaged = Files.writeString(folder.resolve("damaged.db"), "truncated")
            assertEquals(StoreFileState.Unknown, inventoryFile(damaged))
            assertFailsWith<IllegalStateException> { archiveInactiveShell(damaged) }
        } finally {
            folder.toFile().deleteTreeSafely(within = folder.parent.toFile())
        }
    }
}
