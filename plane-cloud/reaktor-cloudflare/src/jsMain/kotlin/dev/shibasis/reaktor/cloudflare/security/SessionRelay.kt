package dev.shibasis.reaktor.cloudflare.security

import dev.shibasis.reaktor.cloudflare.CloudflareRouteContext
import dev.shibasis.reaktor.cloudflare.Hono
import dev.shibasis.reaktor.cloudflare.post
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val DEFAULT_REFRESH_MAX_AGE_SECONDS: Int = 30 * 24 * 60 * 60
const val DEFAULT_AUTH_MAX_BODY_BYTES: Int = 64 * 1024

val SessionJsonHeaders: Map<String, String> = mapOf(
    "content-type" to "application/json",
    "cache-control" to "no-store",
)

data class AuthRelayAnswer(
    val status: Int,
    val body: JsonObject?,
) {
    fun accessToken(): String? {
        val tokens = body?.get("tokenSet") as? JsonObject
        return tokens?.nonBlankText("accessToken") ?: body?.nonBlankText("accessToken")
    }

    fun refreshToken(): String? {
        val tokens = body?.get("tokenSet") as? JsonObject
        return tokens?.nonBlankText("refreshToken") ?: body?.nonBlankText("refreshToken")
    }

    fun message(): String? = body?.nonBlankText("message")
}

sealed interface SessionRelayAdmission {
    data class Accepted(
        val body: JsonObject,
        val extraCookies: List<String> = emptyList(),
    ) : SessionRelayAdmission

    data class Rejected(
        val status: Int,
        val type: String,
        val message: String? = null,
        val clearCookies: Boolean = true,
    ) : SessionRelayAdmission
}

data class SessionRelayConfig(
    val homeHost: String,
    val serviceBinding: String,
    val userAgent: String,
    val refreshCookieName: String,
    val errorPrefix: String,
    val strictHostMatch: Boolean = true,
    val refreshMaxAgeSeconds: Int = DEFAULT_REFRESH_MAX_AGE_SECONDS,
    val maxBodyBytes: Int = DEFAULT_AUTH_MAX_BODY_BYTES,
    val crossSiteSignInMessage: String? = null,
    val crossSiteSignOutMessage: String? = null,
    val malformedType: String = "$errorPrefix.MalformedRequest",
    val malformedMessage: String? = null,
    val noRefreshType: String = "$errorPrefix.NoRefreshToken",
    val noRefreshMessage: String? = null,
    val refusedDefaultMessage: String? = null,
    val extraClearCookies: () -> List<String> = { emptyList() },
    val buildSignInPayload: (JsonObject) -> JsonObject,
    val onSignOut: (suspend CloudflareRouteContext.() -> Unit)? = null,
    val admit: suspend CloudflareRouteContext.(accessToken: String?, signInRequest: JsonObject?) -> SessionRelayAdmission,
) {
    fun refreshCookie(token: String): String =
        "$refreshCookieName=$token; Path=/; Max-Age=$refreshMaxAgeSeconds; Secure; HttpOnly; SameSite=Strict"

    fun clearedRefreshCookie(): String =
        "$refreshCookieName=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict"

    fun allClearCookies(): List<String> = listOf(clearedRefreshCookie()) + extraClearCookies()
}

fun CloudflareRouteContext.readCookie(name: String): String? =
    request.headers["cookie"]
        ?.split(";")
        ?.map { it.trim() }
        ?.firstOrNull { it.startsWith("$name=") }
        ?.substringAfter("=")
        ?.takeIf { it.isNotEmpty() }

fun CloudflareRouteContext.isSameSite(homeHost: String, strictHostMatch: Boolean = true): Boolean {
    if (strictHostMatch) {
        val rawUrl = request.url
        val host = runCatching { js("new URL(rawUrl).hostname").unsafeCast<String>() }.getOrDefault("")
        if (host != homeHost) return false
        val origin = request.headers["origin"]
        if (origin != null) return origin == "https://$homeHost"
        return request.headers["sec-fetch-site"] == "same-origin"
    }
    return request.headers["sec-fetch-site"] == "same-origin" ||
        request.headers["origin"] == "https://$homeHost"
}

fun workerCookieResponse(
    body: String?,
    status: Int = 200,
    headers: Map<String, String> = SessionJsonHeaders,
    cookies: List<String> = emptyList(),
): Any {
    val outgoing: dynamic = js("new Headers()")
    headers.forEach { (name, value) -> outgoing.set(name, value) }
    cookies.forEach { outgoing.append("set-cookie", it) }
    return js("new Response(body, { status: status, headers: outgoing })").unsafeCast<Any>()
}

fun workerProblemResponse(
    status: Int,
    type: String,
    message: String? = null,
    cookies: List<String> = emptyList(),
): Any = workerCookieResponse(
    body = buildJsonObject {
        put("type", type)
        message?.let { put("message", it) }
    }.toString(),
    status = status,
    headers = SessionJsonHeaders,
    cookies = cookies,
)

suspend fun CloudflareRouteContext.postAuthRelay(
    serviceBinding: String,
    path: String,
    body: JsonObject,
    userAgent: String,
): AuthRelayAnswer {
    val response = cloudflare.requireService(serviceBinding).fetch(
        "http://app-server$path",
        "POST",
        body.toString(),
        mapOf(
            "accept" to "application/json",
            "content-type" to "application/json",
            "user-agent" to userAgent,
        ),
    )
    val text = response.text()
    return AuthRelayAnswer(
        status = response.status,
        body = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull(),
    )
}

fun Hono.installSessionRelay(config: SessionRelayConfig): Hono = this
    .post("/auth/sign-in", RouteGate.Public("Signing in starts without a session")) {
        if (!isSameSite(config.homeHost, config.strictHostMatch)) {
            return@post workerProblemResponse(403, "${config.errorPrefix}.CrossSite", config.crossSiteSignInMessage)
        }
        val asked = runCatchingCancellable {
            Json.parseToJsonElement(request.text(config.maxBodyBytes)).jsonObject
        }.getOrNull() ?: return@post workerProblemResponse(400, config.malformedType, config.malformedMessage)
        val answer = postAuthRelay(
            serviceBinding = config.serviceBinding,
            path = "/auth/sign-in",
            body = config.buildSignInPayload(asked),
            userAgent = config.userAgent,
        )
        relayAuthAnswer(config, answer, asked)
    }
    .post("/auth/session/refresh", RouteGate.Public("A refresh carries its own cookie")) {
        if (!isSameSite(config.homeHost, config.strictHostMatch)) {
            return@post workerProblemResponse(403, "${config.errorPrefix}.CrossSite", config.crossSiteSignInMessage)
        }
        val token = readCookie(config.refreshCookieName)
            ?: return@post workerProblemResponse(401, config.noRefreshType, config.noRefreshMessage)
        val answer = postAuthRelay(
            serviceBinding = config.serviceBinding,
            path = "/auth/session/refresh",
            body = buildJsonObject { put("refreshToken", token) },
            userAgent = config.userAgent,
        )
        relayAuthAnswer(config, answer, signInRequest = null)
    }
    .post("/auth/session/logout", RouteGate.Public("Signing out needs no session")) {
        if (!isSameSite(config.homeHost, config.strictHostMatch)) {
            return@post workerProblemResponse(403, "${config.errorPrefix}.CrossSite", config.crossSiteSignOutMessage)
        }
        readCookie(config.refreshCookieName)?.let { token ->
            runCatchingCancellable {
                postAuthRelay(
                    serviceBinding = config.serviceBinding,
                    path = "/auth/session/logout",
                    body = buildJsonObject { put("refreshToken", token) },
                    userAgent = config.userAgent,
                )
            }
        }
        config.onSignOut?.let { hook -> runCatchingCancellable { hook(this) } }
        workerCookieResponse("""{"ok":true}""", 200, SessionJsonHeaders, config.allClearCookies())
    }

private suspend fun CloudflareRouteContext.relayAuthAnswer(
    config: SessionRelayConfig,
    answer: AuthRelayAnswer,
    signInRequest: JsonObject?,
): Any {
    if (answer.status !in 200..299 || answer.body == null) {
        val status = if (answer.status in 200..299) 502 else answer.status
        return workerProblemResponse(
            status = status,
            type = "${config.errorPrefix}.Refused",
            message = answer.message() ?: config.refusedDefaultMessage,
            cookies = config.allClearCookies(),
        )
    }
    val access = answer.accessToken()
    val refresh = answer.refreshToken()
    return when (val admission = config.admit(this, access, signInRequest)) {
        is SessionRelayAdmission.Rejected -> workerProblemResponse(
            status = admission.status,
            type = admission.type,
            message = admission.message,
            cookies = if (admission.clearCookies) config.allClearCookies() else emptyList(),
        )

        is SessionRelayAdmission.Accepted -> workerCookieResponse(
            body = admission.body.toString(),
            status = 200,
            headers = SessionJsonHeaders,
            cookies = listOfNotNull(refresh?.let(config::refreshCookie)) + admission.extraCookies,
        )
    }
}

private fun JsonObject.nonBlankText(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
