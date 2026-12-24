package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.service.contract.CompatibilityLevel
import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.IdempotencyMode
import dev.shibasis.reaktor.service.contract.OperationCompatibility
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.PrincipalKind
import dev.shibasis.reaktor.tooling.SafetyClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

@Serializable
private data class DeployRequest(@Subject val target: String)

@Serializable
private data class DeployReply(val revision: String)

class OperationDescriptorContractTest {
    @Test
    fun legacyOperationDescriptorOmitsMetadataAndDecodesExistingGoldenJson() {
        val op = operation<DeployRequest, DeployReply>(
            id = "release.check",
            summary = "Inspect release status",
            effect = SafetyClass.ReadOnly,
        ) { DeployReply("r1") }

        val descriptor = op.describe("release")
        assertNull(descriptor.metadata)
        assertNull(descriptor.idempotency)
        assertNull(descriptor.dataClassification)
        assertNull(descriptor.confirmation)
        assertNull(descriptor.purpose)
        assertNull(descriptor.permission)
        assertNull(descriptor.principal)
        assertNull(descriptor.compatibility)

        val encoded = OperationJson.encodeToString(OperationDescriptor.serializer(), descriptor)
        val wire = Json.parseToJsonElement(encoded).jsonObject
        assertFalse("metadata" in wire, "Default descriptor must not emit metadata on the wire: $encoded")

        val legacyWire = """
            {
              "id": "release.check",
              "summary": "Inspect release status",
              "effect": "ReadOnly",
              "provider": "release",
              "input": {
                "type": "object",
                "properties": {"target": {"type": "string"}},
                "required": ["target"],
                "additionalProperties": false
              },
              "output": {
                "type": "object",
                "properties": {"revision": {"type": "string"}},
                "required": ["revision"],
                "additionalProperties": false
              },
              "subject": "target"
            }
        """.trimIndent()
        assertEquals(descriptor, OperationJson.decodeFromString(OperationDescriptor.serializer(), legacyWire))
    }

    @Test
    fun enrichedOperationDescriptorRoundTripsAllContractMetadataFields() {
        val contract = OperationMetadata(
            idempotency = IdempotencyMode.Keyed,
            dataClassification = DataClassification.Sensitive,
            confirmation = ConfirmationMode.Presence,
            purpose = "Promote a verified release candidate",
            permission = "release.promote",
            principal = PrincipalKind.Owner,
            compatibility = OperationCompatibility(
                since = "2.0",
                stability = CompatibilityLevel.Stable,
            ),
        )
        val op = operation<DeployRequest, DeployReply>(
            id = "release.promote",
            summary = "Promote release",
            effect = SafetyClass.ProductionReversibleWrite,
            metadata = contract,
        ) { DeployReply("r2") }

        val descriptor = op.describe("release")
        assertEquals(contract, descriptor.metadata)
        assertEquals(IdempotencyMode.Keyed, descriptor.idempotency)
        assertEquals(DataClassification.Sensitive, descriptor.dataClassification)
        assertEquals(ConfirmationMode.Presence, descriptor.confirmation)
        assertEquals("Promote a verified release candidate", descriptor.purpose)
        assertEquals("release.promote", descriptor.permission)
        assertEquals(PrincipalKind.Owner, descriptor.principal)
        assertEquals(
            OperationCompatibility(since = "2.0", stability = CompatibilityLevel.Stable),
            descriptor.compatibility,
        )

        val encoded = OperationJson.encodeToString(OperationDescriptor.serializer(), descriptor)
        val decoded = OperationJson.decodeFromString(OperationDescriptor.serializer(), encoded)
        assertEquals(descriptor, decoded)
    }

    @Test
    fun rawOperationAndDescriptorWithMetadataMergeWithoutDroppingExistingFields() {
        val raw = rawOperation(
            id = "audit.export",
            summary = "Export audit entries",
            effect = SafetyClass.LiveRead,
            schema = { JsonObject(emptyMap()) },
        ) { JsonPrimitive("ok") }.withMetadata(
            OperationMetadata(
                idempotency = IdempotencyMode.Natural,
                dataClassification = DataClassification.Internal,
                purpose = "Export compliance ledger",
            ),
        )

        val enriched = raw.describe("audit").withMetadata(
            OperationMetadata(
                permission = "audit.read",
                principal = PrincipalKind.Operator,
            ),
        )
        assertEquals(IdempotencyMode.Natural, enriched.idempotency)
        assertEquals(DataClassification.Internal, enriched.dataClassification)
        assertEquals("Export compliance ledger", enriched.purpose)
        assertEquals("audit.read", enriched.permission)
        assertEquals(PrincipalKind.Operator, enriched.principal)
    }
}
