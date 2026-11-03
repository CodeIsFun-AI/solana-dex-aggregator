package dexagg.testsupport.fakerpc

import com.sun.net.httpserver.HttpExchange
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

/**
 * The admin endpoints (architecture.md 4.4). They work in every mode. Changes answer HTTP 204; a bad body
 * answers HTTP 400 with `{"error": "..."}`.
 */
internal class AdminHandler(
    private val state: FakeRpcState,
    private val stream: StreamHub,
) {
    fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val method = exchange.requestMethod
        try {
            when {
                path == "/admin/mode" -> {
                    onlyMethod(exchange, "POST") { setMode(readBody(exchange)) }
                }

                path == "/admin/refusals" -> {
                    onlyMethod(exchange, "POST") { setRefusals(readBody(exchange)) }
                }

                path == "/admin/slot" -> {
                    onlyMethod(exchange, "POST") { setSlot(readBody(exchange)) }
                }

                path == "/admin/accounts" -> {
                    onlyMethod(exchange, "PUT") { putAccounts(readBody(exchange)) }
                }

                path.startsWith(ACCOUNT_PREFIX) && path.length > ACCOUNT_PREFIX.length -> {
                    if (method != "DELETE") {
                        methodNotAllowed(exchange, "DELETE")
                    } else if (state.removeAccount(path.removePrefix(ACCOUNT_PREFIX))) {
                        HttpReplies.sendEmpty(exchange, 204)
                    } else {
                        HttpReplies.sendError(exchange, 404, "No account ${path.removePrefix(ACCOUNT_PREFIX)}")
                    }
                }

                path == "/admin/stream-mode" -> {
                    onlyMethod(exchange, "POST") { setStreamMode(readBody(exchange)) }
                }

                path == "/admin/slot-ticks" -> {
                    onlyMethod(exchange, "POST") { setSlotTicks(readBody(exchange)) }
                }

                path == "/admin/stream" -> {
                    if (method == "GET") {
                        val status = stream.status()
                        HttpReplies.sendJson(
                            exchange,
                            200,
                            mapOf(
                                "connections" to status.connections,
                                "subscriptions" to status.subscriptions,
                            ),
                        )
                    } else {
                        methodNotAllowed(exchange, "GET")
                    }
                }

                path == "/admin/requests" -> {
                    if (method == "GET") {
                        HttpReplies.sendJson(exchange, 200, state.requestCounts())
                    } else {
                        methodNotAllowed(exchange, "GET")
                    }
                }

                path == "/admin/requests/reset" -> {
                    onlyMethod(exchange, "POST") { state.resetRequestCounts() }
                }

                else -> {
                    HttpReplies.sendError(exchange, 404, "No admin endpoint at $path")
                }
            }
        } catch (e: IllegalArgumentException) {
            HttpReplies.sendError(exchange, 400, e.message ?: "Bad request")
        }
    }

    private fun onlyMethod(
        exchange: HttpExchange,
        allowed: String,
        action: () -> Unit,
    ) {
        if (exchange.requestMethod != allowed) {
            methodNotAllowed(exchange, allowed)
            return
        }
        action()
        HttpReplies.sendEmpty(exchange, 204)
    }

    private fun methodNotAllowed(
        exchange: HttpExchange,
        allowed: String,
    ) {
        exchange.responseHeaders.set("Allow", allowed)
        HttpReplies.sendError(exchange, 405, "Use $allowed for ${exchange.requestURI.path}")
    }

    private fun readBody(exchange: HttpExchange): JsonNode {
        val body = exchange.requestBody.readAllBytes()
        return try {
            Json.mapper.readTree(body) ?: throw IllegalArgumentException("The body must be JSON.")
        } catch (e: JacksonException) {
            throw IllegalArgumentException("The body is not valid JSON: ${e.originalMessage}", e)
        }
    }

    private fun setMode(body: JsonNode) {
        val text =
            body
                .takeIf { it.isObject }
                ?.get("mode")
                ?.takeIf { it.isString }
                ?.stringValue()
        val mode =
            FakeRpcMode.entries.firstOrNull { it.name == text }
                ?: throw IllegalArgumentException("Body must be {\"mode\": one of ${FakeRpcMode.entries.joinToString()}}.")
        state.mode = mode
    }

    private fun setStreamMode(body: JsonNode) {
        val text =
            body
                .takeIf { it.isObject }
                ?.get("mode")
                ?.takeIf { it.isString }
                ?.stringValue()
        val mode =
            StreamMode.entries.firstOrNull { it.name == text }
                ?: throw IllegalArgumentException("Body must be {\"mode\": one of ${StreamMode.entries.joinToString()}}.")
        stream.setStreamMode(mode)
    }

    private fun setSlotTicks(body: JsonNode) {
        val message = "Body must be {\"intervalMs\": a whole number of milliseconds, more than 0, or null}."
        require(body.isObject && body.has("intervalMs")) { message }
        val node = body.get("intervalMs")
        val interval =
            when {
                node.isNull -> null
                node.isIntegralNumber && node.canConvertToLong() && node.longValue() > 0 -> node.longValue()
                else -> throw IllegalArgumentException(message)
            }
        stream.setSlotTicks(interval)
    }

    private fun setRefusals(body: JsonNode) {
        require(body.isObject) { "Body must be {\"methods\": [...], \"maxMultipleAccounts\": n or null}." }
        val methodsNode = body.get("methods")
        val methods =
            when {
                methodsNode == null || methodsNode.isNull -> emptySet()
                methodsNode.isArray && methodsNode.values().all { it.isString } -> methodsNode.values().map { it.stringValue() }.toSet()
                else -> throw IllegalArgumentException("Field 'methods' must be a list of method names.")
            }
        val limitNode = body.get("maxMultipleAccounts")
        val limit =
            when {
                limitNode == null || limitNode.isNull -> null
                limitNode.isIntegralNumber && limitNode.canConvertToInt() && limitNode.intValue() >= 0 -> limitNode.intValue()
                else -> throw IllegalArgumentException("Field 'maxMultipleAccounts' must be a whole number, 0 or more, or null.")
            }
        state.refusals = Refusals(methods, limit)
    }

    private fun setSlot(body: JsonNode) {
        require(body.isObject) { "Body must be {\"slot\": n}." }
        state.slot = Json.requiredLong(body, "slot", "Body")
    }

    private fun putAccounts(body: JsonNode) {
        // All accounts are checked before any is stored.
        Snapshot.accountsFromJson(body).forEach(state::putAccount)
    }

    companion object {
        private const val ACCOUNT_PREFIX = "/admin/accounts/"
    }
}
