package dev.shibasis.reaktor.core.truth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TruthClassTest {
    @Test
    fun weakestOfNothingIsUnknown() =
        assertEquals(TruthClass.Unknown, TruthClass.weakest(emptyList()))

    @Test
    fun classesThatProveHealthJoinByOrdinal() =
        assertEquals(TruthClass.Imported, TruthClass.weakest(listOf(TruthClass.Live, TruthClass.Imported)))

    @Test
    fun classesThatCannotProveHealthJoinByOrdinal() =
        assertEquals(TruthClass.Stale, TruthClass.weakest(listOf(TruthClass.Source, TruthClass.Stale, TruthClass.Inferred)))

    @Test
    fun aSourceReadingKeepsAnImportedOneFromProvingHealth() =
        assertEquals(TruthClass.Source, TruthClass.weakest(listOf(TruthClass.Source, TruthClass.Imported)))

    @Test
    fun theClassesThatProveHealthRankFirst() =
        assertEquals(listOf(0, 2, 3, 1, 4, 5, 6, 7, 8), TruthClass.entries.map { it.weaknessRank })

    @Test
    fun joinIsTheCommutativeIdempotentPairwiseWeakest() {
        val entries = TruthClass.entries
        for (a in entries) {
            for (b in entries) {
                assertEquals(TruthClass.weakest(listOf(a, b)), TruthClass.join(a, b), "$a with $b")
                assertEquals(TruthClass.join(b, a), TruthClass.join(a, b), "$a with $b")
            }
        }
        entries.forEach { assertEquals(it, TruthClass.join(it, it)) }
    }

    @Test
    fun theJoinProvesHealthExactlyWhenEveryInputDoes() {
        val entries = TruthClass.entries
        for (a in entries) for (b in entries) for (c in entries) {
            val inputs = listOf(a, b, c)
            val joined = TruthClass.weakest(inputs)
            assertEquals(inputs.all { it.provesHealth }, joined.provesHealth, "$inputs joined to $joined")
            assertTrue(joined in inputs, "$inputs joined to $joined")
        }
    }
}
