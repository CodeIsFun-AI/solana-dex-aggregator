package dexagg.testsupport.fakerpc.qa082

// QA acceptance tests for SOLANADEXA-82: exact stream counts of the fake RPC server, and answers decided when a
// request is handled (architecture.md 4.4). Written by QA from the task's criteria, using only the public Kotlin
// API of the fake server (`FakeRpcServer`, `StreamMode`), a plain JDK WebSocket client, and `GET /admin/stream`.
// The spec `acceptance-tests/tests/fake-rpc/solanadexa-82-kotlin-counts.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.
//
// Q-082-4  the Kotlin counts (`streamConnectionCount`, `streamSubscriptionCount`) and `GET /admin/stream` give
//          the same numbers: empty, while two subscriptions are counted in SILENT, and after a quick abort.
// Q-082-5  300 quick aborts by a plain JDK client (abort() after the socket opens, and shutdownNow() of its
//          HttpClient while the handshake may still run): the connection count and both subscription counts
//          reach 0 within 5 seconds and stay 0, in the Kotlin counts and in `GET /admin/stream`.

import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamMode
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Qa082StreamCountsIntegrationTest {
    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val program = "11111111111111111111111111111111"
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val clients = mutableListOf<HttpClient>()
    private val sockets = mutableListOf<WebSocket>()

    private data class Counts(
        val connections: Int,
        val program: Int,
        val slot: Int,
    ) {
        override fun toString(): String = "connections=$connections programSubscribe=$program slotSubscribe=$slot"
    }

    /** The counts of `GET /admin/stream`, exactly as an outside caller reads them. */
    private fun adminCounts(server: FakeRpcServer): Counts {
        val request =
            HttpRequest
                .newBuilder(URI.create("${server.url}admin/stream"))
                .GET()
                .timeout(Duration.ofSeconds(10))
                .build()
        val answer = http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        val json: JsonNode = mapper.readTree(answer.body())
        return Counts(
            json.get("connections").intValue(),
            json.get("subscriptions").get("programSubscribe").intValue(),
            json.get("subscriptions").get("slotSubscribe").intValue(),
        )
    }

    /** The counts of the Kotlin API. */
    private fun kotlinCounts(server: FakeRpcServer): Counts =
        Counts(
            server.streamConnectionCount(),
            server.streamSubscriptionCount("programSubscribe"),
            server.streamSubscriptionCount("slotSubscribe"),
        )

    private fun sameCounts(server: FakeRpcServer): Counts {
        val kotlin = kotlinCounts(server)
        val admin = adminCounts(server)
        assertEquals(admin, kotlin, "the Kotlin counts and GET /admin/stream must agree")
        return kotlin
    }

    /** Waits with a time limit until both the Kotlin counts and the admin counts are [expected]. */
    private fun awaitCounts(
        server: FakeRpcServer,
        what: String,
        expected: Counts,
        timeoutMs: Long = 5000,
    ) {
        await(what, timeoutMs) { kotlinCounts(server) == expected && adminCounts(server) == expected }
    }

    /** Checks, for a bounded window, that both the Kotlin counts and the admin counts stay at [expected]. */
    private fun staysAt(
        server: FakeRpcServer,
        what: String,
        expected: Counts,
        windowMs: Long = 1500,
    ) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(windowMs)
        while (System.nanoTime() < end) {
            assertEquals(expected, kotlinCounts(server), "$what (Kotlin counts)")
            assertEquals(expected, adminCounts(server), "$what (GET /admin/stream)")
            Thread.sleep(50)
        }
    }

    private fun await(
        what: String,
        timeoutMs: Long = 5000,
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < end) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue(condition(), what)
    }

    private class Collector : WebSocket.Listener {
        val messages = CopyOnWriteArrayList<String>()

        override fun onText(
            webSocket: WebSocket,
            data: CharSequence,
            last: Boolean,
        ): CompletionStage<*>? {
            messages.add(data.toString())
            webSocket.request(1)
            return null
        }
    }

    private fun connect(server: FakeRpcServer): Pair<WebSocket, Collector> {
        val client = HttpClient.newHttpClient()
        clients += client
        val collector = Collector()
        val socket = client.newWebSocketBuilder().buildAsync(server.wsUrl, collector).get(10, TimeUnit.SECONDS)
        sockets += socket
        return socket to collector
    }

    private fun subscribeRequest(
        id: Int,
        method: String,
        params: List<Any>,
    ): String {
        val config = mapOf("encoding" to "base64", "commitment" to "confirmed", "filters" to emptyList<Any>())
        val paramsJson = if (method == "programSubscribe") listOf(program, config) else params
        return mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to paramsJson))
    }

    private fun send(
        socket: WebSocket,
        text: String,
    ) {
        socket.sendText(text, true).get(10, TimeUnit.SECONDS)
    }

    @Test
    fun `Q-082-4 Kotlin counts and GET admin stream give the same numbers, through SILENT and after a quick abort`() {
        val server = FakeRpcServer.start()
        try {
            assertEquals(Counts(0, 0, 0), sameCounts(server))
            server.streamMode = StreamMode.SILENT
            val (socket, collector) = connect(server)
            send(socket, subscribeRequest(1, "programSubscribe", emptyList()))
            send(socket, subscribeRequest(2, "slotSubscribe", emptyList()))
            awaitCounts(server, "the SILENT subscriptions are counted", Counts(1, 1, 1))
            assertEquals(adminCounts(server), kotlinCounts(server))

            // The answer of each was decided in SILENT and never comes; a later
            // request on the same connection is answered, and nothing else is.
            server.streamMode = StreamMode.UP
            send(socket, subscribeRequest(3, "slotSubscribe", emptyList()))
            await("the later request is answered") { collector.messages.any { it.contains("\"id\":3") } }
            assertTrue(collector.messages.none { it.contains("\"id\":1") || it.contains("\"id\":2") }, collector.messages.toString())

            // A quick abort takes both the connection and its subscriptions out.
            socket.abort()
            awaitCounts(server, "both counts reach 0 within 5 seconds", Counts(0, 0, 0))
            staysAt(server, "both counts stay 0", Counts(0, 0, 0))
            assertEquals(adminCounts(server), kotlinCounts(server))
        } finally {
            clients.forEach { it.shutdownNow() }
            server.stop()
        }
    }

    @Test
    fun `Q-082-5 300 quick aborts by a JDK client leave no count in the Kotlin counts or in GET admin stream`() {
        val server = FakeRpcServer.start()
        try {
            repeat(300) { index ->
                val client = HttpClient.newHttpClient()
                val collector = Collector()
                val future: CompletableFuture<WebSocket> = client.newWebSocketBuilder().buildAsync(server.wsUrl, collector)
                if (index % 2 == 0) {
                    // Abort after the socket opens: send one programSubscribe, then abort.
                    val socket = future.get(10, TimeUnit.SECONDS)
                    runCatching { socket.sendText(subscribeRequest(1, "programSubscribe", emptyList()), true) }
                    Thread.sleep(Random.nextLong(0, 5))
                    socket.abort()
                } else {
                    // Abort while the handshake may still run, as the product session's close() does.
                    Thread.sleep(Random.nextLong(0, 5))
                    future.cancel(true)
                }
                client.shutdownNow()
            }
            awaitCounts(server, "both counts reach 0 within 5 seconds", Counts(0, 0, 0))
            staysAt(server, "both counts stay 0", Counts(0, 0, 0))
            assertEquals(adminCounts(server), kotlinCounts(server))
        } finally {
            clients.forEach { it.shutdownNow() }
            server.stop()
        }
    }
}
