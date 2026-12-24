package dev.shibasis.reaktor.cloud.database.heimdall

import dev.shibasis.reaktor.cloud.database.Bind

private const val UNREVOKED = "revoked_at IS NULL"
private const val STILL_LIVE = "expires_at > CURRENT_TIMESTAMP"

/**
 * The typed statements behind every change to an app's access catalog: its roles, its permissions and the links
 * between them. The catalogs live beside the typed write contract so the headless kernel, the desktop and the auth
 * server share them.
 */
object CatalogWrites {
    fun createRole(id: String, app: String, name: String, data: String): AuthWrite =
        AuthWrite.inserting(
            AuthWriteKind.CreateRole,
            listOf(
                "id" to Bind.uuid(id),
                "app_id" to Bind.uuid(app),
                "name" to Bind.text(name),
                "data" to Bind.json(data),
            ),
        )

    fun updateRole(role: String, data: String): AuthWrite =
        AuthWrite.of(
            AuthWriteKind.UpdateRole,
            "UPDATE heimdall.role SET data = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
            Bind.json(data),
            Bind.uuid(role),
        )

    fun deleteRole(role: String): AuthWrite =
        AuthWrite.of(AuthWriteKind.DeleteRole, "DELETE FROM heimdall.role WHERE id = ?", Bind.uuid(role))

    fun createPermission(id: String, app: String, name: String): AuthWrite =
        AuthWrite.inserting(
            AuthWriteKind.CreatePermission,
            listOf("id" to Bind.uuid(id), "app_id" to Bind.uuid(app), "name" to Bind.text(name), emptyData),
        )

    fun deletePermission(permission: String): AuthWrite =
        AuthWrite.of(
            AuthWriteKind.DeletePermission,
            "DELETE FROM heimdall.permission WHERE id = ?",
            Bind.uuid(permission),
        )

    fun linkPermission(id: String, role: String, permission: String): AuthWrite =
        AuthWrite.inserting(
            AuthWriteKind.LinkPermission,
            listOf(
                "id" to Bind.uuid(id),
                "role_id" to Bind.uuid(role),
                "permission_id" to Bind.uuid(permission),
                emptyData,
            ),
        )

    fun unlinkPermission(link: String): AuthWrite = unlink("id", link)

    fun unlinkRole(role: String): AuthWrite = unlink("role_id", role)

    fun unlinkPermissionFromEveryRole(permission: String): AuthWrite = unlink("permission_id", permission)

    private fun unlink(column: String, id: String): AuthWrite =
        AuthWrite.of(
            AuthWriteKind.UnlinkPermission,
            "DELETE FROM heimdall.role_permissions WHERE $column = ?",
            Bind.uuid(id),
        )
}

/** The typed statements that give principals roles and take them away. */
object GrantWrites {
    fun assignRole(id: String, principal: String, role: String, tenant: String? = null, context: String? = null) =
        AuthWrite.inserting(
            AuthWriteKind.AssignRole,
            listOfNotNull(
                "id" to Bind.uuid(id),
                "principal_id" to Bind.uuid(principal),
                "role_id" to Bind.uuid(role),
                tenant?.let { "tenant_id" to Bind.uuid(it) },
                context?.let { "context_id" to Bind.uuid(it) },
                emptyData,
            ),
        )

    fun revokeGrant(grant: String): AuthWrite = revoke("id", grant)

    fun revokeRoleFromEveryone(role: String): AuthWrite = revoke("role_id", role)

    private fun revoke(column: String, id: String): AuthWrite =
        AuthWrite.of(AuthWriteKind.RevokeRole, "DELETE FROM heimdall.principal_role WHERE $column = ?", Bind.uuid(id))
}

/** The typed statements that end sessions, mint and revoke personal access tokens and rotate service secrets. */
object CredentialWrites {
    /** Revokes the session's refresh tokens and ends the session, so neither can be used again. */
    fun endSession(session: String): List<AuthWrite> =
        listOf(
            AuthWrite.of(
                AuthWriteKind.RevokeRefresh,
                "UPDATE heimdall.refresh_token SET revoked_at = CURRENT_TIMESTAMP WHERE session_id = ? AND $UNREVOKED",
                Bind.uuid(session),
            ),
            AuthWrite.of(
                AuthWriteKind.EndSession,
                "UPDATE heimdall.session SET expires_at = CURRENT_TIMESTAMP WHERE id = ? AND $STILL_LIVE",
                Bind.uuid(session),
            ),
        )

    /** Revokes every live refresh token and ends every live session of [principals]. */
    fun endSessions(principals: List<String>): List<AuthWrite> {
        val ids = principals.distinct()
        require(ids.isNotEmpty()) { "Name the principals whose sessions end" }
        val marks = ids.joinToString { "?" }
        val values = ids.map(Bind::uuid).toTypedArray()
        return listOf(
            AuthWrite.of(
                AuthWriteKind.RevokeRefresh,
                "UPDATE heimdall.refresh_token SET revoked_at = CURRENT_TIMESTAMP " +
                    "WHERE principal_id IN ($marks) AND $UNREVOKED",
                *values,
            ),
            AuthWrite.of(
                AuthWriteKind.EndSession,
                "UPDATE heimdall.session SET expires_at = CURRENT_TIMESTAMP " +
                    "WHERE principal_id IN ($marks) AND $STILL_LIVE",
                *values,
            ),
        )
    }

    fun mintToken(token: TokenRecord): AuthWrite =
        AuthWrite.inserting(
            AuthWriteKind.MintToken,
            listOf(
                "id" to Bind.uuid(token.id),
                "principal_id" to Bind.uuid(token.principal),
                "app_id" to Bind.uuid(token.app),
                "name" to Bind.text(token.name),
                "token_hash" to Bind.text(token.hash),
                "scopes" to Bind.text(jsonNames(token.scopes)),
                "allowed_audiences" to Bind.text(jsonNames(token.audiences)),
                "expires_at" to Bind.timestamp(token.expiresAt),
                "data" to Bind.json(token.data),
            ),
        )

    fun revokeToken(token: String): AuthWrite =
        AuthWrite.of(
            AuthWriteKind.RevokeToken,
            "UPDATE heimdall.personal_access_token SET revoked_at = CURRENT_TIMESTAMP WHERE id = ? AND $UNREVOKED",
            Bind.uuid(token),
        )

    /** Replaces a service account's secret hash, only while the account still authenticates with a secret. */
    fun rotateSecret(service: String, hash: String, method: String): AuthWrite =
        AuthWrite.of(
            AuthWriteKind.RotateSecret,
            "UPDATE heimdall.service_account SET secret_hash = ?, updated_at = CURRENT_TIMESTAMP " +
                "WHERE id = ? AND auth_method = ?",
            Bind.text(hash),
            Bind.uuid(service),
            Bind.text(method),
        )
}
