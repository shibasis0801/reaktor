package dev.shibasis.reaktor.cloudflare.storage

import dev.shibasis.reaktor.cloudflare.Hono
import dev.shibasis.reaktor.cloudflare.get
import dev.shibasis.reaktor.cloudflare.post
import dev.shibasis.reaktor.cloudflare.security.WorkerAuthService
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.sync.SyncPush
import dev.shibasis.reaktor.db.sync.SyncPushed
import kotlinx.serialization.json.Json

/**
 * `POST /sync/push` and `GET /sync/pull` for `reaktor-db`'s sync, over [D1SyncLog], for the account
 * [accounts] says the bearer token belongs to. No token, or one that names no session, is a 401.
 */
fun Hono.sync(accounts: WorkerAuthService, database: String): Hono =
    post("/sync/push", accounts.signedIn) {
        val account = requireNotNull(caller).principal.id
        val push = runCatchingCancellable {
            syncJson.decodeFromString(SyncPush.serializer(), request.text(MAX_PUSH_BYTES))
        }.getOrNull() ?: return@post text("Not a sync push", status = 400)
        val stored = try {
            D1SyncLog(cloudflare.requireD1(database)).push(account, push.ops)
        } catch (refused: IllegalArgumentException) {
            return@post text(refused.message ?: "Refused", status = 400)
        }
        json(SyncPushed(stored))
    }.get("/sync/pull", accounts.signedIn) {
        val account = requireNotNull(caller).principal.id
        val limit = query("limit")?.toIntOrNull() ?: D1SyncLog.MAX_PULL
        json(D1SyncLog(cloudflare.requireD1(database)).pull(account, query("after"), limit))
    }

// The most a push can be: every op at its largest value, with room for the JSON around them.
private const val MAX_PUSH_BYTES = D1SyncLog.MAX_PUSH * (D1SyncLog.MAX_VALUE + 2 * D1SyncLog.MAX_KEY)

private val syncJson = Json { ignoreUnknownKeys = true }
