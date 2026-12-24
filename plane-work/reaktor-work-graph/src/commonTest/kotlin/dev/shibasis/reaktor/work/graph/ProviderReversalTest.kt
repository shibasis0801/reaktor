package dev.shibasis.reaktor.work.graph

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProviderReversalTest {
    @Test
    fun ec14ConfirmedReversalAfterReconciliationAppendsCorrectingEntryAndRemainsVisible() {
        val ledger = SimulatedSettlementLedger(SettlementExecutionMode.SimulatedOnly)
        assertIs<SettlementResult.Applied>(ledger.registerMilestone("m-rev", "digest-rev", "USD", 400L))
        assertIs<SettlementResult.Applied>(
            ledger.authorizeAndReserveFunding("m-rev", 400L, "digest-rev", "evt-fund", 1L),
        )
        ledger.advanceWork("m-rev", WorkTrackState.Agreed, 1L)
        ledger.advanceWork("m-rev", WorkTrackState.Active, 2L)
        ledger.advanceWork("m-rev", WorkTrackState.Delivered, 3L)
        ledger.advanceWork("m-rev", WorkTrackState.InReview, 4L)
        ledger.advanceWork("m-rev", WorkTrackState.Accepted, 5L)
        assertIs<SettlementResult.Applied>(ledger.submitTransfer("m-rev", 400L, "digest-rev", "evt-sub", 10L))
        assertIs<SettlementResult.Applied>(
            ledger.confirmTransfer("m-rev", 400L, termsDigest = "digest-rev", providerEventId = "evt-conf", atMs = 11L),
        )
        assertIs<SettlementResult.Applied>(ledger.reconcileTransfer("m-rev", "evt-rec"))

        val beforeReversalCount = ledger.ledgerEntries().size
        val reversed = assertIs<SettlementResult.Applied>(
            ledger.reverseTransfer("m-rev", 400L, "evt-reverse-1", 20L, "Simulated bank chargeback"),
        )
        assertEquals(ProviderTransferState.Reversed, reversed.milestone.transferState)
        assertTrue(reversed.milestone.reversalVisible)
        assertTrue(reversed.conservation.conserved)
        assertEquals(400L, reversed.conservation.fundedMinor)
        assertEquals(400L, reversed.conservation.heldMinor)
        assertEquals(0L, reversed.conservation.netPaidMinor)

        // Append-only: historical entries are preserved intact and a correcting reversal entry was appended
        val history = ledger.ledgerEntries()
        assertEquals(beforeReversalCount + 1, history.size)
        assertTrue(history.any { it.kind == LedgerEntryKind.TransferConfirmed && it.amountMinor == 400L })
        assertTrue(history.any { it.kind == LedgerEntryKind.TransferReversed && it.amountMinor == 400L })

        // Duplicate reversal event is idempotent and preserves conservation
        val dupReverse = assertIs<SettlementResult.Applied>(
            ledger.reverseTransfer("m-rev", 400L, "evt-reverse-1", 21L, "Duplicate webhook"),
        )
        assertTrue(dupReverse.duplicate)
        assertEquals(history.size, ledger.ledgerEntries().size)
        assertTrue(ledger.conservationFor("m-rev").conserved)
    }
}
