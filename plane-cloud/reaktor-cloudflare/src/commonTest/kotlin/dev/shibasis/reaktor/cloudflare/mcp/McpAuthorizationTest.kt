package dev.shibasis.reaktor.cloudflare.mcp

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.Delegation
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.mcp.McpConfirmation
import dev.shibasis.reaktor.service.contract.mcp.McpPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.shibasis.reaktor.service.contract.PrincipalKind as ContractKind

class McpAuthorizationTest {
    private val reader = AuthContext(
        principal = PrincipalRef("agent-a", PrincipalKind.AGENT),
        appId = "reports",
        audience = "reports",
        tenantId = "alpha",
        method = AuthMethod.ACCESS_TOKEN,
        permissions = setOf(PermissionRef(name = "reports.read"), PermissionRef(name = "report.detail")),
    )
    private val contract = McpPolicy(
        tenantId = "alpha",
        metadata = OperationMetadata(
            principal = ContractKind.Agent,
            permission = "report.detail",
            dataClassification = DataClassification.Sensitive,
            confirmation = ConfirmationMode.Presence,
        ),
    )
    private val policy = McpToolPolicy(McpExposure.TENANT_SCOPED, "reports.read", contract = contract)
    private val list = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
    private val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"report"}}"""

    @Test
    fun publicExposureCannotOverrideCapabilitiesOrDelegation() {
        val restricted = McpToolPolicy(McpExposure.PUBLIC, "reports.read")
        val delegated = reader.copy(delegation = Delegation(PrincipalRef("actor", PrincipalKind.USER)))
        assertIs<McpAccessResult.Denied>(McpExposureGuard.authorize(restricted, null))
        assertIs<McpAccessResult.Denied>(McpExposureGuard.authorize(restricted, reader.copy(permissions = emptySet())))
        assertIs<McpAccessResult.Denied>(McpExposureGuard.authorize(restricted, delegated))
        assertIs<McpAccessResult.Allowed>(McpExposureGuard.authorize(restricted, reader))
        val allowed = restricted.copy(allowDelegation = true)
        assertIs<McpAccessResult.Allowed>(McpExposureGuard.authorize(allowed, delegated))
    }

    @Test
    fun batchChecksBothSchemasAndInvocationBeforeRequestingPresence() = runTest {
        var calls = 0
        var checks = 0
        val host = WorkerMcpDispatcher(
            "reports", "1",
            classifications = { setOf(DataClassification.Sensitive) },
            confirmation = McpConfirmation { subject, name, mode, _ ->
                checks++
                subject.subject == "agent-a" && name == "report" && mode == ConfirmationMode.Presence && checks == 1
            },
        )
        val schema = buildJsonObject { put("description", "private-schema") }
        host.register(McpToolRegistration("report", "Report", schema, policy, outputSchema = schema) {
            calls++
            McpCallOutcome.Text("accepted")
        })
        for (auth in listOf(
            null, reader.copy(tenantId = "beta"), reader.copy(tenantId = null),
            reader.copy(principal = PrincipalRef("service", PrincipalKind.SERVICE)),
            reader.copy(method = AuthMethod.ANONYMOUS),
            reader.copy(permissions = setOf(PermissionRef(name = "reports.read"))),
        )) {
            val response = host.handleRequest("[$list,$call]", auth)
            assertFalse("private-schema" in response)
            assertTrue("Unknown tool" in response)
        }
        assertIs<McpAccessResult.Denied>(McpExposureGuard.authorize(policy, reader))
        val mismatch = call.replace("\"name\"", """ "arguments":{"tenantId":"beta"},"name" """.trim())
        assertTrue("Tenant access denied" in host.handleRequest(mismatch, reader))
        assertEquals(0, checks)
        val response = host.handleRequest("[$list,$call]", reader)
        assertTrue("outputSchema" in response && "accepted" in response)
        assertTrue("confirmation required" in host.handleRequest(call, reader))
        assertEquals(1, calls)
    }
}
