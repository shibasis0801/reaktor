package dev.shibasis.reaktor.cloudflare.storage

import dev.shibasis.reaktor.cloudflare.PostgresDatabase
import dev.shibasis.reaktor.cloudflare.SqlRow
import dev.shibasis.reaktor.cloudflare.canonicalUuidOrNull
import dev.shibasis.reaktor.cloudflare.decode
import dev.shibasis.reaktor.cloudflare.handle
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.security.CommitAcceptance
import dev.shibasis.reaktor.security.CommitPublication
import dev.shibasis.reaktor.security.ConversationAuthority
import dev.shibasis.reaktor.security.DeviceRegistration
import dev.shibasis.reaktor.security.DirectoryCommit
import dev.shibasis.reaktor.security.DirectoryDevice
import dev.shibasis.reaktor.security.DirectoryGroupInfo
import dev.shibasis.reaktor.security.DirectoryKeyPackage
import dev.shibasis.reaktor.security.DirectoryLookup
import dev.shibasis.reaktor.security.DirectoryWelcome
import dev.shibasis.reaktor.security.PublishedKeyPackage
import dev.shibasis.reaktor.security.SecureDirectoryApi
import dev.shibasis.reaktor.service.contract.reject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

class DirectorySession(
    val database: PostgresDatabase,
    val tenantId: String,
    val appId: String,
    val userId: String,
    private val authorityProvider: (PostgresDatabase) -> ConversationAuthority,
) {
    val authority = authorityProvider(database)
    fun withDatabase(database: PostgresDatabase) = DirectorySession(database, tenantId, appId, userId, authorityProvider)
}

abstract class PostgresSecureDirectory : SecureDirectoryApi() {
    protected abstract suspend fun <T> authenticated(block: suspend DirectorySession.() -> T): T
    protected abstract suspend fun enroll(registration: DeviceRegistration): ByteArray
    protected abstract suspend fun announce(commit: DirectoryCommit, welcomes: List<DirectoryWelcome>)
    protected open suspend fun authorizeActivation(session: DirectorySession, publication: CommitPublication) = Unit
    protected open suspend fun activationReady(session: DirectorySession, conversationId: String): Boolean = true
    protected open suspend fun deviceRegistered(session: DirectorySession, deviceId: String) = Unit
    protected open suspend fun packagesPublished(session: DirectorySession) = Unit
    protected open suspend fun deviceRevoked(session: DirectorySession, deviceId: String) = Unit
    protected open suspend fun memberConversations(
        session: DirectorySession,
        conversationIds: Set<String>,
    ): Set<String> = coroutineScope {
        conversationIds.map { chatId ->
            async { if (session.authority.isMember(chatId, session.userId)) chatId else null }
        }.awaitAll().filterNotNull().toSet()
    }
    protected open suspend fun announce(session: DirectorySession, commit: DirectoryCommit, welcomes: List<DirectoryWelcome>) =
        announce(commit, welcomes)

    override val register = super.register.handle { registration ->
        authenticated {
            identifier(registration.deviceId)
            valid(registration.cipherSuite in 1..3)
            valid(registration.signatureKey.size == if (registration.cipherSuite == 2) 65 else 32)
            valid(registration.proof.size in 1..144)
            valid(registration.packages.size in 0..256)
            valid(registration.packages.map { it.reference }.toSet().size == registration.packages.size)
            valid(registration.packages.count { it.lastResort } <= 1)
            registration.packages.forEach { identifier(it.reference); valid(it.bytes.size in 1..1048576) }
            val existing = database.rawFirstOrNull("""
                SELECT user_id, encode(signature_key, 'base64') AS signature_key, capabilities, revoked_at
                FROM security_devices
                WHERE tenant_id = %V AND app_id = %V AND device_id = %V
            """.trimIndent(), tenantId, appId, registration.deviceId)
            if (existing != null) {
                val matches = existing.requireString("user_id") == userId &&
                    bytes(existing, "signature_key").contentEquals(registration.signatureKey) &&
                    existing.requireInt("capabilities") == registration.cipherSuite &&
                    existing.string("revoked_at") == null
                if (!matches) reject(409, "Device identity already exists")
            }
            val credential = enroll(registration)
            valid(credential.size in 1..32768)
            database.transaction {
                val row = rawFirstOrNull(
                    """
                    INSERT INTO security_devices (tenant_id, app_id, device_id, user_id, credential, signature_key, capabilities)
                    VALUES (%V, %V, %V, %V, decode(%V, 'base64'), decode(%V, 'base64'), %V)
                    ON CONFLICT (tenant_id, app_id, device_id) DO UPDATE
                    SET credential = EXCLUDED.credential, last_seen_at = now()
                    WHERE security_devices.user_id = EXCLUDED.user_id
                      AND security_devices.signature_key = EXCLUDED.signature_key
                      AND security_devices.capabilities = EXCLUDED.capabilities
                      AND security_devices.revoked_at IS NULL
                    RETURNING device_id
                    """.trimIndent(),
                    tenantId, appId, registration.deviceId, userId, Base64.encode(credential),
                    Base64.encode(registration.signatureKey), registration.cipherSuite,
                )
                if (row == null) reject(409, "Device identity already exists")
                storeKeyPackages(this, registration.deviceId, registration.packages)
            }
            if (existing == null) deviceRegistered(this, registration.deviceId)
            if (registration.packages.isNotEmpty()) packagesPublished(this)
            DirectoryDevice(registration.deviceId, userId, credential, registration.signatureKey, registration.cipherSuite)
        }
    }

    override val publishPackages = super.publishPackages.handle { publication ->
        authenticated {
            valid(publication.packages.size in 0..256)
            valid(publication.packages.map { it.reference }.toSet().size == publication.packages.size)
            valid(publication.packages.count { it.lastResort } <= 1)
            publication.packages.forEach { identifier(it.reference); valid(it.bytes.size in 1..1048576) }
            val count = database.transaction {
                ownDevice(this, publication.deviceId)
                storeKeyPackages(this, publication.deviceId, publication.packages)
                string("count", """
                    SELECT count(*)::text AS count FROM security_key_packages
                    WHERE tenant_id = %V AND app_id = %V AND device_id = %V AND claimed_at IS NULL
                """.trimIndent(), tenantId, appId, publication.deviceId)?.toInt() ?: 0
            }
            if (publication.packages.isNotEmpty()) packagesPublished(this)
            count
        }
    }

    override val devices = super.devices.handle { lookup -> authenticated { lookupDevices(lookup) } }

    override val claimPackages = super.claimPackages.handle { lookup ->
        authenticated {
            database.transaction {
                val session = this@authenticated.withDatabase(this)
                val found = session.lookupDevices(lookup)
                if (found.isEmpty()) return@transaction emptyList()
                val deviceIdsJson = json.encodeToString(found.map { it.deviceId })
                val rows = rawRows("""
                    WITH requested(device_id) AS (
                        SELECT jsonb_array_elements_text(%V::text::jsonb)
                    ),
                    picked AS (
                        SELECT kp.ref, kp.device_id
                        FROM requested r
                        CROSS JOIN LATERAL (
                            SELECT ref, device_id
                            FROM security_key_packages
                            WHERE tenant_id = %V AND app_id = %V
                              AND device_id = r.device_id
                              AND claimed_at IS NULL AND NOT last_resort
                            ORDER BY created_at DESC, ref DESC
                            LIMIT 1
                            FOR UPDATE SKIP LOCKED
                        ) kp
                    ),
                    claimed AS (
                        UPDATE security_key_packages kp
                        SET claimed_at = now(), claimed_for = %V::uuid
                        FROM picked
                        WHERE kp.tenant_id = %V AND kp.app_id = %V AND kp.ref = picked.ref
                        RETURNING kp.device_id, kp.ref, encode(kp.key_package, 'base64') AS bytes, kp.last_resort
                    ),
                    fallback AS (
                        SELECT kp.device_id, kp.ref, encode(kp.key_package, 'base64') AS bytes, kp.last_resort
                        FROM requested r
                        CROSS JOIN LATERAL (
                            SELECT device_id, ref, key_package, last_resort
                            FROM security_key_packages
                            WHERE tenant_id = %V AND app_id = %V
                              AND device_id = r.device_id
                              AND last_resort
                            ORDER BY created_at DESC, ref DESC
                            LIMIT 1
                        ) kp
                        WHERE r.device_id NOT IN (SELECT device_id FROM claimed)
                    )
                    SELECT device_id, ref, bytes, last_resort FROM claimed
                    UNION ALL
                    SELECT device_id, ref, bytes, last_resort FROM fallback
                """.trimIndent(), deviceIdsJson, tenantId, appId,
                    canonicalUuidOrNull(lookup.conversationId) ?: lookup.conversationId,
                    tenantId, appId, tenantId, appId)
                val byDevice = rows.associateBy { it.requireString("device_id") }
                found.map { device ->
                    val row = byDevice[device.deviceId] ?: reject(409, "A member device needs key packages")
                    DirectoryKeyPackage(device, row.requireString("ref"), bytes(row, "bytes"), row.requireBoolean("last_resort"))
                }
            }
        }
    }

    override val revoke = super.revoke.handle { deviceId ->
        authenticated {
            identifier(deviceId)
            database.transaction {
                ownDevice(this, deviceId)
                rawRows("""
                    UPDATE security_devices SET revoked_at = now(), revoke_reason = 'user'
                    WHERE tenant_id = %V AND app_id = %V AND device_id = %V AND user_id = %V
                """.trimIndent(), tenantId, appId, deviceId, userId)
                rawRows("""
                    DELETE FROM security_key_packages WHERE tenant_id = %V AND app_id = %V AND device_id = %V
                """.trimIndent(), tenantId, appId, deviceId)
                rawRows("""
                    UPDATE security_welcomes SET consumed_at = now()
                    WHERE tenant_id = %V AND app_id = %V AND device_id = %V AND consumed_at IS NULL
                """.trimIndent(), tenantId, appId, deviceId)
            }
            deviceRevoked(this, deviceId)
            Unit
        }
    }

    override val publishCommit = super.publishCommit.handle { publication ->
        authenticated {
            identifier(publication.conversationId)
            identifier(publication.senderDeviceId)
            valid(publication.epoch > 0 && publication.epoch < Long.MAX_VALUE)
            valid(publication.previousEpoch?.let { it >= 0 && publication.epoch == it + 1 } ?: (publication.epoch == 1L))
            valid(publication.commit.isNotEmpty() && publication.groupInfo.isNotEmpty())
            valid(publication.added.size <= 4096 && publication.removed.size <= 4096)
            valid(publication.added.intersect(publication.removed).isEmpty())
            (publication.added + publication.removed).forEach(::identifier)
            valid(publication.welcomes.size <= 4096)
            valid(publication.welcomes.map { it.id }.toSet().size == publication.welcomes.size)
            valid(publication.welcomes.map { it.deviceId }.toSet().size == publication.welcomes.size)
            valid(publication.commit.size.toLong() + publication.groupInfo.size + publication.welcomes.sumOf { it.bytes.size.toLong() } <= 16777216)
            publication.welcomes.forEach {
                identifier(it.id)
                valid(it.deviceId in publication.added && it.conversationId == publication.conversationId && it.epoch == publication.epoch && it.bytes.isNotEmpty())
            }
            var inserted = false
            var epochMembers = emptySet<String>()
            var nextRoster = emptySet<String>()
            val acceptance = database.transaction {
                if (rawFirstOrNull("SELECT id FROM chats WHERE id = %V::uuid AND deleted_at IS NULL FOR UPDATE",
                        canonicalUuidOrNull(publication.conversationId)) == null) reject(404, "Conversation not found")
                val session = this@authenticated.withDatabase(this)
                val members = session.authority.members(publication.conversationId)
                if (userId !in members) reject(403, "Conversation membership required")
                ownDevice(this, publication.senderDeviceId)
                val existing = rawFirstOrNull("""
                    SELECT sender_device_id, encode(commit, 'base64') AS bytes FROM security_commits
                    WHERE tenant_id = %V AND app_id = %V AND chat_id = %V AND epoch = %V
                """.trimIndent(), tenantId, appId, publication.conversationId, publication.epoch)
                if (existing != null && existing.requireString("sender_device_id") == publication.senderDeviceId &&
                    bytes(existing, "bytes").contentEquals(publication.commit)) return@transaction CommitAcceptance(true, publication.epoch)
                val previous = rawFirstOrNull("""
                    SELECT sc.epoch::text AS epoch, sc.roster::text AS roster FROM security_commits sc
                    WHERE sc.tenant_id = %V AND sc.app_id = %V AND sc.chat_id = %V ORDER BY sc.epoch DESC LIMIT 1
                """.trimIndent(), tenantId, appId, publication.conversationId)
                if (previous?.requireString("epoch")?.toLong() != publication.previousEpoch)
                    return@transaction CommitAcceptance(false, previous?.requireString("epoch")?.toLong())
                if (publication.previousEpoch == null) authorizeActivation(session, publication)
                val activeDevices = session.lookupDevices(
                    DirectoryLookup(publication.conversationId, members),
                    knownMembers = members,
                )
                val activeById = activeDevices.associateBy { it.deviceId }
                val active = activeById.keys
                valid(publication.senderDeviceId in active && active.containsAll(publication.added))
                valid((publication.added - publication.senderDeviceId).all { added -> publication.welcomes.any { it.deviceId == added } })
                val oldRoster = previous?.let { json.decodeFromString<Set<String>>(it.requireString("roster")) }.orEmpty()
                val selfResync = publication.previousEpoch != null && publication.added == setOf(publication.senderDeviceId) &&
                    publication.removed.isEmpty() && publication.welcomes.isEmpty() && publication.senderDeviceId in oldRoster
                valid(oldRoster.containsAll(publication.removed) && (selfResync || publication.added.intersect(oldRoster).isEmpty()))
                valid(publication.removed.none { it in active })
                nextRoster = oldRoster - publication.removed + publication.added
                valid(nextRoster.size in 1..4096 && publication.senderDeviceId in nextRoster)
                if (publication.previousEpoch == null) valid(nextRoster == active)
                val missingRoster = nextRoster - active
                val extraUsers = if (missingRoster.isEmpty()) {
                    emptySet()
                } else {
                    val rosterDevices = rawRows("""
                        SELECT device_id, user_id FROM security_devices WHERE tenant_id = %V AND app_id = %V
                        AND device_id IN (SELECT jsonb_array_elements_text(%V::text::jsonb))
                    """.trimIndent(), tenantId, appId, json.encodeToString(missingRoster.sorted()))
                    valid(rosterDevices.size == missingRoster.size)
                    rosterDevices.map { it.requireString("user_id") }.toSet()
                }
                epochMembers = nextRoster.mapNotNull { activeById[it]?.userId }.toSet() + extraUsers
                val updated = rawFirstOrNull("""
                    UPDATE chats SET e2ee_epoch = %V, e2ee_group_info = decode(%V, 'base64'), e2ee_since = COALESCE(e2ee_since, now())
                    WHERE id = %V::uuid AND deleted_at IS NULL AND e2ee_epoch IS NOT DISTINCT FROM %V::bigint
                    RETURNING e2ee_epoch::text AS epoch
                """.trimIndent(), publication.epoch.toString(), Base64.encode(publication.groupInfo), canonicalUuidOrNull(publication.conversationId),
                    publication.previousEpoch?.toString())
                if (updated == null) return@transaction CommitAcceptance(false, currentEpoch(this, publication.conversationId))
                rawRows("""
                    INSERT INTO security_commits (tenant_id, app_id, chat_id, epoch, commit, sender_device_id, added, removed, member_users, roster)
                    VALUES (%V, %V, %V, %V, decode(%V, 'base64'), %V, %V::text::jsonb, %V::text::jsonb, %V::text::jsonb, %V::text::jsonb)
                """.trimIndent(), tenantId, appId, publication.conversationId, publication.epoch.toString(),
                    Base64.encode(publication.commit), publication.senderDeviceId,
                    json.encodeToString(publication.added.sorted()), json.encodeToString(publication.removed.sorted()),
                    json.encodeToString(epochMembers.sorted()), json.encodeToString(nextRoster.sorted()))
                val affectedDevices = (publication.added + publication.removed).sorted()
                if (affectedDevices.isNotEmpty()) {
                    rawRows("""
                        UPDATE security_welcomes SET consumed_at = now()
                        WHERE tenant_id = %V AND app_id = %V AND chat_id = %V AND consumed_at IS NULL
                          AND device_id IN (SELECT jsonb_array_elements_text(%V::text::jsonb))
                    """.trimIndent(), tenantId, appId, publication.conversationId, json.encodeToString(affectedDevices))
                }
                if (publication.welcomes.isNotEmpty()) {
                    val payload = buildJsonArray {
                        publication.welcomes.forEach { welcome ->
                            addJsonObject {
                                put("id", welcome.id)
                                put("device_id", welcome.deviceId)
                                put("welcome", Base64.encode(welcome.bytes))
                            }
                        }
                    }.toString()
                    rawRows("""
                        INSERT INTO security_welcomes (tenant_id, app_id, id, device_id, chat_id, epoch, welcome)
                        SELECT %V, %V, w.id, w.device_id, %V::uuid, %V::bigint, decode(w.welcome, 'base64')
                        FROM jsonb_to_recordset(%V::text::jsonb) AS w(id text, device_id text, welcome text)
                    """.trimIndent(), tenantId, appId,
                        canonicalUuidOrNull(publication.conversationId) ?: publication.conversationId,
                        publication.epoch.toString(), payload)
                }
                inserted = true
                CommitAcceptance(true, publication.epoch)
            }
            if (inserted) announce(this, DirectoryCommit(publication.conversationId, publication.epoch,
                publication.commit, publication.senderDeviceId, publication.added, publication.removed, epochMembers, nextRoster),
                publication.welcomes.map { it.copy(members = epochMembers) })
            acceptance
        }
    }

    override val commits = super.commits.handle { cursor ->
        authenticated {
            member(cursor.conversationId)
            valid(cursor.afterEpoch >= -1)
            database.rawRows("""
                SELECT sc.epoch::text AS epoch, encode(sc.commit, 'base64') AS bytes, sc.sender_device_id,
                       sc.added::text AS added, sc.removed::text AS removed, sc.member_users::text AS member_users, sc.roster::text AS roster
                FROM security_commits sc WHERE sc.tenant_id = %V AND sc.app_id = %V AND sc.chat_id = %V AND sc.epoch > %V
                ORDER BY sc.epoch ASC LIMIT 512
            """.trimIndent(), tenantId, appId, cursor.conversationId, cursor.afterEpoch.toString()).map {
                DirectoryCommit(cursor.conversationId, it.requireString("epoch").toLong(), bytes(it, "bytes"),
                    it.requireString("sender_device_id"), json.decodeFromString<Set<String>>(it.requireString("added")),
                    json.decodeFromString<Set<String>>(it.requireString("removed")),
                    json.decodeFromString<Set<String>>(it.requireString("member_users")),
                    json.decodeFromString<Set<String>>(it.requireString("roster")))
            }
        }
    }

    override val groupInfo = super.groupInfo.handle { conversationId ->
        authenticated {
            member(conversationId)
            val row = database.rawFirstOrNull("""
                SELECT c.e2ee_epoch::text AS epoch, encode(c.e2ee_group_info, 'base64') AS bytes,
                       s.member_users::text AS member_users, s.roster::text AS roster
                FROM chats c LEFT JOIN security_commits s ON s.chat_id = c.id AND s.epoch = c.e2ee_epoch
                  AND s.tenant_id = %V AND s.app_id = %V
                WHERE c.id = %V::uuid AND c.deleted_at IS NULL
            """.trimIndent(), tenantId, appId, canonicalUuidOrNull(conversationId)) ?: reject(404, "Conversation not found")
            DirectoryGroupInfo(row.string("epoch")?.toLong(), row.string("bytes")?.let(Base64.Mime::decode),
                row.string("member_users")?.let { json.decodeFromString<Set<String>>(it) }.orEmpty(),
                row.string("roster")?.let { json.decodeFromString<Set<String>>(it) }.orEmpty(),
                activationReady(this, conversationId))
        }
    }

    override val welcomes = super.welcomes.handle { deviceId ->
        authenticated {
            ownDevice(database, deviceId, lock = false)
            val rows = database.rawRows("""
                SELECT w.id, w.chat_id, w.epoch::text AS epoch, encode(w.welcome, 'base64') AS bytes,
                       s.member_users::text AS member_users
                FROM security_welcomes w JOIN security_commits s
                  ON s.tenant_id = w.tenant_id AND s.app_id = w.app_id AND s.chat_id = w.chat_id AND s.epoch = w.epoch
                WHERE w.tenant_id = %V AND w.app_id = %V AND w.device_id = %V AND w.consumed_at IS NULL
                ORDER BY w.created_at, w.id LIMIT 512
            """.trimIndent(), tenantId, appId, deviceId)
            val distinctChatIds = rows.mapTo(linkedSetOf()) { it.requireString("chat_id") }
            val allowedChats = if (distinctChatIds.isEmpty()) emptySet() else memberConversations(this, distinctChatIds)
            rows.mapNotNull { row ->
                val chatId = row.requireString("chat_id")
                if (chatId !in allowedChats) null else DirectoryWelcome(
                    row.requireString("id"), deviceId, chatId, row.requireString("epoch").toLong(),
                    bytes(row, "bytes"), json.decodeFromString<Set<String>>(row.requireString("member_users")),
                )
            }
        }
    }

    override val consumeWelcomes = super.consumeWelcomes.handle { consumption ->
        authenticated {
            valid(consumption.ids.size in 1..512)
            consumption.ids.forEach(::identifier)
            database.transaction {
                ownDevice(this, consumption.deviceId)
                rawRows("""
                    UPDATE security_welcomes SET consumed_at = now()
                    WHERE tenant_id = %V AND app_id = %V AND device_id = %V
                    AND id IN (SELECT jsonb_array_elements_text(%V::text::jsonb))
                """.trimIndent(), tenantId, appId, consumption.deviceId, json.encodeToString(consumption.ids.sorted()))
            }
            Unit
        }
    }

    private suspend fun DirectorySession.storeKeyPackages(
        db: PostgresDatabase,
        deviceId: String,
        packages: List<PublishedKeyPackage>,
    ) {
        if (packages.isEmpty()) return
        val existingCount = db.string(
            "count",
            """
            SELECT count(*)::text AS count FROM security_key_packages
            WHERE tenant_id = %V AND app_id = %V AND device_id = %V AND claimed_at IS NULL
            """.trimIndent(),
            tenantId, appId, deviceId,
        )?.toInt() ?: 0
        valid(existingCount + packages.size <= 4096)
        packages.firstOrNull { it.lastResort }?.let { lastResort ->
            db.rawRows(
                """
                DELETE FROM security_key_packages WHERE tenant_id = %V AND app_id = %V
                AND device_id = %V AND last_resort AND ref <> %V
                """.trimIndent(),
                tenantId, appId, deviceId, lastResort.reference,
            )
        }
        val payload = buildJsonArray {
            packages.forEach { keyPackage ->
                addJsonObject {
                    put("ref", keyPackage.reference)
                    put("key_package", Base64.encode(keyPackage.bytes))
                    put("last_resort", keyPackage.lastResort)
                }
            }
        }.toString()
        val inserted = db.rawRows(
            """
            INSERT INTO security_key_packages (tenant_id, app_id, device_id, ref, key_package, last_resort)
            SELECT %V, %V, %V, p.ref, decode(p.key_package, 'base64'), p.last_resort
            FROM jsonb_to_recordset(%V::text::jsonb) AS p(ref text, key_package text, last_resort boolean)
            ON CONFLICT (tenant_id, app_id, ref) DO UPDATE SET ref = EXCLUDED.ref
            WHERE security_key_packages.device_id = EXCLUDED.device_id
              AND security_key_packages.key_package = EXCLUDED.key_package
              AND security_key_packages.last_resort = EXCLUDED.last_resort
            RETURNING ref
            """.trimIndent(),
            tenantId, appId, deviceId, payload,
        )
        if (inserted.size != packages.size) reject(409, "Key package reference already exists")
    }

    private suspend fun DirectorySession.lookupDevices(
        lookup: DirectoryLookup,
        knownMembers: Set<String>? = null,
    ): List<DirectoryDevice> {
        identifier(lookup.conversationId)
        valid(lookup.userIds.size <= 4096 && lookup.deviceIds.size <= 4096)
        lookup.userIds.forEach(::identifier)
        lookup.deviceIds.forEach(::identifier)
        val members = knownMembers ?: authority.members(lookup.conversationId).also { found ->
            if (userId !in found) reject(403, "Conversation membership required")
        }
        if (!members.containsAll(lookup.userIds)) reject(403, "Users must belong to the conversation")
        val users = lookup.userIds.ifEmpty { members }
        valid(users.size in 1..4096)
        val chatUuid = canonicalUuidOrNull(lookup.conversationId) ?: reject(400, "Invalid security directory request")
        val eligibility = """
            (
                EXISTS (
                    SELECT 1 FROM security_key_packages kp
                    WHERE kp.tenant_id = d.tenant_id AND kp.app_id = d.app_id
                      AND kp.device_id = d.device_id AND (kp.claimed_at IS NULL OR kp.last_resort)
                )
                OR d.device_id IN (
                    SELECT jsonb_array_elements_text(sc.roster)
                    FROM chats c
                    JOIN security_commits sc ON sc.tenant_id = d.tenant_id AND sc.app_id = d.app_id
                      AND sc.chat_id = c.id AND sc.epoch = c.e2ee_epoch
                    WHERE c.id = %V::uuid AND c.deleted_at IS NULL
                )
            )
        """.trimIndent()
        val rows = if (lookup.deviceIds.isEmpty()) {
            database.rawRows("""
                SELECT d.device_id, d.user_id, encode(d.credential, 'base64') AS credential,
                       encode(d.signature_key, 'base64') AS signature_key, d.capabilities
                FROM security_devices d WHERE d.tenant_id = %V AND d.app_id = %V AND d.revoked_at IS NULL
                  AND d.user_id IN (SELECT jsonb_array_elements_text(%V::text::jsonb))
                  AND $eligibility
                ORDER BY d.user_id, d.device_id LIMIT 4097
            """.trimIndent(), tenantId, appId, json.encodeToString(users.sorted()), chatUuid)
        } else {
            database.rawRows("""
                SELECT d.device_id, d.user_id, encode(d.credential, 'base64') AS credential,
                       encode(d.signature_key, 'base64') AS signature_key, d.capabilities
                FROM security_devices d WHERE d.tenant_id = %V AND d.app_id = %V AND d.revoked_at IS NULL
                  AND d.user_id IN (SELECT jsonb_array_elements_text(%V::text::jsonb))
                  AND d.device_id IN (SELECT jsonb_array_elements_text(%V::text::jsonb))
                  AND $eligibility
                ORDER BY d.user_id, d.device_id LIMIT 4097
            """.trimIndent(), tenantId, appId, json.encodeToString(users.sorted()), json.encodeToString(lookup.deviceIds.sorted()), chatUuid)
        }
        valid(rows.size <= 4096)
        return rows.map { DirectoryDevice(it.requireString("device_id"), it.requireString("user_id"),
            bytes(it, "credential"), bytes(it, "signature_key"), it.requireInt("capabilities")) }
    }

    private suspend fun DirectorySession.member(conversationId: String) {
        identifier(conversationId)
        if (!authority.isMember(conversationId, userId)) reject(403, "Conversation membership required")
    }

    private suspend fun DirectorySession.ownDevice(db: PostgresDatabase, deviceId: String, lock: Boolean = true) {
        identifier(deviceId)
        val clause = if (lock) "FOR UPDATE" else ""
        if (db.rawFirstOrNull("""
            SELECT device_id FROM security_devices WHERE tenant_id = %V AND app_id = %V
            AND device_id = %V AND user_id = %V AND revoked_at IS NULL $clause
        """.trimIndent(), tenantId, appId, deviceId, userId) == null) reject(403, "Active device ownership required")
        if (lock) {
            db.rawRows("""
                UPDATE security_devices SET last_seen_at = now()
                WHERE tenant_id = %V AND app_id = %V AND device_id = %V AND user_id = %V
                  AND (last_seen_at IS NULL OR last_seen_at < now() - interval '1 hour')
            """.trimIndent(), tenantId, appId, deviceId, userId)
        }
    }

    private suspend fun currentEpoch(database: PostgresDatabase, conversationId: String): Long? =
        database.string("epoch", "SELECT e2ee_epoch::text AS epoch FROM chats WHERE id = %V::uuid", canonicalUuidOrNull(conversationId))?.toLong()

    private fun bytes(row: SqlRow, column: String): ByteArray = Base64.Mime.decode(row.requireString(column))
    private fun identifier(value: String) = valid(value.isNotEmpty() && value.length <= 4096 && value.all { it.code in 0x21..0x7e })
    private fun valid(condition: Boolean) { if (!condition) reject(400, "Invalid security directory request") }
}
