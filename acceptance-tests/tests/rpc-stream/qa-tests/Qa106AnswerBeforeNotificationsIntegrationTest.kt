package dexagg.testsupport.fakerpc.qa106

// QA acceptance tests for SOLANADEXA-106: the fake stream sends the answer to a subscription before any
// notification of that subscription (architecture.md 4.4, fixed detail "Order of an answer and notifications").
// Written by QA from the task's technical acceptance criteria, before reading the implementation. They use only
// the fake server's public control (FakeRpcServer, Snapshot, StreamMode, FakeAccount) and plain JDK WebSocket
// clients, as an outside caller uses the stream.
//
// Scenarios (from the task's technical acceptance criteria):
//   Q-106-1  In stream mode UP, with one thread changing the slot with no pause, 50 clients each open a
//            connection and send one slotSubscribe. On every connection the answer comes before the first
//            slotNotification, and every slotNotification carries the subscription id of that answer.
//   Q-106-2  The same in stream mode DROP.
//   Q-106-3  In stream mode UP, with six threads putting a matching account with no pause, 50 clients each
//            open a connection and send one programSubscribe. On every connection the answer comes before the
//            first programNotification, and every programNotification carries the subscription id of the answer.
//   Q-106-4  In stream mode SILENT, a slotSubscribe gets no answer, and it gets slot notifications after the
//            mode is UP again.

import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import dexagg.testsupport.fakerpc.StreamMode
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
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
 * A plain JDK WebSocket client for the order tests. It keeps the first [KEPT_MESSAGES] messages of its connection
 * and drops the rest, so that a stream that changes with no pause does not pile messages up in memory. The JDK
 * client hands the messages to the listener in the order the server sent them, so the queue is the send order.
 */
private class OrderClient private constructor(
    private val socket: WebSocket,
    private val inbox: LinkedBlockingQueue<JsonNode>,
) : AutoCloseable {
    private var nextId = 1

    /** Sends a JSON-RPC request and returns its id. */
    fun request(
        method: String,
        vararg params: Any?,
    ): Int {
        val id = nextId++
        val call = mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params.toList())
        socket.sendText(MAPPER.writeValueAsString(call), true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        return id
    }

    /** The next message, waiting at most [timeoutMillis] for it; `null` when none came. */
    fun next(timeoutMillis: Long): JsonNode? = inbox.poll(timeoutMillis, TimeUnit.MILLISECONDS)

    override fun close() {
        // A flooded connection need not finish a close handshake: aborting ends it at once, and the test only
        // wants the connection gone before the stream stops changing.
        runCatching { socket.abort() }
    }

    companion object {
        const val TIMEOUT_SECONDS = 20L

        private const val KEPT_MESSAGES = 64

        private val MAPPER: JsonMapper = JsonMapper.builder().build()

        fun connect(url: URI): OrderClient {
            val inbox = LinkedBlockingQueue<JsonNode>()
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
                                inbox.add(MAPPER.readTree(partial.toString()))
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
            return OrderClient(socket, inbox)
        }
    }
}

class Qa106AnswerBeforeNotificationsIntegrationTest {
    private lateinit var server: FakeRpcServer
    private val clients = mutableListOf<OrderClient>()

    /** The criterion asks for a number of clients that makes the race likely; 50 as the task's example. */
    private val clientCount = 50

    @BeforeTest
    fun start() {
        server = FakeRpcServer.start(Snapshot(slot = 1_000, epoch = 1))
    }

    @AfterTest
    fun stop() {
        clients.forEach { runCatching { it.close() } }
        server.stop()
    }

    // ---------- Q-106-1 and Q-106-2 ----------

    @Test
    fun `Q-106-1 in UP the answer to slotSubscribe comes before its first slotNotification while the slot changes`() {
        checkSlotOrder(StreamMode.UP)
    }

    @Test
    fun `Q-106-2 in DROP the answer to slotSubscribe comes before its first slotNotification while the slot changes`() {
        checkSlotOrder(StreamMode.DROP)
    }

    private fun checkSlotOrder(mode: StreamMode) {
        server.streamMode = mode
        // The connections open before the slot starts changing, so that a busy stream does not slow a handshake.
        val connections = (1..clientCount).map { connect() }
        val changed =
            hammer("slot-change", 2) {
                var slot = 10_000L
                while (true) server.slot = ++slot
            }
        // The test thread changes the slot at once when it sees a subscription in the count, as the task's
        // report describes. That is the moment when a notification can overtake the answer in the old code.
        val slotFromTestThread = AtomicLong(50_000)
        val failures = mutableListOf<String>()
        try {
            connections.forEachIndexed { index, client ->
                val requestId = client.request("slotSubscribe")
                awaitCondition("slot subscription ${index + 1} of mode $mode is counted") {
                    server.streamSubscriptionCount("slotSubscribe") == index + 1
                }
                server.slot = slotFromTestThread.incrementAndGet()
                checkAnswerBeforeNotifications(client, requestId, "slotNotification")?.let {
                    failures += "connection ${index + 1}: $it"
                }
            }
        } finally {
            // Closing the connections first lets a send that a flooded connection holds up end, so that the
            // hammer thread stops at its next loop turn.
            connections.forEach { runCatching { it.close() } }
            clients.removeAll(connections.toSet())
            changed.close()
        }
        assertTrue(
            failures.isEmpty(),
            "${failures.size} of $clientCount connections of mode $mode broke the order: ${failures.joinToString("; ")}",
        )
    }

    // ---------- Q-106-3 ----------

    @Test
    fun `Q-106-3 the answer to programSubscribe comes before its first programNotification while accounts are put`() {
        server.streamMode = StreamMode.UP
        val program = address(7)
        val dataSize = 32
        val accounts =
            (0 until 10).map { index ->
                FakeAccount(address(20, index), program, 1_000_000, false, ByteArray(dataSize) { (it + index).toByte() })
            }
        val connections = (1..clientCount).map { connect() }
        val putters =
            hammer("account-put", 8) { threadIndex ->
                var next = threadIndex
                while (true) {
                    server.putAccount(accounts[next % accounts.size])
                    next += 8
                }
            }
        // The test thread puts an account at once when it sees a subscription in the count, as the task's report
        // describes. That is the moment when a notification can overtake the answer in the old code.
        val putFromTestThread = AtomicLong(0)
        val failures = mutableListOf<String>()
        try {
            connections.forEachIndexed { index, client ->
                val requestId =
                    client.request(
                        "programSubscribe",
                        program,
                        mapOf(
                            "encoding" to "base64",
                            "filters" to listOf(mapOf("dataSize" to dataSize)),
                            // An empty data slice keeps each notification small; the order does not depend on data.
                            "dataSlice" to mapOf("offset" to 0, "length" to 0),
                        ),
                    )
                awaitCondition("program subscription ${index + 1} is counted") {
                    server.streamSubscriptionCount("programSubscribe") == index + 1
                }
                server.putAccount(accounts[(putFromTestThread.getAndIncrement() % accounts.size).toInt()])
                checkAnswerBeforeNotifications(client, requestId, "programNotification")?.let {
                    failures += "connection ${index + 1}: $it"
                }
            }
        } finally {
            connections.forEach { runCatching { it.close() } }
            clients.removeAll(connections.toSet())
            putters.close()
        }
        assertTrue(
            failures.isEmpty(),
            "${failures.size} of $clientCount connections broke the order: ${failures.joinToString("; ")}",
        )
    }

    // ---------- Q-106-4 ----------

    @Test
    fun `Q-106-4 a slot subscription asked for in SILENT gets no answer and gets slot notifications when the mode is UP again`() {
        server.streamMode = StreamMode.SILENT
        val client = connect()
        val requestId = client.request("slotSubscribe")
        awaitCondition("the SILENT slot subscription is counted") {
            server.streamSubscriptionCount("slotSubscribe") == 1
        }

        server.streamMode = StreamMode.UP
        server.slot = 4_242

        val first = client.next(WAIT_MILLIS) ?: fail("No message came after the mode was UP again")
        assertTrue(
            first.get("id") == null || first.get("id").isNull,
            "No answer may come to the SILENT request $requestId, but the first message was $first",
        )
        assertEquals("slotNotification", first.get("method")?.stringValue(), "The first message must be a slotNotification: $first")
        assertEquals(
            4_242L,
            first
                .get("params")
                ?.get("result")
                ?.get("slot")
                ?.longValue(),
            "The notification carries another slot: $first",
        )
        val subscriptionId =
            first
                .get("params")
                ?.get("subscription")
                ?.takeIf { it.isIntegralNumber }
                ?.longValue()
                ?: fail("The slotNotification has no subscription id: $first")

        // The order fixed detail says that any answer goes out before a notification. The first message is the
        // notification, so the answer never came. A later answer would still break the criterion.
        var buffered = client.next(0)
        while (buffered != null) {
            assertTrue(
                buffered.get("id") == null || buffered.get("id").isNull,
                "An answer to the SILENT request $requestId came late: $buffered",
            )
            assertEquals(
                subscriptionId,
                buffered.get("params")?.get("subscription")?.longValue(),
                "A message of another subscription came: $buffered",
            )
            buffered = client.next(0)
        }
    }

    // ---------- helpers ----------

    private fun connect(): OrderClient = OrderClient.connect(server.wsUrl).also { clients += it }

    /**
     * Reads the first messages of [client] and checks that the answer to [requestId] came before the first
     * notification, that at least one notification came, and that every notification carries the subscription id
     * of the answer. Returns `null` when the order is right, or a description of what went wrong.
     */
    private fun checkAnswerBeforeNotifications(
        client: OrderClient,
        requestId: Int,
        notificationMethod: String,
    ): String? {
        val first = client.next(WAIT_MILLIS) ?: return "no message came to the client of request $requestId"
        if (first.get("id")?.intValue() != requestId) {
            return "the first message after request $requestId is $first, not its answer"
        }
        val subscriptionId =
            first.get("result")?.takeIf { it.isIntegralNumber }?.longValue()
                ?: return "the answer to request $requestId has no subscription id: $first"
        var notifications = 0
        while (true) {
            // The first notification is waited for; later ones are checked only when they have already arrived.
            val message = client.next(if (notifications == 0) WAIT_MILLIS else 0) ?: break
            if (message.get("method")?.stringValue() != notificationMethod) {
                return "message ${notifications + 1} after the answer to request $requestId is $message"
            }
            if (message.get("params")?.get("subscription")?.longValue() != subscriptionId) {
                return "a $notificationMethod after the answer to request $requestId carries another subscription: $message"
            }
            notifications += 1
        }
        if (notifications == 0) return "no $notificationMethod came after the answer to request $requestId"
        return null
    }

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

    /** Runs [work] again and again, with no pause, on [threads] threads until the returned [Hammer] is closed. */
    private class Hammer(
        private val stop: AtomicBoolean,
        private val threads: List<Thread>,
    ) : AutoCloseable {
        override fun close() {
            stop.set(true)
            // A stream that changes with no pause fills the connections, and a send of the last change can be
            // held up for a while. The hammer must be off before the server stops, so wait for every thread.
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(OrderClient.TIMEOUT_SECONDS)) }
        }
    }

    private fun hammer(
        name: String,
        threads: Int,
        work: (Int) -> Unit,
    ): Hammer {
        val stop = AtomicBoolean(false)
        val started =
            (1..threads).map { index ->
                Thread(
                    {
                        while (!stop.get()) work(index)
                    },
                    "$name-$index",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        return Hammer(stop, started)
    }

    private fun address(
        fill: Int,
        last: Int = fill,
    ): String = encodeBase58(ByteArray(32) { if (it == 31) last.toByte() else fill.toByte() })

    private fun encodeBase58(bytes: ByteArray): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = BigInteger(1, bytes)
        val text = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (number.signum() > 0) {
            val (quotient, remainder) = number.divideAndRemainder(base)
            text.append(alphabet[remainder.toInt()])
            number = quotient
        }
        bytes.takeWhile { it == 0.toByte() }.forEach { _ -> text.append('1') }
        return text.reverse().toString()
    }

    companion object {
        private const val WAIT_MILLIS = OrderClient.TIMEOUT_SECONDS * 1000
    }
}
