package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.ServiceAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class LedgerQuery(val account: String)

@Serializable
private data class LedgerTransfer(val account: String, val amount: Long)

@Serializable
private data class LedgerReply(val ok: Boolean)

private open class LegacyLedgerService : Service("acme.ledger") {
    open val balance by get<LedgerQuery, LedgerReply>("/balance", effect = Effect.ReadOnly)
}

private open class AnnotatedLedgerService : Service("acme.ledger") {
    override val access: ServiceAccess
        get() = ServiceAccess(
            Callers.SignedIn,
            mapOf(
                "balance" to Callers.Everyone,
                "transfer" to Callers.Holding("ledger.transfer"),
            ),
        )

    open val balance by get<LedgerQuery, LedgerReply>(
        "/balance",
        effect = Effect.ReadOnly,
        idempotency = Idempotency.Natural,
        summary = "Read an account balance",
    ) mcp McpExposure.Read contract OperationMetadata(
        dataClassification = DataClassification.Personal,
        purpose = "Display account balance to caller",
        compatibility = OperationCompatibility(since = "1.0", stability = CompatibilityLevel.Stable),
    )

    open val transfer by post<LedgerTransfer, LedgerReply>(
        "/transfer",
        effect = Effect.ProductionReversibleWrite,
        idempotency = Idempotency.Keyed,
        summary = "Move funds between accounts",
    ) contract OperationMetadata(
        dataClassification = DataClassification.Sensitive,
        confirmation = ConfirmationMode.Presence,
        purpose = "Execute an audited transfer",
        principal = PrincipalKind.Owner,
        compatibility = OperationCompatibility(
            since = "1.0",
            deprecatedSince = "1.4",
            replacedBy = "acme.ledger/transferV2",
            stability = CompatibilityLevel.Deprecated,
        ),
    ) mcp McpExposure.Confirm

    open val audit by post<LedgerQuery, LedgerReply>(
        "/audit",
        effect = Effect.Destructive,
    ) mcp McpExposure.Confirm
}

class OperationMetadataContractTest {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun legacyServicesPreserveEmptyDeclaredMetadataAndExistingFingerprint() {
        val legacy = LegacyLedgerService()
        val annotated = AnnotatedLedgerService()
        assertTrue(legacy.declaredMetadata("balance").isEmpty)
        assertEquals(IdempotencyMode.None, legacy.balance.metadata.idempotency)
        assertNull(legacy.balance.metadata.dataClassification)
        assertNull(legacy.balance.metadata.confirmation)
        assertNull(legacy.balance.metadata.purpose)
        assertNull(legacy.balance.metadata.permission)
        assertNull(legacy.balance.metadata.principal)
        assertNull(legacy.balance.metadata.compatibility)
        assertEquals(legacy.balance.opId, annotated.balance.opId)
    }

    @Test
    fun serviceMetadataMergesExplicitAnnotationsWithDerivedDefaults() {
        val service = AnnotatedLedgerService()
        assertEquals(
            OperationMetadata(
                idempotency = IdempotencyMode.Natural,
                dataClassification = DataClassification.Personal,
                confirmation = null,
                purpose = "Display account balance to caller",
                permission = null,
                principal = PrincipalKind.Anonymous,
                compatibility = OperationCompatibility(since = "1.0", stability = CompatibilityLevel.Stable),
            ),
            service.balance.metadata,
        )
        assertEquals(
            OperationMetadata(
                idempotency = IdempotencyMode.Keyed,
                dataClassification = DataClassification.Sensitive,
                confirmation = ConfirmationMode.Presence,
                purpose = "Execute an audited transfer",
                permission = "ledger.transfer",
                principal = PrincipalKind.Owner,
                compatibility = OperationCompatibility(
                    since = "1.0",
                    deprecatedSince = "1.4",
                    replacedBy = "acme.ledger/transferV2",
                    stability = CompatibilityLevel.Deprecated,
                ),
            ),
            service.transfer.metadata,
        )
        assertEquals(ConfirmationMode.Standard, service.audit.metadata.confirmation)
        assertEquals(PrincipalKind.Operator, service.audit.metadata.principal)
    }

    @Test
    fun metadataRoundTripsThroughJsonAndRejectsInvalidDeclarations() {
        val service = AnnotatedLedgerService()
        val encoded = json.encodeToString(OperationMetadata.serializer(), service.transfer.metadata)
        val decoded = json.decodeFromString(OperationMetadata.serializer(), encoded)
        assertEquals(service.transfer.metadata, decoded)

        assertFailsWith<IllegalArgumentException> {
            object : Service("acme.invalid") {
                val unsafe by post<LedgerQuery, LedgerReply>("/drop", effect = Effect.Destructive) mcp
                    McpExposure.Confirm contract OperationMetadata(confirmation = ConfirmationMode.None)
            }
        }
        assertFailsWith<IllegalArgumentException> { OperationMetadata(purpose = "   ") }
        assertFailsWith<IllegalArgumentException> { OperationMetadata(permission = "") }
        assertFailsWith<IllegalArgumentException> { OperationCompatibility(since = " ") }
    }
}
