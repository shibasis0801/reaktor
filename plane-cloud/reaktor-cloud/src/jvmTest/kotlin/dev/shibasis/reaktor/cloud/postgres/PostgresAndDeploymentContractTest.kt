package dev.shibasis.reaktor.cloud.postgres

import dev.shibasis.reaktor.cloud.api.DeploymentAdmission
import dev.shibasis.reaktor.cloud.api.DeploymentEnvironment
import dev.shibasis.reaktor.cloud.api.DeploymentGate
import dev.shibasis.reaktor.cloud.api.DeploymentPlan
import dev.shibasis.reaktor.cloud.api.DeploymentTarget
import dev.shibasis.reaktor.cloud.api.FieldChange
import dev.shibasis.reaktor.cloud.inventory.CloudPlatform
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PostgresAndDeploymentContractTest {
    @Test
    fun postgresConnectionSpecRedactsCredentialsAndRejectsAmbientEnvMaps() {
        val secret = "super-secret-pg-password-99"
        val spec = PostgresConnectionSpec(
            host = "db.example.internal",
            port = 5432,
            database = "app_stage",
            user = "inspector_ro",
            credential = MaskedCredential(secret),
        )
        assertFalse(secret in spec.toString())
        assertFalse(secret in spec.credential.toString())
        assertTrue(MaskedCredential.REDACTED in spec.toString())
        assertEquals(secret, spec.credential.reveal())

        val scoped = mapOf(
            "PGHOST" to "db.example.internal",
            "PGPORT" to "5432",
            "PGDATABASE" to "app_stage",
            "PGUSER" to "inspector_ro",
            "PGPASSWORD" to secret,
            "PGSSLMODE" to "verify-full",
        )
        val parsed = PostgresConnectionSpec.fromScopedMap(scoped)
        assertEquals(spec.copy(sslMode = "verify-full"), parsed)

        val ambientEnv = scoped + mapOf("PATH" to "/usr/bin", "HOME" to "/Users/dev")
        assertFailsWith<IllegalArgumentException> {
            PostgresConnectionSpec.fromScopedMap(ambientEnv)
        }
        val extraKey = scoped + mapOf("UNRELATED_TOKEN" to "leak")
        assertFailsWith<IllegalArgumentException> {
            PostgresConnectionSpec.fromScopedMap(extraKey)
        }
    }

    @Test
    fun deploymentGateEnforcesDryRunDigestAndIrreversibleProductionPresence() {
        val digest = "a".repeat(64)
        val prodPlan = DeploymentPlan(
            planId = "deploy-42",
            target = DeploymentTarget(CloudPlatform.Cloudflare, DeploymentEnvironment.Production, "worker:api"),
            revision = "rev-42",
            planDigest = digest,
            changes = listOf(FieldChange("routes[0]", after = JsonPrimitive("api.example.com/*"))),
            dryRunPassed = true,
            irreversible = true,
        )
        assertTrue(prodPlan.requiresPresenceApproval)

        val noDryRun = DeploymentGate.evaluate(prodPlan.copy(dryRunPassed = false), digest, presenceVerified = true)
        assertEquals("dry_run_required", assertIs<DeploymentAdmission.Refused>(noDryRun).code)

        val wrongDigest = DeploymentGate.evaluate(prodPlan, "b".repeat(64), presenceVerified = true)
        assertEquals("digest_mismatch", assertIs<DeploymentAdmission.Refused>(wrongDigest).code)

        val noPresence = DeploymentGate.evaluate(prodPlan, digest, presenceVerified = false)
        assertEquals("presence_approval_required", assertIs<DeploymentAdmission.Refused>(noPresence).code)

        assertEquals(DeploymentAdmission.Admitted, DeploymentGate.evaluate(prodPlan, digest, presenceVerified = true))

        val stagingPlan = prodPlan.copy(
            target = prodPlan.target.copy(environment = DeploymentEnvironment.Staging),
        )
        assertFalse(stagingPlan.requiresPresenceApproval)
        assertEquals(DeploymentAdmission.Admitted, DeploymentGate.evaluate(stagingPlan, digest))
    }
}
