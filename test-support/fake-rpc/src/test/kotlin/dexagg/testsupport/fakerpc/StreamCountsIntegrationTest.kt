package dexagg.testsupport.fakerpc

import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The exact counts of the fake stream and the moment its answers are decided (architecture.md 4.4, fixed details
 * "GET /admin/stream" and "When an answer is decided"; SOLANADEXA-82).
 */
class StreamCountsIntegrationTest {
    private lateinit var server: FakeRpcServer
    private lateinit var http: TestHttp
    private val clients = mutableListOf<StreamClient>()

    private val program = TestAddresses.address(7)

    @BeforeTest
    fun start() {
        server = FakeRpcServer.start(Snapshot(slot = 100, epoch = 1))
        http = TestHttp(server.url)
    }

    @AfterTest
    fun stop() {
        clients.forEach { runCatching { it.close() } }
        server.stop()
    }

    private fun connect(): StreamClient = StreamClient.connect(server.wsUrl).also { clients += it }

    private fun streamJson() = http.send("GET", "/admin/stream").json

    /** Waits until [condition] holds, checking again and again for at most [limitMillis]. */
    private fun awaitCondition(
        what: String,
        limitMillis: Long = 5000,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMillis)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in $limitMillis ms: $what")
            Thread.onSpinWait()
        }
    }

    /** Checks that [condition] holds at every check in a window of [millis] milliseconds. */
    private fun assertHoldsFor(
        what: String,
        millis: Long = 1000,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (System.nanoTime() < end) {
            if (!condition()) fail("Did not hold: $what")
            Thread.onSpinWait()
        }
    }

    private fun countsAreZero(): Boolean =
        server.streamConnectionCount() == 0 &&
            server.streamSubscriptionCount("programSubscribe") == 0 &&
            server.streamSubscriptionCount("slotSubscribe") == 0

    /** Checks that the Kotlin counts and `GET /admin/stream` show the same numbers. */
    private fun assertSameCounts() {
        val status = streamJson()
        assertEquals(server.streamConnectionCount(), status.get("connections").intValue(), "Connections in $status")
        for (method in listOf("programSubscribe", "slotSubscribe")) {
            assertEquals(
                server.streamSubscriptionCount(method),
                status.get("subscriptions").get(method).intValue(),
                "$method subscriptions in $status",
            )
        }
    }

    private fun subscribeRequest(id: Int): String =
        mapper.writeValueAsString(
            mapOf(
                "jsonrpc" to "2.0",
                "id" to id,
                "method" to "programSubscribe",
                "params" to listOf(program, mapOf("encoding" to "base64")),
            ),
        )

    /** A listener that keeps every message and notices the close; the test looks at the counts, not the messages. */
    private fun quietListener(): WebSocket.Listener =
        object : WebSocket.Listener {
            override fun onText(
                webSocket: WebSocket,
                data: CharSequence,
                last: Boolean,
            ): CompletionStage<*>? {
                webSocket.request(1)
                return null
            }

            override fun onError(
                webSocket: WebSocket,
                error: Throwable,
            ) {
            }
        }

    /** Waits for the socket to open, sends one subscribe request, and aborts it at once. */
    private fun abortWithSubscribe(
        socketFuture: CompletableFuture<WebSocket>,
        id: Int,
    ) {
        val socket = runCatching { socketFuture.get(10, TimeUnit.SECONDS) }.getOrNull() ?: return
        runCatching { socket.sendText(subscribeRequest(id), true).get(2, TimeUnit.SECONDS) }
        socket.abort()
    }

    @Test
    fun `quick aborts leave no connection and no subscription counted`() {
        val random = Random(20261109L)
        val shared = HttpClient.newHttpClient()
        val cases = 300

        // Each connection sends one programSubscribe and is ended 0 to 4 ms after the connect starts: by abort()
        // once it is open, and by shutdownNow() of its HttpClient while the handshake may still run (as the
        // product session's close() does).
        repeat(cases) { index ->
            val delayMillis = random.nextLong(5)
            val startedAt = System.nanoTime()
            val deadline = startedAt + TimeUnit.MILLISECONDS.toNanos(delayMillis)
            val endByShutdown = index % 2 == 1
            val client = if (endByShutdown) HttpClient.newHttpClient() else shared
            val socketFuture: CompletableFuture<WebSocket> =
                client
                    .newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .buildAsync(server.wsUrl, quietListener())

            while (System.nanoTime() < deadline) Thread.onSpinWait()

            if (endByShutdown) {
                if (socketFuture.isDone && !socketFuture.isCompletedExceptionally) {
                    abortWithSubscribe(socketFuture, index)
                } else {
                    // Ends a handshake that is still pending, as the product session's close() does. A connection
                    // that opens just after the shutdown is aborted, as the product session aborts it too.
                    client.shutdownNow()
                    socketFuture.whenComplete { socket, error -> if (error == null) socket.abort() }
                }
            } else {
                // The shared client ends every connection by abort(), also when it opened after the deadline.
                abortWithSubscribe(socketFuture, index)
            }
        }
        shared.shutdownNow()

        awaitCondition("the counts reach 0 after 300 quick aborts") { countsAreZero() }
        assertHoldsFor("the counts stay 0 after the aborts") { countsAreZero() }
        assertSameCounts()
    }

    @Test
    fun `subscribe requests in SILENT are counted, their answers are decided there, and a later UP shows them`() {
        val client = connect()
        client.subscribe("slotSubscribe")
        server.streamMode = StreamMode.SILENT

        val silentProgramId = client.request("programSubscribe", program, mapOf("encoding" to "base64"))
        val silentSlotId = client.request("slotSubscribe")

        // When the count shows a subscription, its answer is already decided: it was decided in SILENT.
        awaitCondition("the SILENT subscriptions are counted") {
            server.streamSubscriptionCount("programSubscribe") == 1 &&
                server.streamSubscriptionCount("slotSubscribe") == 2
        }
        assertSameCounts()

        server.streamMode = StreamMode.UP
        // A later event ends the check: the answer to a new request on the same connection. Any answer to a
        // SILENT request would come before it, in the same order.
        val afterId = client.request("slotSubscribe")
        val message = client.next()
        assertEquals(
            afterId,
            message.get("id")?.intValue(),
            "The first message after SILENT is the answer to the later call, not $message " +
                "(silent ids $silentProgramId and $silentSlotId)",
        )
        assertEquals(3, server.streamSubscriptionCount("slotSubscribe"))
    }
}
