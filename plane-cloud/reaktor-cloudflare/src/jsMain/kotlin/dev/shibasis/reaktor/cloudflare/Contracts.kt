package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.auth.graph.RouteKind
import dev.shibasis.reaktor.cloudflare.runtime.requestContext
import dev.shibasis.reaktor.cloudflare.runtime.toHonoRoute
import dev.shibasis.reaktor.cloudflare.runtime.toStringMap
import dev.shibasis.reaktor.cloudflare.security.marked
import dev.shibasis.reaktor.cloudflare.security.served
import dev.shibasis.reaktor.cloudflare.storage.CloudflareWorkerRequest
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.graph.ContractRole
import dev.shibasis.reaktor.graph.contracts
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.tree
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.HttpLink
import dev.shibasis.reaktor.service.contract.Inbound
import dev.shibasis.reaktor.service.contract.Route
import dev.shibasis.reaktor.service.contract.Served
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.promise
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.js.Promise

fun Hono.mount(served: Served<*>, island: String? = null): Hono = mount(served.calls.map { Mounted(served, it, island) })

fun Hono.mount(graph: Graph, except: Set<String> = emptySet()): Hono = mount(
    graph.tree().flatMap { sub ->
        val island = sub.label.ifBlank { graph.label.ifBlank { null } }
        sub.contracts().filter { it.role == ContractRole.Server && it.api.id !in except }.flatMap { node ->
            val served = requireNotNull(node.served)
            served.calls.map { Mounted(served, it, island) }
        }
    },
)

private class Mounted(val served: Served<*>, val call: Call<*, *>, val island: String?)

private fun Hono.mount(routes: List<Mounted>): Hono = apply {
    routes.sortedWith(compareBy<Mounted>({ it.call.binding.specificity }, { it.served.service.id })).forEach { route ->
        val respond: (HonoContext) -> dynamic = { context -> route.served.respond(route.call, context, route.island) }
        on(route.call.binding.method.name, route.call.binding.path.toHonoRoute(), respond.marked(RouteKind.Contract))
    }
}

private val Route.specificity: String get() = path.split('/').joinToString("") { if (it.startsWith('{')) "1" else "0" }

fun Graph.toHono(): Hono = Hono().mount(this)

fun Hono.fallback(served: Served<*>, call: Call<*, *>): Hono {
    val respond: (HonoContext) -> dynamic = { context -> served.respond(call, context, null) }
    return on(call.binding.method.name, "/*", respond.marked(RouteKind.Contract))
}

fun Served<*>.answers(request: CloudflareWorkerRequest): Boolean =
    request.httpMethod?.let { find(it, request.path) } != null

suspend fun Served<*>.respond(request: CloudflareWorkerRequest, attributes: Map<String, Any?> = emptyMap()): Any {
    val method = request.httpMethod ?: return workerResponse("", 405)
    val outbound = dispatch(method, request.path, Inbound(query = request.queries, headers = request.headers, body = request.text().ifEmpty { null }, attributes = attributes))
    return workerResponse(outbound.body, outbound.status, outbound.headers)
}

suspend fun CloudflareContext.waitUntil(what: String, work: suspend () -> Unit): Promise<Unit> =
    workerPromise(currentCoroutineContext()) {
        runCatchingCancellable { work() }.onFailure { console.error("$what failed:", it) }
        Unit
    }.also { runCatching { waitUntil(it.unsafeCast<Promise<Any?>>()) } }

fun bindingLink(binding: String, baseUrl: String = "https://$binding.binding"): HttpLink = HttpLink(baseUrl, bindingHttpClient(binding))

fun durableObjectLink(namespace: String, name: String): HttpLink = HttpLink(durableObjectUrl(name), durableObjectHttpClient(namespace))

val Exchange<*, *>.cloudflareOrNull: CloudflareContext? get() = attributes[CloudflareContextAttribute] as? CloudflareContext

val Exchange<*, *>.cloudflare: CloudflareContext
    get() = cloudflareOrNull ?: error("${subject} did not arrive through a Cloudflare adapter, so it has no Cloudflare context")

operator fun <T : Any> Exchange<*, *>.get(binding: Binding<T>): T = cloudflare[binding]

private fun Served<*>.respond(call: Call<*, *>, context: HonoContext, island: String?) = workerPromise(requestContext(context.req.raw)) {
    val method = context.req.raw.method?.toString()?.uppercase()
    val body = if (method == "GET" || method == "HEAD") null else context.req.text().await().ifEmpty { null }
    val attributes = buildMap<String, Any?> {
        put(CloudflareContextAttribute, CloudflareContext(context.env, context.executionCtx, context))
        island?.let { put(ServiceCall.IslandAttribute, it) }
    }
    val inbound = Inbound(toStringMap(context.req.param()), toListMap(context.req.queries()), toStringMap(context.req.header()), body, attributes)
    val outbound = handle(call, inbound)
    workerResponse(outbound.body, outbound.status, outbound.headers)
}

private fun toListMap(source: dynamic): Map<String, List<String>> {
    if (source == null) return emptyMap()
    val entries = js("Object.entries(source)") as Array<Array<dynamic>>
    return entries.associate { entry ->
        val values = entry[1]
        entry[0].toString() to if (js("Array.isArray(values)") as Boolean) (values as Array<dynamic>).map { it.toString() } else listOf(values.toString())
    }
}
