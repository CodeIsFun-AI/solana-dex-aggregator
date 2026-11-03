package dexagg.testsupport.fakerpc

import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshakeBuilder
import org.java_websocket.server.WebSocketServer
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Number of open connections and of subscriptions per method, as `GET /admin/stream` shows them. */
internal data class StreamStatus(
    val connections: Int,
    val subscriptions: Map<String, Int>,
)

/**
 * The WebSocket stream of the fake server (architecture.md 4.4, ADR-010). It speaks the Solana PubSub messages
 * `programSubscribe`, `programUnsubscribe`, `slotSubscribe`, and `slotUnsubscribe`.
 */
internal class StreamHub private constructor(
    private val state: FakeRpcState,
    port: Int,
) : WebSocketServer(InetSocketAddress(InetAddress.getLoopbackAddress(), port)) {
    private class Subscription(
        val id: Long,
        val connection: WebSocket,
        val method: String,
        val programId: String?,
        val filters: List<JsonRpcMethods.AccountFilter>,
        val options: JsonRpcMethods.AccountOptions,
    )

    private val methods = JsonRpcMethods(state)
    private val subscriptions = ConcurrentHashMap<Long, Subscription>()
    private val nextSubscriptionId = AtomicLong(1)
    private val started = CountDownLatch(1)

    @Volatile
    private var startError: Throwable? = null

    @Volatile
    var streamMode: StreamMode = StreamMode.UP
        private set

    private val ticker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor {
            Thread(it, "fake-rpc-slot-ticks").apply {
                isDaemon =
                    true
            }
        }
    private var tickTask: ScheduledFuture<*>? = null

    @Volatile
    var slotTickMs: Long? = null
        private set

    init {
        isReuseAddr = true
        state.accountListener = ::onAccountPut
        state.slotListener = ::onSlotChange
    }

    val boundPort: Int get() = port

    fun setStreamMode(mode: StreamMode) {
        streamMode = mode
        if (mode == StreamMode.CLOSED) {
            connections.toList().forEach { runCatching { it.close(CloseFrame.GOING_AWAY, "Stream closed by the fake server") } }
        }
    }

    /** Adds 1 to the slot every [intervalMs] milliseconds; `null` turns the ticks off. */
    @Synchronized
    fun setSlotTicks(intervalMs: Long?) {
        require(intervalMs == null || intervalMs > 0) { "Slot tick interval must be more than 0 ms." }
        tickTask?.cancel(false)
        tickTask = null
        slotTickMs = intervalMs
        if (intervalMs != null) {
            tickTask = ticker.scheduleAtFixedRate({ runCatching { state.advanceSlot() } }, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
        }
    }

    fun status(): StreamStatus {
        val all = subscriptions.values
        return StreamStatus(
            connections = connections.size,
            subscriptions = METHODS.associateWith { method -> all.count { it.method == method } },
        )
    }

    fun shutdown() {
        state.accountListener = null
        state.slotListener = null
        ticker.shutdownNow()
        runCatching { stop(1000) }
    }

    // ---- connection life

    override fun onWebsocketHandshakeReceivedAsServer(
        conn: WebSocket,
        draft: Draft,
        request: ClientHandshake,
    ): ServerHandshakeBuilder {
        if (streamMode == StreamMode.CLOSED) throw InvalidDataException(CloseFrame.REFUSE, "Stream closed by the fake server")
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
    }

    override fun onOpen(
        conn: WebSocket,
        handshake: ClientHandshake,
    ) {
        // A connection that was accepted just before a switch to CLOSED is closed here.
        if (streamMode == StreamMode.CLOSED) conn.close(CloseFrame.GOING_AWAY, "Stream closed by the fake server")
    }

    override fun onClose(
        conn: WebSocket,
        code: Int,
        reason: String?,
        remote: Boolean,
    ) {
        subscriptions.values.removeIf { it.connection === conn }
    }

    override fun onError(
        conn: WebSocket?,
        ex: Exception,
    ) {
        if (conn == null && started.count > 0) {
            startError = ex
            started.countDown()
        }
    }

    override fun onStart() {
        started.countDown()
    }

    // ---- requests

    override fun onMessage(
        conn: WebSocket,
        message: String,
    ) {
        val request =
            try {
                Json.mapper.readTree(message)
            } catch (_: JacksonException) {
                reply(conn, errorReply(null, PARSE_ERROR, "Parse error"))
                return
            }
        val id = request?.takeIf { it.isObject }?.get("id")
        val method =
            request
                ?.takeIf { it.isObject }
                ?.get("method")
                ?.takeIf { it.isString }
                ?.stringValue()
        if (method == null) {
            reply(conn, errorReply(id, INVALID_REQUEST, "Invalid request"))
            return
        }
        try {
            val result = handle(conn, method, request.get("params"))
            reply(conn, resultReply(id, result))
        } catch (e: JsonRpcError) {
            reply(conn, errorReply(id, e.code, e.message))
        }
    }

    private fun handle(
        conn: WebSocket,
        method: String,
        params: JsonNode?,
    ): JsonNode {
        val list =
            if (params != null &&
                params.isArray
            ) {
                params.values().toList()
            } else if (params == null ||
                params.isNull
            ) {
                emptyList()
            } else {
                invalid("Invalid params: params must be a list")
            }
        return when (method) {
            "programSubscribe" -> {
                val programId =
                    list
                        .getOrNull(0)
                        ?.takeIf { it.isString }
                        ?.stringValue()
                        ?.takeIf { Base58.decodeAddress(it) != null }
                        ?: invalid("Invalid param: program id must be a base58 address of 32 bytes")
                val config = list.getOrNull(1)?.takeIf { !it.isNull }
                if (config != null && !config.isObject) invalid("Invalid params: the configuration must be an object")
                val subscription =
                    Subscription(
                        nextSubscriptionId.getAndIncrement(),
                        conn,
                        "programSubscribe",
                        programId,
                        methods.filters(config?.get("filters")),
                        JsonRpcMethods.AccountOptions.from(config),
                    )
                subscriptions[subscription.id] = subscription
                Json.mapper.nodeFactory.numberNode(subscription.id)
            }

            "slotSubscribe" -> {
                val subscription =
                    Subscription(
                        nextSubscriptionId.getAndIncrement(),
                        conn,
                        "slotSubscribe",
                        null,
                        emptyList(),
                        JsonRpcMethods.AccountOptions(null),
                    )
                subscriptions[subscription.id] = subscription
                Json.mapper.nodeFactory.numberNode(subscription.id)
            }

            "programUnsubscribe", "slotUnsubscribe" -> {
                val subscribeMethod = method.replace("Unsubscribe", "Subscribe")
                val id =
                    list.getOrNull(0)?.takeIf { it.isIntegralNumber }?.longValue()
                        ?: invalid("Invalid param: subscription id must be a whole number")
                val found = subscriptions[id]
                val removed =
                    found != null && found.connection === conn && found.method == subscribeMethod && subscriptions.remove(id, found)
                Json.mapper.nodeFactory.booleanNode(removed)
            }

            else -> {
                throw JsonRpcError(JsonRpcMethods.METHOD_NOT_FOUND, "Method not found")
            }
        }
    }

    private fun invalid(message: String): Nothing = throw JsonRpcError(JsonRpcMethods.INVALID_PARAMS, message)

    // ---- notifications

    private fun onAccountPut(account: FakeAccount) {
        if (streamMode != StreamMode.UP) return // SILENT: nothing; DROP: lost change; CLOSED: nobody is connected
        val slot = state.slot
        subscriptions.values
            .filter {
                it.method == "programSubscribe" && it.programId == account.owner &&
                    it.filters.all { filter -> filter.matches(account) }
            }.forEach { subscription ->
                val notification =
                    notification("programNotification", subscription.id) {
                        putObject("context").put("slot", slot)
                        // Solana's value has "pubkey" and "account", as one entry of getProgramAccounts.
                        set("value", methods.keyedAccount(account, subscription.options))
                    }
                send(subscription.connection, notification)
            }
    }

    private fun onSlotChange(slot: Long) {
        if (streamMode != StreamMode.UP && streamMode != StreamMode.DROP) return
        val parent = (slot - 1).coerceAtLeast(0)
        subscriptions.values.filter { it.method == "slotSubscribe" }.forEach { subscription ->
            val notification =
                notification("slotNotification", subscription.id) {
                    put("parent", parent)
                    put("root", parent)
                    put("slot", slot)
                }
            send(subscription.connection, notification)
        }
    }

    private fun notification(
        method: String,
        subscriptionId: Long,
        result: ObjectNode.() -> Unit,
    ): ObjectNode =
        Json.mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("method", method)
            putObject("params").apply {
                set("result", Json.mapper.createObjectNode().apply(result))
                put("subscription", subscriptionId)
            }
        }

    // ---- sending

    private fun reply(
        conn: WebSocket,
        body: ObjectNode,
    ) {
        if (streamMode == StreamMode.SILENT || streamMode == StreamMode.CLOSED) return
        send(conn, body)
    }

    private fun send(
        conn: WebSocket,
        body: ObjectNode,
    ) {
        if (!conn.isOpen) return
        runCatching { conn.send(Json.mapper.writeValueAsString(body)) }
    }

    private fun resultReply(
        id: JsonNode?,
        result: JsonNode,
    ): ObjectNode =
        Json.mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            set("result", result)
            set("id", id ?: Json.mapper.nullNode())
        }

    private fun errorReply(
        id: JsonNode?,
        code: Int,
        message: String,
    ): ObjectNode =
        Json.mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            putObject("error").apply {
                put("code", code)
                put("message", message)
            }
            set("id", id ?: Json.mapper.nullNode())
        }

    companion object {
        private const val PARSE_ERROR = -32700
        private const val INVALID_REQUEST = -32600
        private val METHODS = listOf("programSubscribe", "slotSubscribe")
        private const val START_WAIT_SECONDS = 10L

        /** Starts the stream server on 127.0.0.1. Port 0 takes a free port. */
        fun start(
            state: FakeRpcState,
            port: Int,
        ): StreamHub {
            val hub = StreamHub(state, port)
            hub.start()
            if (!hub.started.await(START_WAIT_SECONDS, TimeUnit.SECONDS) || hub.startError != null) {
                hub.shutdown()
                throw IllegalStateException("The stream server did not start: ${hub.startError?.message ?: "timeout"}", hub.startError)
            }
            return hub
        }
    }
}
