package dexagg.testsupport.fakerpc

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A fake Solana RPC provider for tests (architecture.md 4.4). JSON-RPC calls go to `POST /`; admin endpoints
 * are under `/admin/`. Each request runs on its own virtual thread, so a hanging call blocks nothing else.
 *
 * Start it with [start], and stop it with [stop] (or `use { }`).
 */
class FakeRpcServer private constructor(
    private val httpServer: HttpServer,
    private val executor: ExecutorService,
    private val state: FakeRpcState,
    private val stream: StreamHub,
) : AutoCloseable {
    private val stopped = AtomicBoolean(false)
    private val hangRelease = CountDownLatch(1)

    /** The address of the JSON-RPC endpoint, for example `http://127.0.0.1:43123/`. */
    val url: URI = URI.create("http://127.0.0.1:${httpServer.address.port}/")

    /** The port the server listens on. */
    val port: Int get() = httpServer.address.port

    /** The address of the WebSocket stream, for example `ws://127.0.0.1:43124/`. */
    val wsUrl: URI = URI.create("ws://127.0.0.1:${stream.boundPort}/")

    /** The port of the WebSocket stream. */
    val wsPort: Int get() = stream.boundPort

    /** How the stream behaves. `UP` at start. Apart from [mode]. */
    var streamMode: StreamMode
        get() = stream.streamMode
        set(value) {
            stream.setStreamMode(value)
        }

    /** The slot tick interval in milliseconds, or `null` when the ticks are off (at start). */
    val slotTickMs: Long? get() = stream.slotTickMs

    /** Adds 1 to the slot every [intervalMs] milliseconds; `null` turns the ticks off. */
    fun setSlotTicks(intervalMs: Long?) = stream.setSlotTicks(intervalMs)

    /** The number of open stream connections. */
    fun streamConnectionCount(): Int = stream.status().connections

    /** The number of stream subscriptions of one [method]: `programSubscribe` or `slotSubscribe`. */
    fun streamSubscriptionCount(method: String): Int = stream.status().subscriptions[method] ?: 0

    /** A copy of the stream requests received since the start or the last [clearStreamRequests], in order. */
    fun streamRequests(): List<StreamRequest> = stream.keptRequests()

    /** Clears the kept stream requests. */
    fun clearStreamRequests() = stream.clearKeptRequests()

    /** How the server answers JSON-RPC calls. `UP` at start. */
    var mode: FakeRpcMode
        get() = state.mode
        set(value) {
            state.mode = value
        }

    /** The refused calls, used in mode `UP` only. Off at start. */
    var refusals: Refusals
        get() = state.refusals
        set(value) {
            state.refusals = value
        }

    /** Refuses the [methods], and `getMultipleAccounts` calls with more than [maxMultipleAccounts] addresses (`null`: no limit). */
    fun setRefusals(
        methods: Set<String>,
        maxMultipleAccounts: Int? = null,
    ) {
        refusals = Refusals(methods, maxMultipleAccounts)
    }

    /** Turns all refusals off. */
    fun clearRefusals() {
        refusals = Refusals.NONE
    }

    /** The current slot. Every answer's `context.slot` and `getSlot` use it at once. */
    var slot: Long
        get() = state.slot
        set(value) {
            state.slot = value
        }

    /** Adds the [account], or replaces the account with the same pubkey. */
    fun putAccount(account: FakeAccount) = state.putAccount(account)

    /** Removes the account with this [pubkey]. Returns `false` when there was none. */
    fun removeAccount(pubkey: String): Boolean = state.removeAccount(pubkey)

    /** The number of JSON-RPC requests per method name since the start or the last [resetRequestCounts]. */
    fun requestCounts(): Map<String, Long> = state.requestCounts()

    /** The number of JSON-RPC requests of one [method]. */
    fun requestCount(method: String): Long = state.requestCount(method)

    /** Sets all request counts to 0. */
    fun resetRequestCounts() = state.resetRequestCounts()

    /** Stops the server and closes all connections. Hanging calls end without an answer. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        hangRelease.countDown()
        stream.shutdown()
        httpServer.stop(0)
        executor.shutdownNow()
    }

    override fun close() = stop()

    private val rpcHandler = JsonRpcHandler(state) { exchange -> hang(exchange) }
    private val adminHandler = AdminHandler(state, stream)

    private fun handle(exchange: HttpExchange) {
        try {
            val path = exchange.requestURI.path
            when {
                path == "/" -> rpcHandler.handle(exchange)
                path == "/admin" || path.startsWith("/admin/") -> adminHandler.handle(exchange)
                else -> HttpReplies.sendError(exchange, 404, "No endpoint at $path")
            }
        } catch (e: Exception) {
            if (!stopped.get()) {
                runCatching { HttpReplies.sendError(exchange, 500, "Fake server error: ${e.message}") }
            }
        } finally {
            exchange.close()
        }
    }

    private fun hang(exchange: HttpExchange) {
        // Mode HANG: no answer until the server stops or the hang limit ends; the client gives up first.
        hangRelease.await(HANG_LIMIT_MINUTES, TimeUnit.MINUTES)
        exchange.close()
    }

    companion object {
        private const val HANG_LIMIT_MINUTES = 10L

        /**
         * Starts a fake server on 127.0.0.1 with the [snapshot]. Port 0 (the default) takes a free port; read it
         * from [url] or [port]. The WebSocket stream starts on [wsPort] (0: a free port); read it from [wsUrl].
         */
        fun start(
            snapshot: Snapshot = Snapshot.EMPTY,
            port: Int = 0,
            wsPort: Int = 0,
        ): FakeRpcServer {
            val state = FakeRpcState(snapshot)
            val stream = StreamHub.start(state, wsPort)
            val httpServer =
                try {
                    HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0)
                } catch (e: Exception) {
                    stream.shutdown()
                    throw e
                }
            val executor = Executors.newVirtualThreadPerTaskExecutor()
            httpServer.executor = executor
            val server = FakeRpcServer(httpServer, executor, state, stream)
            httpServer.createContext("/") { exchange -> server.handle(exchange) }
            httpServer.start()
            return server
        }
    }
}
