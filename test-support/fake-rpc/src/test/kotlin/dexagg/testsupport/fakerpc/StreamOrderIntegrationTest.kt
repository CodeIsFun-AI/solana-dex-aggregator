package dexagg.testsupport.fakerpc

import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A plain JDK WebSocket client for [StreamOrderIntegrationTest]. It keeps the first [KEPT_MESSAGES] messages of
 * its connection and drops the rest, so that a test can let the slot change or an account be put again and again
 * without piling messages up in memory.
 */
private class OrderClient private constructor(
    private val socket: WebSocket,
    private val received: LinkedBlockingQueue<JsonNode>,
) : AutoCloseable {
    private var nextId = 1

    /** Sends a JSON-RPC request and returns its id. */
    fun request(
        method: String,
        vararg params: Any?,
    ): Int {
        val id = nextId++
        val call = mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params.toList())
        socket.sendText(mapper.writeValueAsString(call), true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        return id
    }

    /** One of the first kept messages, waiting at most [timeoutMillis] for it; `null` when none came. */
    fun next(timeoutMillis: Long): JsonNode? = received.poll(timeoutMillis, TimeUnit.MILLISECONDS)

    override fun close() {
        runCatching { socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS) }
        socket.abort()
    }

    companion object {
        const val TIMEOUT_SECONDS = 10L

        /** The answer and up to seven notifications: more is not needed to see whether a notification came first. */
        private const val KEPT_MESSAGES = 8

        fun connect(url: URI): OrderClient {
            val received = LinkedBlockingQueue<JsonNode>()
            val listener =
                object : WebSocket.Listener {
                    private val partial = StringBuilder()
                    private var kept = 0

                    override fun onText(
                        webSocket: WebSocket,
                        data: CharSequence,
                        last: Boolean,
                    ): CompletionStage<*>? {
                        if (kept < KEPT_MESSAGES) {
                            partial.append(data)
                            if (last) {
                                kept += 1
                                received.add(mapper.readTree(partial.toString()))
                                partial.setLength(0)
                            }
                        }
                        webSocket.request(1)
                        return null
                    }

                    override fun onError(
                        webSocket: WebSocket,
                        error: Throwable,
                    ) {
                    }
                }
            val socket =
                HttpClient
                    .newHttpClient()
                    .newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                    .buildAsync(url, listener)
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return OrderClient(socket, received)
        }
    }
}

/**
 * The order in which the fake stream sends its messages: the answer to a subscribe request goes out before any
 * notification of that subscription, also when the slot changes or an account is put at the same moment on
 * another thread (architecture.md 4.4, fixed detail "Order of an answer and notifications"; SOLANADEXA-106).
 */
class StreamOrderIntegrationTest {
    private lateinit var server: FakeRpcServer
    private val clients = mutableListOf<OrderClient>()
    private val program = TestAddresses.address(7)

    /** Many connections, so that the race with the other threads is likely to happen on a fault. */
    private val clientCount = 50

    /** The account order is checked in several rounds: one subscribe burst is less likely to meet the fault. */
    private val rounds = 3

    @BeforeTest
    fun start() {
        server = FakeRpcServer.start(Snapshot(slot = 100, epoch = 1))
    }

    @AfterTest
    fun stop() {
        clients.forEach { runCatching { it.close() } }
        server.stop()
    }

    private fun connect(): OrderClient = OrderClient.connect(server.wsUrl).also { clients += it }

    private fun awaitCondition(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(OrderClient.TIMEOUT_SECONDS)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    /** Runs [work] again and again on [threads] threads, with no pause, until the [Hammer] is closed. */
    private class Hammer(
        private val stop: AtomicBoolean,
        private val threads: List<Thread>,
    ) : AutoCloseable {
        override fun close() {
            stop.set(true)
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(OrderClient.TIMEOUT_SECONDS)) }
        }
    }

    private fun hammer(
        name: String,
        threads: Int,
        work: () -> Unit,
    ): Hammer {
        val stop = AtomicBoolean(false)
        val started =
            (1..threads).map { index ->
                Thread(
                    {
                        while (!stop.get()) work()
                    },
                    "$name-$index",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        return Hammer(stop, started)
    }

    // ---- slot order

    @Test
    fun `in UP the answer to slotSubscribe goes out before its first slotNotification while the slot changes`() {
        checkSlotOrder(StreamMode.UP)
    }

    @Test
    fun `in DROP the answer to slotSubscribe goes out before its first slotNotification while the slot changes`() {
        checkSlotOrder(StreamMode.DROP)
    }

    private fun checkSlotOrder(mode: StreamMode) {
        server.streamMode = mode
        val slot = AtomicLong(10_000)
        // The connections open before the slot starts changing, so that a busy stream does not slow a handshake.
        val connections = (1..clientCount).map { connect() }
        val broken = mutableListOf<String>()
        // The slot keeps changing while the clients send their subscribe requests, and the test reads their first
        // messages at once.
        hammer("slot-change", 1) { server.slot = slot.incrementAndGet() }.use {
            connections.forEachIndexed { index, client ->
                val requestId = client.request("slotSubscribe")
                awaitCondition("slot subscription ${index + 1} of mode $mode is counted") {
                    server.streamSubscriptionCount("slotSubscribe") == index + 1
                }
                broken += listOfNotNull(checkAnswerBeforeNotification(client, requestId, "slotNotification"))
            }
        }
        assertTrue(broken.isEmpty(), "${broken.size} of $clientCount connections broke the order: ${broken.joinToString("; ")}")
    }

    // ---- account order

    @Test
    fun `the answer to programSubscribe goes out before its first programNotification while accounts are put`() {
        server.streamMode = StreamMode.UP
        val accounts =
            (0 until 10).map { index ->
                FakeAccount(TestAddresses.address(20, index), program, 1_000_000, false, ByteArray(8) { it.toByte() })
            }
        val next = AtomicLong(0)
        val broken = mutableListOf<String>()
        // Several rounds make the moment of the fault more likely to be met. The connections of a round open
        // before its puts start and close after it, so that a busy stream does not slow a handshake.
        repeat(rounds) {
            val connections = (1..clientCount).map { connect() }
            hammer("account-put", 6) { server.putAccount(accounts[(next.getAndIncrement() % accounts.size).toInt()]) }.use {
                connections.forEachIndexed { index, client ->
                    val requestId =
                        client.request(
                            "programSubscribe",
                            program,
                            // An empty data slice keeps each notification small, so that the puts keep coming fast.
                            mapOf("encoding" to "base64", "dataSlice" to mapOf("offset" to 0, "length" to 0)),
                        )
                    awaitCondition("program subscription ${index + 1} is counted") {
                        server.streamSubscriptionCount("programSubscribe") == index + 1
                    }
                    broken += listOfNotNull(checkAnswerBeforeNotification(client, requestId, "programNotification"))
                }
            }
            connections.forEach { runCatching { it.close() } }
            clients.removeAll(connections.toSet())
            awaitCondition("the subscriptions of the round are gone") {
                server.streamSubscriptionCount("programSubscribe") == 0
            }
        }
        assertTrue(
            broken.isEmpty(),
            "${broken.size} of ${rounds * clientCount} connections broke the order: ${broken.joinToString("; ")}",
        )
    }

    /**
     * Reads the first messages of [client] and checks that the answer to its subscribe request came before the
     * first notification of that subscription, and that every notification that arrived carries the subscription
     * id of the answer. Returns `null` when the order is right, or a description of what went wrong.
     */
    private fun checkAnswerBeforeNotification(
        client: OrderClient,
        requestId: Int,
        notificationMethod: String,
    ): String? {
        val first = client.next(WAIT_MILLIS) ?: return "No message came to the client of request $requestId"
        if (first.get("id")?.intValue() != requestId) {
            return "The first message after the request $requestId is $first, not its answer"
        }
        val subscriptionId =
            first.get("result")?.takeIf { it.isIntegralNumber }?.longValue()
                ?: return "The answer to the request $requestId has no subscription id: $first"
        var notifications = 0
        // The first notification is waited for; any later one is checked too when it has already arrived.
        while (true) {
            val notification = client.next(if (notifications == 0) WAIT_MILLIS else 0) ?: break
            if (notification.get("method")?.stringValue() != notificationMethod) {
                return "The message ${notifications + 1} after the answer to request $requestId is $notification"
            }
            if (notification.get("params")?.get("subscription")?.longValue() != subscriptionId) {
                return "A $notificationMethod after the answer to request $requestId carries another subscription: $notification"
            }
            notifications += 1
        }
        return if (notifications == 0) "No $notificationMethod came after the answer to request $requestId" else null
    }

    // ---- a subscription asked for in SILENT

    @Test
    fun `a slot subscription asked for in SILENT gets no answer and gets slot notifications when the mode is UP again`() {
        server.streamMode = StreamMode.SILENT
        val client = connect()
        val requestId = client.request("slotSubscribe")
        awaitCondition("the SILENT slot subscription is counted") { server.streamSubscriptionCount("slotSubscribe") == 1 }

        server.streamMode = StreamMode.UP
        server.slot = 4242

        val message = client.next(WAIT_MILLIS) ?: fail("No slotNotification came after the mode was UP again")
        assertEquals(
            null,
            message.get("id"),
            "No answer may come to the SILENT request $requestId, but the first message was $message",
        )
        assertEquals(
            "slotNotification",
            message.get("method")?.stringValue(),
            "The first message after the mode was UP again must be a slotNotification, but was $message",
        )
        assertEquals(
            4242,
            message
                .get("params")
                ?.get("result")
                ?.get("slot")
                ?.longValue(),
            "The slotNotification carries another slot: $message",
        )
        assertTrue(
            message
                .get("params")
                ?.get("subscription")
                ?.isIntegralNumber == true,
            "The slotNotification has no subscription id: $message",
        )
    }

    companion object {
        private const val WAIT_MILLIS = OrderClient.TIMEOUT_SECONDS * 1000
    }
}
