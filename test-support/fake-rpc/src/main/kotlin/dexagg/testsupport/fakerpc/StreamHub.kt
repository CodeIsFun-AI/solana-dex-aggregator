package dexagg.testsupport.fakerpc

import org.java_websocket.WebSocket
import org.java_websocket.WebSocketImpl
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
import java.util.Collections
import java.util.WeakHashMap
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

    /**
     * The connections whose start the hub has handled and whose end it has not handled yet. A connection is
     * counted only while it is in this set, Java-WebSocket says it is open, and its socket channel is open.
     * Java-WebSocket can announce a connection as open after the client has already ended it, and it can close
     * the socket channel without a close event, so its own state alone is not enough (see [isLive]).
     */
    private val liveConnections: MutableSet<WebSocket> = ConcurrentHashMap.newKeySet()

    private val nextSubscriptionId = AtomicLong(1)
    private val started = CountDownLatch(1)

    /**
     * One lock per connection. The hub holds it while it adds a subscription and sends the answer to its
     * subscribe request, and while it sends a message on that connection. So the answer goes out before any
     * notification of that subscription, as on Solana, also when the slot changes or an account is put at the
     * same moment on another thread (architecture.md 4.4, fixed detail "Order of an answer and notifications").
     * Java-WebSocket sends the messages of one connection in the order of the `send` calls (SOLANADEXA-106).
     */
    private val connectionLocks: MutableMap<WebSocket, Any> = Collections.synchronizedMap(WeakHashMap())

    private fun lockFor(conn: WebSocket): Any = connectionLocks.computeIfAbsent(conn) { Any() }

    /** Every stream request that has a method, in the order received, from every connection, in every stream mode. */
    private val keptRequests = ArrayList<StreamRequest>()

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

    /** A copy of the kept stream requests, in the order received. */
    fun keptRequests(): List<StreamRequest> = synchronized(keptRequests) { ArrayList(keptRequests) }

    /** Clears the kept stream requests. */
    fun clearKeptRequests() {
        synchronized(keptRequests) { keptRequests.clear() }
    }

    fun status(): StreamStatus {
        pruneDeadConnections()
        val all = subscriptions.values
        return StreamStatus(
            connections = liveConnections.count { isLive(it) },
            subscriptions = METHODS.associateWith { method -> all.count { it.method == method && isLive(it.connection) } },
        )
    }

    /**
     * A connection counts only while it is open in both ways: Java-WebSocket still says `OPEN` and its socket
     * channel is open. Java-WebSocket can close the channel of a quickly aborted connection without a close
     * event, so its own state alone is not enough.
     */
    private fun isLive(conn: WebSocket): Boolean = liveConnections.contains(conn) && conn.isOpen && isSocketOpen(conn)

    /** `true` when Java-WebSocket's socket channel for [conn] is still open; a channel that is gone counts as closed. */
    private fun isSocketOpen(conn: WebSocket): Boolean = (conn as? WebSocketImpl)?.channel?.isOpen ?: true

    /** Drops connections that ended without a close event, so that no count and no subscription stays behind. */
    private fun pruneDeadConnections() {
        val dead = liveConnections.filter { !isLive(it) }
        if (dead.isEmpty()) return
        for (conn in dead) {
            forget(conn)
            runCatching { removeConnection(conn) }
        }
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
        if (!conn.isOpen) {
            // The client ended the connection before Java-WebSocket announced it as open (a quick abort during
            // or right after the handshake). Java-WebSocket has just put it in its connections set, but it has
            // already handled the close, so no close event will come to take it out again. Take it out here.
            removeConnection(conn)
            forget(conn)
            return
        }
        if (streamMode == StreamMode.CLOSED) {
            // A connection that was accepted just before a switch to CLOSED is closed here.
            conn.close(CloseFrame.GOING_AWAY, "Stream closed by the fake server")
            return
        }
        liveConnections.add(conn)
    }

    /** Drops a connection and all its subscriptions, so that none of them is counted any more. */
    private fun forget(conn: WebSocket) {
        liveConnections.remove(conn)
        subscriptions.values.removeIf { it.connection === conn }
    }

    override fun onClose(
        conn: WebSocket,
        code: Int,
        reason: String?,
        remote: Boolean,
    ) {
        forget(conn)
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
        // The stream mode at this moment decides the answer of this request. A later mode change does not
        // change it, so a subscription that is counted has its answer already decided (architecture.md 4.4).
        val answeringMode = streamMode
        val request =
            try {
                Json.mapper.readTree(message)
            } catch (_: JacksonException) {
                answer(answeringMode, conn, errorReply(null, PARSE_ERROR, "Parse error"))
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
            answer(answeringMode, conn, errorReply(id, INVALID_REQUEST, "Invalid request"))
            return
        }
        // Every request that has a method is kept, also a bad one, in the order received (architecture.md 4.4).
        val params = request.get("params")
        synchronized(keptRequests) { keptRequests += StreamRequest(method, params?.deepCopy()) }
        // The subscription is added and its answer is sent while this connection's lock is held, so that no
        // notification of it can go out in between (SOLANADEXA-106).
        synchronized(lockFor(conn)) {
            try {
                val result = handle(conn, method, request.get("params"))
                answer(answeringMode, conn, resultReply(id, result))
            } catch (e: JsonRpcError) {
                answer(answeringMode, conn, errorReply(id, e.code, e.message))
            }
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
                // A subscribe message can arrive after its connection ended, when Java-WebSocket still delivers a
                // message it read before the end. Such a subscription is never counted.
                if (isLive(conn)) subscriptions[subscription.id] = subscription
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
                if (isLive(conn)) subscriptions[subscription.id] = subscription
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
                isLive(it.connection) && it.method == "programSubscribe" && it.programId == account.owner &&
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
        subscriptions.values.filter { isLive(it.connection) && it.method == "slotSubscribe" }.forEach { subscription ->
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

    private fun answer(
        answeringMode: StreamMode,
        conn: WebSocket,
        body: ObjectNode,
    ) {
        // The mode at the moment the request was handled decides: sent in UP and DROP, never in SILENT or CLOSED.
        if (answeringMode == StreamMode.SILENT || answeringMode == StreamMode.CLOSED) return
        send(conn, body)
    }

    private fun send(
        conn: WebSocket,
        body: ObjectNode,
    ) {
        // Every message of one connection goes out under its lock, in the order of the `send` calls. So a
        // notification waits for the answer of a subscribe request that is being handled on this connection
        // (architecture.md 4.4, "Order of an answer and notifications"; SOLANADEXA-106).
        synchronized(lockFor(conn)) {
            if (!conn.isOpen) return
            runCatching { conn.send(Json.mapper.writeValueAsString(body)) }
        }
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
