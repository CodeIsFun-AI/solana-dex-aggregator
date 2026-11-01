package dexagg.testsupport.fakerpc

import com.sun.net.httpserver.HttpExchange
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

/** Answers `POST /` by the current mode and refusals (architecture.md 4.4, ADR-009). */
internal class JsonRpcHandler(
    private val state: FakeRpcState,
    private val hang: (HttpExchange) -> Unit,
) {
    private val methods = JsonRpcMethods(state)

    fun handle(exchange: HttpExchange) {
        if (exchange.requestMethod != "POST") {
            exchange.responseHeaders.set("Allow", "POST")
            HttpReplies.sendError(exchange, 405, "JSON-RPC calls use POST /")
            return
        }
        val request = readRequest(exchange.requestBody.readAllBytes())
        request.method?.let(state::countRequest)
        when (state.mode) {
            FakeRpcMode.DOWN -> HttpReplies.sendEmpty(exchange, 503)
            FakeRpcMode.HANG -> hang(exchange)
            FakeRpcMode.RPC_ERROR -> sendError(exchange, 200, request.id, NODE_UNHEALTHY, "Node is unhealthy")
            FakeRpcMode.UP -> answer(exchange, request)
        }
    }

    private fun answer(
        exchange: HttpExchange,
        request: Request,
    ) {
        request.problem?.let { (code, message) ->
            sendError(exchange, 200, request.id, code, message)
            return
        }
        val method = request.method!!
        if (isRefused(method, request.params)) {
            sendError(exchange, 403, request.id, JsonRpcMethods.INVALID_PARAMS, REFUSED_MESSAGE)
            return
        }
        try {
            val result = methods.call(method, request.params)
            val body =
                Json.mapper.createObjectNode().apply {
                    put("jsonrpc", "2.0")
                    set("result", result)
                    set("id", request.id)
                }
            HttpReplies.sendJson(exchange, 200, body)
        } catch (e: JsonRpcError) {
            sendError(exchange, 200, request.id, e.code, e.message)
        }
    }

    private fun isRefused(
        method: String,
        params: JsonNode?,
    ): Boolean {
        val refusals = state.refusals
        if (method in refusals.methods) return true
        val limit = refusals.maxMultipleAccounts ?: return false
        if (method != "getMultipleAccounts") return false
        val count = JsonRpcMethods.multipleAccountsCount(params) ?: return false
        return count > limit
    }

    private fun sendError(
        exchange: HttpExchange,
        status: Int,
        id: JsonNode,
        code: Int,
        message: String,
    ) {
        val body =
            Json.mapper.createObjectNode().apply {
                put("jsonrpc", "2.0")
                putObject("error").apply {
                    put("code", code)
                    put("message", message)
                }
                set("id", id)
            }
        HttpReplies.sendJson(exchange, status, body)
    }

    private class Request(
        val id: JsonNode,
        val method: String?,
        val params: JsonNode?,
        val problem: Pair<Int, String>?,
    )

    private fun readRequest(body: ByteArray): Request {
        val nullId = Json.mapper.nullNode()
        val root =
            try {
                Json.mapper.readTree(body)
            } catch (e: JacksonException) {
                return Request(nullId, null, null, PARSE_ERROR to "Parse error")
            }
        if (root == null || !root.isObject) return Request(nullId, null, null, INVALID_REQUEST to "Invalid request")
        val idNode = root.get("id")
        val id = if (idNode != null && (idNode.isNumber || idNode.isString || idNode.isNull)) idNode else nullId
        val methodNode = root.get("method")
        val method = if (methodNode != null && methodNode.isString) methodNode.stringValue() else null
        val jsonrpc = root.get("jsonrpc")
        val validVersion = jsonrpc != null && jsonrpc.isString && jsonrpc.stringValue() == "2.0"
        val problem = if (method == null || !validVersion) INVALID_REQUEST to "Invalid request" else null
        return Request(id, method, root.get("params"), problem)
    }

    companion object {
        const val REFUSED_MESSAGE = "Refused by fake server"
        const val NODE_UNHEALTHY = -32005
        private const val PARSE_ERROR = -32700
        private const val INVALID_REQUEST = -32600
    }
}
