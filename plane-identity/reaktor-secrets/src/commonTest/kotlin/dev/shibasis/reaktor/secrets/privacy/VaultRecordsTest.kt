package dev.shibasis.reaktor.secrets.privacy

import dev.shibasis.reaktor.secrets.DeviceVault
import dev.shibasis.reaktor.secrets.MemoryDeviceVault
import dev.shibasis.reaktor.secrets.Secret
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Journal
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.SnapshotImage
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.privacy.deletionReceipt
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultRecordsTest {
    private val vault = MemoryDeviceVault()
    private val journal = MemoryJournal()
    private val store = Store(journal = journal, clock = { it })
    private val engine = WorkGraph(store).engine
    private val owner = VaultRecords(store, vault)
    private val scope = engine.add(Scope("team", ROOT), 0).admittedId()
    private val actor = engine.add(Actor("reader", ActorRole.PERSON, scope), 0).admittedId()
    private val grant = engine.grant(actor, setOf(Right.READ), scope, 0).admittedId()
    private val reader = owner.reader(actor, grant, scope)
    private val secret = Secret("private document".encodeToByteArray())

    @Test
    fun deletionKeepsTheOriginalChainVerifiableWithoutVaultAccess() = runTest {
        val id = owner.seal(scope, secret)
        val key = vault.keys().single()
        val backup = assertNotNull(vault.read(key))
        val original = journal.entries()
        val record = store.snapshot()[id] as Record
        assertEquals("", record.content)
        assertEquals(secret, reader.read(id))
        assertNull(owner.reader(actor, grant, ROOT).read(id))
        val receipt = owner.redact(id)
        assertEquals(record.digest, receipt.digest)
        assertEquals(original, journal.entries().dropLast(1))
        assertTrue(vault.keys().isEmpty())
        assertNull(reader.read(id))
        val replay = Store.replay(journal.entries())
        receipt.verify(journal.entries(), assertNotNull(store.snapshot().journalDigest))
        assertEquals(store.snapshot().digest(), replay.digest())
        assertEquals(receipt, Snapshot.of(replay.image()).deletionReceipt(id))
        val image = WorkGraphJson.encodeToString(SnapshotImage.serializer(), replay.image())
        assertFalse("private document" in image)
        assertFalse(key in image)
        vault.write(key, backup)
        assertNull(reader.read(id))
        assertEquals(receipt, owner.redact(id))
        assertEquals(original.size + 1, journal.entries().size)
        assertTrue(vault.keys().isEmpty())
    }

    @Test
    fun equalPayloadsAreIndependentAndSubstitutionFailsClosed() = runTest {
        val first = owner.seal(scope, secret)
        val key = vault.keys().single()
        val second = owner.seal(scope, secret)
        val other = vault.keys().single { it != key }
        assertNotEquals((store.snapshot()[first] as Record).digest, (store.snapshot()[second] as Record).digest)
        vault.write(key, assertNotNull(vault.read(other)))
        assertFailsWith<IllegalStateException> { reader.read(first) }
        assertFailsWith<IllegalStateException> { owner.redact(first) }
        assertNull(store.snapshot().deletionReceipt(first))
        assertEquals(secret, reader.read(second))
    }

    @Test
    fun accessIsRecheckedAfterVaultIoAndDeniedReadsNeverFetchBytes() = runTest {
        val id = owner.seal(scope, secret)
        var reads = 0
        val revoking = object : DeviceVault by vault {
            override suspend fun read(key: String): ByteArray? {
                reads++
                assertIs<Outcome.Admitted>(engine.revoke(grant, 1))
                return vault.read(key)
            }
        }
        val bound = VaultRecords(store, revoking).reader(actor, grant, scope)
        assertNull(bound.read(id))
        assertNull(bound.read(id))
        assertEquals(1, reads)
    }

    @Test
    fun wrongVaultFailedEraseAndRefusedSealLeaveNoFalseEvidence() = runTest {
        assertFailsWith<Refusal> { owner.seal(actor, secret) }
        assertTrue(vault.keys().isEmpty())
        val id = owner.seal(scope, secret)
        val other = VaultRecords(store, MemoryDeviceVault())
        assertFailsWith<IllegalStateException> { other.redact(id) }
        val retaining = object : DeviceVault by vault {
            override suspend fun delete(key: String) = Unit
        }
        assertFailsWith<IllegalStateException> { VaultRecords(store, retaining).redact(id) }
        assertNull(store.snapshot().deletionReceipt(id))
        assertEquals(secret, reader.read(id))
    }

    @Test
    fun retryAfterJournalFailureRecoversTheReceiptWithoutRestoringThePayload() = runTest {
        var fail = false
        val unreliable = object : Journal {
            override fun append(entry: JournalEntry) {
                check(!fail)
                journal.append(entry)
            }
        }
        val writer = Store(initial = store.snapshot(), journal = unreliable, clock = { it })
        val records = VaultRecords(writer, vault)
        val id = records.seal(scope, secret)
        fail = true
        assertFailsWith<IllegalStateException> { records.redact(id) }
        assertNull(writer.snapshot().deletionReceipt(id))
        assertNull(records.reader(actor, grant, scope).read(id))
        fail = false
        val receipt = records.redact(id)
        receipt.verify(journal.entries(), assertNotNull(writer.snapshot().journalDigest))
        assertTrue(vault.keys().isEmpty())
    }

    private fun Pair<WorkId, Outcome>.admittedId(): WorkId {
        assertIs<Outcome.Admitted>(second)
        return first
    }
}
