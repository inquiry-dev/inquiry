package io.github.inquirydev.openai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal class LocalEndpoint(private vararg val responses: HttpExchange.() -> Unit) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val requests = LinkedBlockingQueue<Request>()
    private val received = AtomicInteger()
    val baseUrl = "http://127.0.0.1:${server.address.port}/test/v1/"
    val requestCount: Int get() = received.get()

    init {
        server.createContext("/") { exchange ->
            exchange.use {
                val request = Request(
                    exchange.requestMethod,
                    exchange.requestURI.path,
                    exchange.requestHeaders.getFirst("Authorization"),
                    exchange.requestBody.bufferedReader().use { it.readText() },
                    System.nanoTime(),
                    System.currentTimeMillis(),
                )
                val attempt = received.getAndIncrement()
                requests.add(request)
                val respond = responses.getOrNull(attempt)
                if (respond == null) exchange.sendResponseHeaders(400, -1) else exchange.respond()
            }
        }
        server.start()
    }

    fun nextRequest(): Request = checkNotNull(requests.poll(5, TimeUnit.SECONDS)) { "Expected an HTTP request" }

    override fun close() = server.stop(0)

    data class Request(
        val method: String,
        val path: String,
        val authorization: String?,
        val rawBody: String,
        val receivedAt: Long,
        val receivedWallTime: Long,
    ) {
        val json: JsonObject get() = Json.parseToJsonElement(rawBody).jsonObject
    }
}

internal fun HttpExchange.sse(vararg data: String) = stream {
    for (frame in data) {
        write("data: $frame\r\n\r\n".encodeToByteArray())
        flush()
    }
}

internal fun HttpExchange.stream(write: java.io.OutputStream.() -> Unit) {
    responseHeaders.set("Content-Type", "text/event-stream")
    sendResponseHeaders(200, 0)
    responseBody.use(write)
}

internal fun HttpExchange.json(body: String) {
    val bytes = body.encodeToByteArray()
    responseHeaders.set("Content-Type", "application/json")
    sendResponseHeaders(200, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

internal fun HttpExchange.retryableStatus(code: Int, retryAfter: String) {
    responseHeaders.set("Retry-After", retryAfter)
    sendResponseHeaders(code, -1)
}
