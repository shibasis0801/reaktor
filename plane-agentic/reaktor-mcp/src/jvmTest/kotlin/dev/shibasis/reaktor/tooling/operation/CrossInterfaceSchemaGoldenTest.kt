package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.mcp.MCP_META_EFFECT
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.ReaktorMcpServer
import dev.shibasis.reaktor.mcp.parseMcpOperationMetadata
import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.ServiceAccess
import dev.shibasis.reaktor.service.contract.CompatibilityLevel
import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Idempotency
import dev.shibasis.reaktor.service.contract.IdempotencyMode
import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.OperationCompatibility
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.PrincipalKind
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import dev.shibasis.reaktor.service.contract.metadata
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.safety
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@Serializable
private data class RotateKeyInput(@Subject val keyId: String)

@Serializable
private data class RotateKeyOutput(val fingerprint: String)

private open class KeyCustodyService : Service("acme.keys") {
    override val access: ServiceAccess
        get() = ServiceAccess(Callers.Holding("keys.rotate"))

    open val rotate by post<RotateKeyInput, RotateKeyOutput>(
        "/rotate",
        effect = Effect.CredentialWrite,
        idempotency = Idempotency.Keyed,
        summary = "Rotate a signing key",
    ) mcp McpExposure.Confirm contract OperationMetadata(
        dataClassification = DataClassification.Secret,
        confirmation = ConfirmationMode.Presence,
        purpose = "Rotate signing key under hardware presence",
        principal = PrincipalKind.Owner,
        compatibility = OperationCompatibility(
            since = "1.0",
            stability = CompatibilityLevel.Stable,
        ),
    )
}

class CrossInterfaceSchemaGoldenTest {
    @Test
    fun serviceGateAndMcpAgreeExactlyOnSharedContractMetadata() {
        val serviceOp = KeyCustodyService().rotate
        val serviceMeta = serviceOp.metadata

        val gateOp = operation<RotateKeyInput, RotateKeyOutput>(
            id = "keys.rotate",
            summary = serviceOp.summary,
            effect = serviceOp.effect.safety,
            metadata = serviceMeta,
        ) { RotateKeyOutput("fp-1") }
        val gateDescriptor = gateOp.describe("keys")
        val gateRoundTrip = OperationJson.decodeFromString(
            OperationDescriptor.serializer(),
            OperationJson.encodeToString(OperationDescriptor.serializer(), gateDescriptor),
        )
        val listedTool = listSingleTool(mcpServerFor(gateDescriptor))
        assertGoldenAgreement(serviceMeta, gateDescriptor, gateRoundTrip, listedTool)
    }

    private fun mcpServerFor(descriptor: OperationDescriptor): ReaktorMcpServer = ReaktorMcpServer(
        name = "golden",
        principal = McpPrincipal(
            PrincipalKind.Owner, permissions = setOf("keys.rotate"),
            classifications = setOf(DataClassification.Secret),
        ),
        version = "1.0",
        instructions = "",
        tools = listOf(
            McpTool(
                name = "keys_rotate",
                description = descriptor.summary,
                inputSchema = descriptor.input,
                readOnly = false,
                idempotent = descriptor.idempotency != IdempotencyMode.None,
                destructive = false,
                effect = descriptor.effect.name,
                outputSchema = descriptor.output,
                metadata = descriptor.metadata,
            ) { JsonPrimitive("fp-1") },
        ),
    )

    private fun assertGoldenAgreement(
        serviceMeta: OperationMetadata,
        gateDescriptor: OperationDescriptor,
        gateRoundTrip: OperationDescriptor,
        listedTool: JsonObject,
    ) {
        val mcpMetaObject = listedTool.getValue("_meta").jsonObject
        val mcpParsedMeta = parseMcpOperationMetadata(mcpMetaObject)

        assertEquals(SafetyClass.CredentialWrite, gateRoundTrip.effect)
        assertEquals(gateRoundTrip.effect.name, mcpMetaObject.getValue(MCP_META_EFFECT).jsonPrimitive.content)
        assertEquals(serviceMeta, gateRoundTrip.metadata)
        assertEquals(serviceMeta, mcpParsedMeta)
        assertEquals(IdempotencyMode.Keyed, mcpParsedMeta.idempotency)
        assertEquals(DataClassification.Secret, mcpParsedMeta.dataClassification)
        assertEquals(ConfirmationMode.Presence, mcpParsedMeta.confirmation)
        assertEquals("Rotate signing key under hardware presence", mcpParsedMeta.purpose)
        assertEquals("keys.rotate", mcpParsedMeta.permission)
        assertEquals(PrincipalKind.Owner, mcpParsedMeta.principal)
        assertEquals(
            OperationCompatibility(since = "1.0", stability = CompatibilityLevel.Stable),
            mcpParsedMeta.compatibility,
        )
        assertEquals(gateDescriptor.input, listedTool.getValue("inputSchema").jsonObject)
        assertEquals(gateDescriptor.output, listedTool.getValue("outputSchema").jsonObject)
    }

    private fun listSingleTool(server: ReaktorMcpServer) = server.handle(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/list")
        }.toString(),
    )!!.jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray.single().jsonObject
}
