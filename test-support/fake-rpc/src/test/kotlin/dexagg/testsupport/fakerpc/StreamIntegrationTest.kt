package dexagg.testsupport.fakerpc

import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** A WebSocket client for the stream of the fake server: the JDK client, as the product uses it. */
internal class StreamClient private constructor(
    private val socket: WebSocket,
    private val messages: LinkedBlockingQueue<JsonNode>,
    val closed: CompletableFuture<Int>,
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

    fun sendRaw(text: String) {
        socket.sendText(text, true).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    /** The next message, waiting at most the time limit for it. */
    fun next(): JsonNode = messages.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS) ?: fail("No message came within $TIMEOUT_SECONDS seconds")

    /** The next message, waiting at most [timeoutMillis] for it; `null` when none came. */
    fun nextWithin(timeoutMillis: Long): JsonNode? = messages.poll(timeoutMillis, TimeUnit.MILLISECONDS)

    /** Sends a request and returns its answer, which is the next message. */
    fun call(
        method: String,
        vararg params: Any?,
    ): JsonNode {
        val id = request(method, *params)
        val answer = next()
        assertEquals(id, answer.get("id")?.intValue(), "Answer id in $answer")
        return answer
    }

    /** The subscription id of a confirmed subscribe call. */
    fun subscribe(
        method: String,
        vararg params: Any?,
    ): Long {
        val answer = call(method, *params)
        val id = answer.get("result")
        assertTrue(id != null && id.isIntegralNumber, "Subscription id in $answer")
        return id.longValue()
    }

    override fun close() {
        runCatching { socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS) }
        socket.abort()
    }

    companion object {
        const val TIMEOUT_SECONDS = 10L

        fun connect(url: URI): StreamClient {
            val messages = LinkedBlockingQueue<JsonNode>()
            val closed = CompletableFuture<Int>()
            val listener =
                object : WebSocket.Listener {
                    private val partial = StringBuilder()

                    override fun onText(
                        webSocket: WebSocket,
                        data: CharSequence,
                        last: Boolean,
                    ): CompletionStage<*>? {
                        partial.append(data)
                        if (last) {
                            messages.add(mapper.readTree(partial.toString()))
                            partial.setLength(0)
                        }
                        webSocket.request(1)
                        return null
                    }

                    override fun onClose(
                        webSocket: WebSocket,
                        statusCode: Int,
                        reason: String?,
                    ): CompletionStage<*>? {
                        closed.complete(statusCode)
                        return null
                    }

                    override fun onError(
                        webSocket: WebSocket,
                        error: Throwable,
                    ) {
                        closed.complete(-1)
                    }
                }
            val socket =
                HttpClient
                    .newHttpClient()
                    .newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                    .buildAsync(url, listener)
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return StreamClient(socket, messages, closed)
        }
    }
}

class StreamIntegrationTest {
    private lateinit var server: FakeRpcServer
    private lateinit var http: TestHttp
    private val clients = mutableListOf<StreamClient>()

    private val program = TestAddresses.address(7)
    private val otherProgram = TestAddresses.address(8)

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

    private fun account(
        key: Int,
        owner: String = program,
        data: ByteArray = ByteArray(8) { it.toByte() },
    ) = FakeAccount(TestAddresses.address(key), owner, 1_000_000, false, data)

    private fun awaitCondition(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(StreamClient.TIMEOUT_SECONDS)
        while (!condition()) {
            if (System.nanoTime() > limit) fail("Did not happen in time: $what")
            Thread.onSpinWait()
        }
    }

    private fun accountListJson(vararg accounts: FakeAccount): String =
        mapper.writeValueAsString(
            accounts.map {
                mapOf(
                    "pubkey" to it.pubkey,
                    "owner" to it.owner,
                    "lamports" to it.lamports,
                    "executable" to it.executable,
                    "data" to base64(it.data),
                )
            },
        )

    // ---- programSubscribe

    @Test
    fun `programSubscribe answers with a subscription id and a put account sends a programNotification with the current slot`() {
        val client = connect()
        val answer = client.call("programSubscribe", program, mapOf("encoding" to "base64", "commitment" to "confirmed"))
        assertEquals("2.0", answer.get("jsonrpc").stringValue())
        val subscriptionId = answer.get("result").longValue()

        server.slot = 4242
        // The slot change itself sends nothing: only a slot subscription gets slot messages.
        val account = account(1)
        server.putAccount(account)

        val message = client.next()
        assertEquals("programNotification", message.get("method").stringValue())
        val params = message.get("params")
        assertEquals(subscriptionId, params.get("subscription").longValue())
        assertEquals(
            4242,
            params
                .get("result")
                .get("context")
                .get("slot")
                .longValue(),
        )
        val value = params.get("result").get("value")
        assertEquals(account.pubkey, value.get("pubkey").stringValue())
        // The account has the shape of one getProgramAccounts entry.
        assertSameShape(docsExample("getProgramAccounts").get("result").get(0).get("account"), value.get("account"), "$.account")
        assertEquals(
            base64(account.data),
            value
                .get("account")
                .get("data")
                .get(0)
                .stringValue(),
        )
        assertEquals(
            "base64",
            value
                .get("account")
                .get("data")
                .get(1)
                .stringValue(),
        )
        assertEquals(program, value.get("account").get("owner").stringValue())
    }

    @Test
    fun `an account put through PUT admin accounts sends a programNotification`() {
        val client = connect()
        client.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))
        val account = account(2)

        assertEquals(204, http.send("PUT", "/admin/accounts", accountListJson(account)).status)

        val message = client.next()
        assertEquals("programNotification", message.get("method").stringValue())
        assertEquals(
            account.pubkey,
            message
                .get("params")
                .get("result")
                .get("value")
                .get("pubkey")
                .stringValue(),
        )
    }

    @Test
    fun `programSubscribe filters by owner, dataSize, and memcmp`() {
        val client = connect()
        val filters = listOf(mapOf("dataSize" to 8), mapOf("memcmp" to mapOf("offset" to 0, "bytes" to encodeBase58(byteArrayOf(9, 9)))))
        client.subscribe("programSubscribe", program, mapOf("encoding" to "base64", "filters" to filters))

        server.putAccount(account(3, owner = otherProgram, data = byteArrayOf(9, 9, 0, 0, 0, 0, 0, 0))) // other owner
        server.putAccount(account(4, data = byteArrayOf(9, 9, 0))) // wrong size
        server.putAccount(account(5, data = byteArrayOf(1, 1, 0, 0, 0, 0, 0, 0))) // wrong bytes
        val matching = account(6, data = byteArrayOf(9, 9, 0, 0, 0, 0, 0, 0))
        server.putAccount(matching)

        // The notifications come in the order of the puts, so the first one is the first account that matches.
        val message = client.next()
        assertEquals(
            matching.pubkey,
            message
                .get("params")
                .get("result")
                .get("value")
                .get("pubkey")
                .stringValue(),
        )
    }

    @Test
    fun `every matching subscription gets its own notification with its own id`() {
        val first = connect()
        val second = connect()
        val firstId = first.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))
        val secondId = second.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))
        assertTrue(firstId != secondId)

        server.putAccount(account(7))

        assertEquals(
            firstId,
            first
                .next()
                .get("params")
                .get("subscription")
                .longValue(),
        )
        assertEquals(
            secondId,
            second
                .next()
                .get("params")
                .get("subscription")
                .longValue(),
        )
    }

    @Test
    fun `programUnsubscribe answers true once and stops the notifications`() {
        val client = connect()
        val id = client.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))

        assertTrue(client.call("programUnsubscribe", id).get("result").booleanValue())
        assertEquals(false, client.call("programUnsubscribe", id).get("result").booleanValue())
        assertEquals(0, server.streamSubscriptionCount("programSubscribe"))

        server.putAccount(account(8))
        // A later answer comes after any notification would have, so it shows that none was sent.
        assertEquals(false, client.call("slotUnsubscribe", 12345).get("result").booleanValue())
    }

    // ---- slotSubscribe

    @Test
    fun `a slot change sends a slotNotification and slotUnsubscribe stops it`() {
        val client = connect()
        val id = client.subscribe("slotSubscribe")

        server.slot = 500
        val message = client.next()

        assertEquals("slotNotification", message.get("method").stringValue())
        assertEquals(id, message.get("params").get("subscription").longValue())
        val result = message.get("params").get("result")
        assertEquals(setOf("parent", "root", "slot"), result.propertyNames().toSet())
        assertEquals(500, result.get("slot").longValue())
        assertEquals(499, result.get("parent").longValue())

        assertTrue(client.call("slotUnsubscribe", id).get("result").booleanValue())
        server.slot = 501
        assertEquals(false, client.call("slotUnsubscribe", id).get("result").booleanValue()) // answer, not a slot message
    }

    @Test
    fun `slot ticks are off at start and add 1 to the slot at each interval when on`() {
        assertNull(server.slotTickMs)
        val client = connect()
        client.subscribe("slotSubscribe")

        server.setSlotTicks(20)
        val slots =
            (1..4).map {
                client
                    .next()
                    .get("params")
                    .get("result")
                    .get("slot")
                    .longValue()
            }

        assertEquals(slots.first() + 3, slots.last())
        assertEquals(slots.sorted(), slots)
        assertTrue(server.slot >= slots.last())
        assertTrue(
            http
                .rpc("getSlot")
                .json
                .get("result")
                .longValue() >= slots.last(),
        )

        server.setSlotTicks(null)
        assertNull(server.slotTickMs)
    }

    @Test
    fun `slot ticks go through the admin endpoint and null turns them off`() {
        assertEquals(204, http.post("/admin/slot-ticks", """{"intervalMs": 20}""").status)
        assertEquals(20L, server.slotTickMs)
        awaitCondition("slot ticks advance the slot") { server.slot > 100 }

        assertEquals(204, http.post("/admin/slot-ticks", """{"intervalMs": null}""").status)
        assertNull(server.slotTickMs)
    }

    // ---- stream modes

    @Test
    fun `mode SILENT keeps the connection open and sends no message at all`() {
        val client = connect()
        client.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))
        client.subscribe("slotSubscribe")

        server.streamMode = StreamMode.SILENT
        server.putAccount(account(9))
        server.slot = 600
        val silentId = client.request("slotSubscribe") // no confirmation either

        // The subscription is made even when no answer is sent; wait for it, so the switch comes after the call.
        awaitCondition("the silent call was handled") { server.streamSubscriptionCount("slotSubscribe") == 2 }
        server.streamMode = StreamMode.UP
        val afterId = client.request("slotSubscribe")
        val message = client.next()

        assertEquals(
            afterId,
            message.get("id").intValue(),
            "The first message after SILENT is the answer to the later call, not $message (silent id $silentId)",
        )
        assertEquals(1, server.streamConnectionCount())
    }

    @Test
    fun `mode DROP sends slot messages and no account messages`() {
        val client = connect()
        client.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))
        client.subscribe("slotSubscribe")

        server.streamMode = StreamMode.DROP
        server.putAccount(account(10))
        server.slot = 700
        val message = client.next()

        assertEquals("slotNotification", message.get("method").stringValue())
        assertEquals(
            700,
            message
                .get("params")
                .get("result")
                .get("slot")
                .longValue(),
        )
        server.streamMode = StreamMode.UP
        server.putAccount(account(11))
        assertEquals("programNotification", client.next().get("method").stringValue())
    }

    @Test
    fun `mode CLOSED closes open connections and refuses new ones, and UP accepts them again`() {
        val client = connect()
        client.subscribe("slotSubscribe")
        assertEquals(1, server.streamConnectionCount())

        server.streamMode = StreamMode.CLOSED
        client.closed.get(StreamClient.TIMEOUT_SECONDS, TimeUnit.SECONDS)
        awaitCondition("the closed connection is gone") {
            server.streamConnectionCount() == 0 &&
                server.streamSubscriptionCount("slotSubscribe") == 0
        }
        assertFailsWith<ExecutionException> { StreamClient.connect(server.wsUrl) }
        assertEquals(0, server.streamConnectionCount())

        server.streamMode = StreamMode.UP
        val again = connect()
        again.subscribe("slotSubscribe")
        assertEquals(1, server.streamConnectionCount())
    }

    // ---- admin endpoints

    @Test
    fun `admin stream-mode sets the mode and bad bodies get 400 and change nothing`() {
        for (mode in StreamMode.entries) {
            assertEquals(204, http.post("/admin/stream-mode", """{"mode": "$mode"}""").status)
            assertEquals(mode, server.streamMode)
        }
        server.streamMode = StreamMode.DROP
        for (body in listOf("""{"mode": "DOWN"}""", """{"mode": 3}""", """{}""", "not json")) {
            val reply = http.post("/admin/stream-mode", body)
            assertEquals(400, reply.status, body)
            assertNotNull(reply.json.get("error"))
        }
        assertEquals(StreamMode.DROP, server.streamMode)
        assertEquals(405, http.send("GET", "/admin/stream-mode").status)
    }

    @Test
    fun `admin slot-ticks refuses bad bodies and changes nothing`() {
        for (body in listOf(
            """{}""",
            """{"intervalMs": 0}""",
            """{"intervalMs": -5}""",
            """{"intervalMs": "fast"}""",
            """{"intervalMs": 1.5}""",
            "not json",
        )) {
            assertEquals(400, http.post("/admin/slot-ticks", body).status, body)
        }
        assertNull(server.slotTickMs)
    }

    @Test
    fun `admin stream shows connections and subscriptions per method`() {
        val before = http.send("GET", "/admin/stream")
        assertEquals(200, before.status)
        assertEquals(0, before.json.get("connections").intValue())
        assertEquals(
            0,
            before.json
                .get("subscriptions")
                .get("programSubscribe")
                .intValue(),
        )
        assertEquals(
            0,
            before.json
                .get("subscriptions")
                .get("slotSubscribe")
                .intValue(),
        )

        val first = connect()
        val second = connect()
        first.subscribe("programSubscribe", program, mapOf("encoding" to "base64"))
        first.subscribe("slotSubscribe")
        second.subscribe("slotSubscribe")

        val after = http.send("GET", "/admin/stream").json
        assertEquals(2, after.get("connections").intValue())
        assertEquals(1, after.get("subscriptions").get("programSubscribe").intValue())
        assertEquals(2, after.get("subscriptions").get("slotSubscribe").intValue())
        assertEquals(2, server.streamConnectionCount())
        assertEquals(2, server.streamSubscriptionCount("slotSubscribe"))

        first.close()
        awaitCondition("closed connection and its subscriptions are removed") {
            server.streamConnectionCount() == 1 && server.streamSubscriptionCount("programSubscribe") == 0
        }
        assertEquals(405, http.post("/admin/stream", "{}").status)
    }

    // ---- errors

    @Test
    fun `bad stream requests get JSON-RPC errors`() {
        val client = connect()

        client.sendRaw("not json")
        assertEquals(
            -32700,
            client
                .next()
                .get("error")
                .get("code")
                .intValue(),
        )

        client.sendRaw("""{"jsonrpc":"2.0","id":9}""")
        assertEquals(
            -32600,
            client
                .next()
                .get("error")
                .get("code")
                .intValue(),
        )

        assertEquals(
            -32601,
            client
                .call("accountSubscribe", program)
                .get("error")
                .get("code")
                .intValue(),
        )
        assertEquals(
            -32602,
            client
                .call("programSubscribe", "not-an-address")
                .get("error")
                .get("code")
                .intValue(),
        )
        assertEquals(
            -32602,
            client
                .call("programSubscribe", program, mapOf("encoding" to "jsonParsed"))
                .get("error")
                .get("code")
                .intValue(),
        )
        assertEquals(
            -32602,
            client
                .call("programSubscribe", program, mapOf("filters" to listOf(mapOf("bogus" to 1))))
                .get("error")
                .get("code")
                .intValue(),
        )
        assertEquals(
            -32602,
            client
                .call("programUnsubscribe", "x")
                .get("error")
                .get("code")
                .intValue(),
        )
        assertEquals(0, server.streamSubscriptionCount("programSubscribe"))
    }

    @Test
    fun `a subscription belongs to its connection only`() {
        val owner = connect()
        val other = connect()
        val id = owner.subscribe("slotSubscribe")

        assertEquals(false, other.call("slotUnsubscribe", id).get("result").booleanValue())
        assertEquals(false, owner.call("programUnsubscribe", id).get("result").booleanValue())
        assertEquals(1, server.streamSubscriptionCount("slotSubscribe"))
    }
}
