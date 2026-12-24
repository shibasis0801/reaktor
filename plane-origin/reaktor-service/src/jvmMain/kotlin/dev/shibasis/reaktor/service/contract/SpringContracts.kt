package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.service.HttpMethod
import dev.shibasis.reaktor.service.Request
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpVersion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.springframework.web.reactive.function.server.RequestPredicate
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyAndAwait
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import reactor.netty.DisposableServer
import reactor.netty.NettyPipeline
import reactor.netty.http.server.HttpServerResponse
import reactor.netty.http.server.HttpServer

fun Served<*>.toRouter(): RouterFunction<ServerResponse> {
    val served = this
    if (served.calls.isEmpty() && served.streams.isEmpty()) return Unrouted
    val builder = RouterFunctions.route()
    served.calls.forEach { call ->
        builder.route(call.binding.predicate()) { request ->
            mono {
                val arrival = HttpArrival(request.exchange())
                val response = served.handle(call, request.inbound(arrival)).respond()
                arrival.written?.let { TracedResponse(response, it) } ?: response
            }
        }
    }
    served.streams.forEach { stream ->
        builder.route(stream.binding.predicate()) { request ->
            mono {
                val arrival = HttpArrival(request.exchange())
                when (val opened = served.open(stream, request.inbound(arrival))) {
                    is Opened.Refused -> opened.outbound.respond().let { response ->
                        arrival.written?.let { TracedResponse(response, it) } ?: response
                    }
                    is Opened.Streaming -> ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                        .bodyAndAwait(opened.elements.serverSentEvents())
                }
            }
        }
    }
    return builder.build()
}

internal const val KeepAliveMillis = 20_000L

internal fun Flow<String>.serverSentEvents(keepAliveMillis: Long = KeepAliveMillis): Flow<ServerSentEvent<String>> = channelFlow {
    send(ServerSentEvent.builder<String>().comment("open").build())
    val beats = launch {
        while (true) {
            delay(keepAliveMillis)
            send(ServerSentEvent.builder<String>().comment("ping").build())
        }
    }
    collect { send(ServerSentEvent.builder(it).build()) }
    beats.cancel()
}

fun Iterable<Served<*>>.toRouter(): RouterFunction<ServerResponse> =
    map { it.toRouter() }.reduceOrNull { all, next -> all.and(next) } ?: Unrouted

class Listening internal constructor(private val server: DisposableServer) : AutoCloseable {
    val port: Int get() = server.port()
    override fun close() = server.disposeNow()
}

private val LoopbackEventLoops by lazy {
    reactor.netty.resources.LoopResources.create("reactor-http", 2, true)
}

fun RouterFunction<ServerResponse>.listen(host: String, port: Int): Listening {
    val base = HttpServer.create().host(host).port(port)
    val configured = if (host == "127.0.0.1" || host == "localhost" || host == "::1") {
        base.runOn(LoopbackEventLoops)
    } else {
        base
    }
    return Listening(configured.handle(ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(this))).bindNow())
}

val Request.httpAcceptedNanos: Long? get() = (attributes[HttpArrivalKey] as? HttpArrival)?.accepted

fun Request.sendHttpProcessing() {
    (attributes[HttpArrivalKey] as? HttpArrival)?.processing()
}

fun Request.onHttpResponseWritten(action: (Long) -> Unit): Boolean {
    val arrival = attributes[HttpArrivalKey] as? HttpArrival ?: return false
    arrival.written = action
    return true
}

private class HttpArrival(private val exchange: ServerWebExchange) {
    val accepted = System.nanoTime()
    var written: ((Long) -> Unit)? = null

    fun processing() {
        if (exchange.response.isCommitted) return
        val response = runCatching { ServerHttpResponseDecorator.getNativeResponse<HttpServerResponse>(exchange.response) }.getOrNull()
        response?.withConnection { connection ->
            connection.channel().pipeline().context(NettyPipeline.HttpTrafficHandler)?.writeAndFlush(
                DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.PROCESSING)
            )
        }
    }
}

private class TracedResponse(private val response: ServerResponse, private val written: (Long) -> Unit) : ServerResponse by response {
    override fun writeTo(exchange: ServerWebExchange, context: ServerResponse.Context): Mono<Void> {
        val started = System.nanoTime()
        return response.writeTo(exchange, context).doFinally { written(System.nanoTime() - started) }
    }
}

private const val HttpArrivalKey = "reaktor.http.arrival"

private suspend fun ServerRequest.inbound(arrival: HttpArrival): Inbound {
    val headers = mutableMapOf<String, String>()
    headers().asHttpHeaders().forEach { name, values -> values.firstOrNull()?.let { headers[name] = it } }
    return Inbound(
        pathParams = pathVariables(),
        query = queryParams().mapValues { it.value.toList() },
        headers = headers,
        body = bodyToMono(String::class.java).awaitSingleOrNull(),
        attributes = mapOf(HttpArrivalKey to arrival),
    )
}

private suspend fun Outbound.respond(): ServerResponse {
    val response = ServerResponse.status(HttpStatusCode.valueOf(status)).headers { carried -> headers.forEach { (name, value) -> carried.set(name, value) } }
    return if (status in Bodiless && body == "null") response.buildAndAwait() else response.bodyValueAndAwait(body)
}

private fun Route.predicate(): RequestPredicate = RequestPredicates.method(method.toSpring()).and(RequestPredicates.path(path))

private val Bodiless = setOf(202, 204)

private val Unrouted = RouterFunction<ServerResponse> { Mono.empty() }

private fun HttpMethod.toSpring(): org.springframework.http.HttpMethod = org.springframework.http.HttpMethod.valueOf(name)
