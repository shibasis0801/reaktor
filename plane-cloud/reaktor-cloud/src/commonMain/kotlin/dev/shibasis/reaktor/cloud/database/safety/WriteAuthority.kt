package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthDecision
import dev.shibasis.reaktor.auth.kernel.LocalAuthorizer
import dev.shibasis.reaktor.auth.kernel.permits

/**
 * Who may run a write whose producer names the authorities it needs. A production write needs a verified Reaktor
 * identity holding every one of them, granted outright or as superadmin granted in its own tenant, within its
 * credential's ceiling and never through delegation; wildcard reads never stand in for a write. Outside production the
 * admitted write still names the person or seat that asked for it.
 */
object WriteAuthority {
    /** Why [context] may not run a write needing [authorities] in [environment], or null when it may. */
    fun refusal(context: AuthContext?, authorities: Set<String>, environment: WriteEnvironment): String? {
        if (environment != WriteEnvironment.Production) return null
        val caller = context ?: return "Sign in to Reaktor before a production write"
        if (authorities.isEmpty()) return "A production write names the authority it needs"
        val missing = authorities.filterNot { LocalAuthorizer.authorize(caller, permits(it)) is AuthDecision.Allow }
        return missing.sorted().takeIf { it.isNotEmpty() }?.let {
            "This write needs ${it.joinToString()} or superadmin in this tenant, and this account holds neither"
        }
    }
}
