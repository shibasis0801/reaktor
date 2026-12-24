package dev.shibasis.reaktor.conductor.memory

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shibasis.reaktor.conductor.rules.RuleCompileOutcome
import dev.shibasis.reaktor.conductor.rules.VendorRulesCompiler
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import kotlinx.coroutines.runBlocking
import org.koin.dsl.koinApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MemoryPromotionTest {
    private val scope = MemoryScope(MemoryScopeKind.Repository, "reaktor")
    private val person = BoardActor(BoardActorKind.Person, "maintainer")

    private fun draft(expiresAt: Long? = null) = RememberFact(
        scope, MemoryKind.Decision, "Serialize writes", "Memory writes go through the scope actor",
        listOf("symbol:MemoryActor"),
        MemoryProvenance("agent:codex:osprey", source = "verify:jvmTest", sourceDate = 1, sourceRevision = "abc123"),
        expiresAt = expiresAt,
    )

    private fun withRuntime(block: suspend (MemoryRuntime) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val graph = Graph(
            dependencyAdapter = KoinDependencyAdapter(koinApplication {}),
            label = "Memory promotion test",
        )
        try {
            block(MemoryRuntime(graph, SqliteObjectDatabase(driver, "memory-promotion")))
        } finally {
            graph.close()
            driver.close()
        }
    }

    @Test fun onlyPersonReviewedFactsBecomeRulesAndCarryExpiry() = withRuntime { runtime ->
        val expiry = System.currentTimeMillis() + 86_400_000L
        val proposed = runtime.api.remember(draft(expiry))
        assertEquals(expiry, proposed.expiresAt)
        assertFails { runtime.api.promote(PromoteFact(proposed.id, proposed.revision, person)) }

        val kept = runtime.api.review(ReviewFact(proposed.id, proposed.revision, true, person))
        assertEquals(MemoryReviewState.Reviewed, kept.reviewState)
        assertFailsWith<IllegalArgumentException> {
            runtime.api.promote(PromoteFact(kept.id, kept.revision, BoardActor(BoardActorKind.Agent, "agent")))
        }
        assertFailsWith<IllegalArgumentException> { runtime.api.promote(PromoteFact(kept.id, 1, person)) }

        val rule = runtime.api.promote(PromoteFact(kept.id, kept.revision, person))
        assertEquals(MemoryReviewState.Promoted, rule.reviewState)
        assertEquals(person, rule.reviewedBy)
        assertEquals(rule, runtime.api.promote(PromoteFact(kept.id, kept.revision, person)))
        assertEquals(rule, runtime.api.get(rule.id))

        val compiled = assertIs<RuleCompileOutcome.Compiled>(
            VendorRulesCompiler.compile(listOf(rule), asOfMillis = System.currentTimeMillis()),
        )
        assertEquals(listOf(rule.id), compiled.includedFactIds)
        assertTrue("expires=$expiry" in compiled.artifacts.values.first().content)
    }

    @Test fun rejectedReviewsAndPastExpiryNeverReachRules() = withRuntime { runtime ->
        assertFailsWith<IllegalArgumentException> { runtime.api.remember(draft(expiresAt = 2)) }
        val proposed = runtime.api.remember(draft())
        val rejected = runtime.api.review(ReviewFact(proposed.id, proposed.revision, false, person))
        assertEquals(MemoryReviewState.Rejected, rejected.reviewState)
        assertFails { runtime.api.promote(PromoteFact(rejected.id, rejected.revision, person)) }
    }

    @Test fun expiredKeptFactsDropOutOfRecall() = withRuntime { runtime ->
        val expired = MemoryFact(
            "e".repeat(64), scope, MemoryKind.Fact, "Old port", "The dev server ran on 8080", emptyList(),
            listOf(MemoryProvenance("agent", source = "verify:old", sourceDate = 1)), MemoryStatus.Kept,
            1, 1, 1, reviewedBy = person, expiresAt = 2,
        )
        runtime.import(expired)
        assertEquals(expired, runtime.api.get(expired.id))
        assertTrue(runtime.api.recall(RecallFacts(listOf(scope))).isEmpty())
        assertTrue(runtime.api.search(MemoryQuery(listOf(scope))).isEmpty())
        assertEquals(listOf(expired), runtime.api.search(MemoryQuery(listOf(scope), status = null)))
        assertFailsWith<IllegalArgumentException> { expired.copy(expiresAt = 1) }
    }
}
