// Generated from spec/gate.spec.json by spec/gen_spec.py.
package dev.shibasis.reaktor.tooling.mcp.door

import kotlinx.serialization.Serializable

@Serializable
enum class SeatMode {
    FullAccess,
    Guarded,
    OrganizationPolicy,
    ReadOnly,
}

@Serializable
enum class ProductionAction {
    Ordinary,
    AppStoreRelease,
    PlayStoreRelease,
    IrreversibleDatabaseMutation,
    IrreversibleDatabaseDelete,
    StoreRelease,
    ProductionDeployment,
    CriticalIdentityOrBilling,
    ProductionDatabaseWrite,
}

enum class CallerProofKind {
    UnsignedAgent,
    LocalUserClick,
    DesktopTouchId,
    MobileBiometric,
}

enum class ApprovalEvent {
    Approve,
    Use,
    Deny,
    Expire,
}
