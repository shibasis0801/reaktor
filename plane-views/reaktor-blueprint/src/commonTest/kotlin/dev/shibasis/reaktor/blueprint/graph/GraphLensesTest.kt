package dev.shibasis.reaktor.blueprint.graph

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.ScopeShape
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphLensesTest {
    private val graph = AppGraph(
        GraphShape(
            listOf(ScopeShape("root", "Workspace", parent = null)),
            listOf(
                NodeShape(id = "auth", label = "Auth", type = "AuthService", scope = "root", kind = NodeKind.Service,
                    attributes = mapOf("service" to "auth-api")),
                NodeShape(id = "store", label = "Store", type = "AuthStore", scope = "root", kind = NodeKind.Store),
            ),
            emptyList(),
            emptyList(),
        ),
        GraphSource.Code,
    )
    private val auth = graph.nodes.getValue("auth")
    private val store = graph.nodes.getValue("store")

    private fun code(vararg health: Pair<String, String>) =
        GraphLensContribution("code:health", "Code health", facet = "health",
            badge = { _, node -> health.toMap()[node.id] })

    private fun telemetry(vararg health: Pair<String, String>, provided: Boolean = true) =
        GraphLensContribution("otel:health", "Telemetry health", facet = "health",
            badge = { _, node -> node.attributes["service"]?.let { health.toMap()[it] } },
            identity = { _, node -> node.attributes["service"] },
            provided = { provided })

    private fun compose(vararg lenses: GraphLensContribution) = GraphLensComposition(graph, lenses.toList())

    @Test fun lensesFromTwoDomainsAgreeAndKeepEveryClaimsProvenance() {
        val composition = compose(code("auth" to "ok"), telemetry("auth-api" to "ok"))
        val verdict = assertIs<LensVerdict.Agreed>(composition.verdict(auth, "health"))
        assertEquals("ok", verdict.value)
        assertEquals(
            listOf(LensClaim("code:health", "Code health", "code", "auth", "ok"),
                LensClaim("otel:health", "Telemetry health", "code", "auth-api", "ok")),
            verdict.claims,
        )
        assertEquals("ok", composition.badge(auth))
    }

    @Test fun disagreementIsShownWithBothClaimsInsteadOfPickingOne() {
        val composition = compose(code("auth" to "ok"), telemetry("auth-api" to "degraded"))
        val verdict = assertIs<LensVerdict.Disputed>(composition.verdict(auth, "health"))
        assertEquals(listOf("ok", "degraded"), verdict.values)
        assertEquals(listOf("code:health", "otel:health"), verdict.claims.map { it.lens })
        assertEquals("ok ≠ degraded", composition.badge(auth))
    }

    @Test fun anAbsentProviderIsNeitherAgreementNorSilence() {
        val absent = telemetry("auth-api" to "degraded", provided = false)
        val composition = compose(code("auth" to "ok"), absent)
        assertEquals(listOf(absent), composition.absent)
        val agreed = assertIs<LensVerdict.Agreed>(composition.verdict(auth, "health"))
        assertEquals(listOf("otel:health"), agreed.absent, "The ok stands, but only one of two providers spoke")
        val unknown = assertIs<LensVerdict.Unknown>(compose(absent).verdict(auth, "health"))
        assertEquals(listOf("otel:health"), unknown.absent)
        assertEquals("unavailable", compose(absent).badge(auth))
        assertNull(compose(code()).verdict(auth, "health"), "A present provider with nothing to say leaves no verdict")
    }

    @Test fun aLensThatDoesNotAcceptTheSourceIsSetAsideRatherThanMisread() {
        val systemOnly = GraphLensContribution("runtime:health", "Runtime health", facet = "health",
            badge = { _, _ -> "down" }, accepts = { it == GraphSource.System })
        val composition = compose(code("auth" to "ok"), systemOnly)
        assertEquals(listOf(systemOnly), composition.incompatible)
        assertEquals("ok", assertIs<LensVerdict.Agreed>(composition.verdict(auth, "health")).value)
    }

    @Test fun aNodeOutsideALensIdentitySpaceGetsNoClaimFromIt() {
        val composition = compose(code("store" to "ok"), telemetry("auth-api" to "down"))
        val verdict = assertIs<LensVerdict.Agreed>(composition.verdict(store, "health"))
        assertEquals(listOf("code:health"), verdict.claims.map { it.lens }, "Store has no service name to read")
    }

    @Test fun separateFacetsAreNamedAndComposeIntoOneMountableLens() {
        val owner = GraphLensContribution("git:owner", "Owner", facet = "owner",
            badge = { _, node -> "team-${node.id}" })
        val composition = compose(code("auth" to "ok"), owner)
        assertEquals("health: ok · owner: team-auth", composition.badge(auth))
        val lens = composition.asLens("composed", "Composed")
        assertEquals("health: ok · owner: team-auth", lens.badge(graph, auth))
        val elsewhere = AppGraph(graph.shape, GraphSource.Code)
        assertEquals("health: ok · owner: team-auth", lens.badge(elsewhere, elsewhere.nodes.getValue("auth")))
    }

    @Test fun removingAContributionRemovesItsClaims() {
        val withBoth = GraphContributions(lenses = listOf(code("auth" to "ok"), telemetry("auth-api" to "down")))
        assertIs<LensVerdict.Disputed>(withBoth.lensComposition(graph).verdict(auth, "health"))
        val withoutTelemetry = GraphContributions(lenses = withBoth.lenses.filterNot { it.id == "otel:health" })
        assertEquals("ok", withoutTelemetry.lensComposition(graph).badge(auth))
        assertTrue(withBoth.lensComposition(graph, chosen = emptySet()).facets.isEmpty())
    }
}
