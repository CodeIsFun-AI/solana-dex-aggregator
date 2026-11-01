package dexagg.testsupport.fakerpc

import com.sun.net.httpserver.HttpExchange

internal object HttpReplies {
    fun sendJson(
        exchange: HttpExchange,
        status: Int,
        body: Any,
    ) {
        val bytes = Json.mapper.writeValueAsBytes(body)
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    fun sendEmpty(
        exchange: HttpExchange,
        status: Int,
    ) {
        exchange.sendResponseHeaders(status, -1)
    }

    fun sendError(
        exchange: HttpExchange,
        status: Int,
        message: String,
    ) {
        sendJson(exchange, status, mapOf("error" to message))
    }
}
