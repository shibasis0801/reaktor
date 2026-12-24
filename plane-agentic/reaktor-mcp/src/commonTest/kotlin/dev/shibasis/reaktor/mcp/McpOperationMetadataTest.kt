package dev.shibasis.reaktor.mcp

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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@Serializable
private data class PublishInput(val artifact: String)

@Serializable
private data class PublishOutput(val digest: String)

private open class ArtifactRegistryService : Service("acme.artifacts") {
    override val access: ServiceAccess
        get() = ServiceAccess(Callers.Holding("artifacts.publish"))

    open val publish by post<PublishInput, PublishOutput>(
        "/publish",
        effect = Effect.ProductionReversibleWrite,
        idempotency = Idempotency.Keyed,
        summary = "Publish a signed build artifact",
    ) mcp McpExposure.Confirm contract OperationMetadata(
        dataClassification = DataClassification.Internal,
        confirmation = ConfirmationMode.Phrase,
        purpose = "Publish signed build artifact to release channel",
        principal = PrincipalKind.Operator,
        compatibility = OperationCompatibility(
            since = "1.2",
            stability = CompatibilityLevel.Evolving,
        ),
    )
}

class McpOperationMetadataTest {
    @Test
    fun legacyMcpToolsEmitNoContractMetaKeysWhenMetadataIsOmitted() {
        val server = ReaktorMcpServer(
            name = "legacy",
            version = "1.0",
            instructions = "",
            tools = listOf(
                McpTool(
                    name = "status",
                    description = "Read status",
                    inputSchema = emptyObjectSchema(),
                    readOnly = true,
                    idempotent = true,
                    alwaysLoad = false,
                ) { JsonPrimitive("ok") },
            ),
        )
        val listed = listTools(server).single()
        assertNull(listed["_meta"])
    }

    @Test
    fun serviceMetadataProjectsIdenticallyIntoMcpToolsListAndRoundTrips() {
        val service = ArtifactRegistryService()
        val expectedMeta = service.publish.metadata
        val server = ReaktorMcpServer(
            name = "artifacts",
            principal = McpPrincipal(
                PrincipalKind.Operator, permissions = setOf("artifacts.publish"),
                classifications = setOf(DataClassification.Internal),
            ),
            version = "1.2",
            instructions = "",
            tools = listOf(
                McpTool(
                    name = "artifacts_publish",
                    description = service.publish.summary,
                    inputSchema = emptyObjectSchema(),
                    readOnly = false,
                    idempotent = true,
                    effect = service.publish.effect.name,
                    metadata = expectedMeta,
                ) { JsonPrimitive("ok") },
            ),
        )

        val listed = listTools(server).single()
        val wireMeta = listed.getValue("_meta").jsonObject
        assertEquals("ProductionReversibleWrite", wireMeta.getValue(MCP_META_EFFECT).jsonPrimitive.content)
        assertEquals("Keyed", wireMeta.getValue(MCP_META_IDEMPOTENCY).jsonPrimitive.content)
        assertEquals("Internal", wireMeta.getValue(MCP_META_DATA_CLASSIFICATION).jsonPrimitive.content)
        assertEquals("Phrase", wireMeta.getValue(MCP_META_CONFIRMATION).jsonPrimitive.content)
        assertEquals(
            "Publish signed build artifact to release channel",
            wireMeta.getValue(MCP_META_PURPOSE).jsonPrimitive.content,
        )
        assertEquals("artifacts.publish", wireMeta.getValue(MCP_META_PERMISSION).jsonPrimitive.content)
        assertEquals("Operator", wireMeta.getValue(MCP_META_PRINCIPAL).jsonPrimitive.content)
        val compat = wireMeta.getValue(MCP_META_COMPATIBILITY).jsonObject
        assertEquals("Evolving", compat.getValue("stability").jsonPrimitive.content)
        assertEquals("1.2", compat.getValue("since").jsonPrimitive.content)
        assertFalse("deprecatedSince" in compat)

        assertEquals(expectedMeta, parseMcpOperationMetadata(wireMeta))
        assertEquals(expectedMeta, parseMcpOperationMetadata(expectedMeta.toMcpMeta()))
    }

    private fun listTools(server: ReaktorMcpServer): List<JsonObject> =
        server.handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/list")
            }.toString(),
        )!!.jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray.map { it.jsonObject }
}
