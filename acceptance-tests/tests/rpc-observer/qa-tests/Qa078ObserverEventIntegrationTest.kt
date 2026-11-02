package dexagg.solana.rpc.qa078

// QA acceptance tests for SOLANADEXA-78: every observer event of the client follows the
// observer rules of architecture.md 4.1. Written by QA from the task's criteria. They use only the
// public API of `solana-rpc` (SolanaRpcClient, RpcException, RpcObserver) and the fake RPC server,
// or a small JDK HTTP server for answers the fake cannot give. The spec
// `acceptance-tests/tests/rpc-observer/solanadexa-78-observer-event.spec.ts` copies this file into a
// clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import com.sun.net.httpserver.HttpServer
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.RpcCallEvent
import dexagg.solana.rpc.RpcErrorKind
import dexagg.solana.rpc.RpcException
import dexagg.solana.rpc.RpcObserver
import dexagg.solana.rpc.RpcOutcome
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Qa078ObserverEventIntegrationTest {
    private val mapper = JsonMapper.builder().build()
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    private fun key(seed: Int): String {
        val bytes =
            ByteArray(32) { index ->
                when (index) {
                    0 -> 9
                    1 -> seed shr 8
                    2 -> seed
                    else -> index * 5 + 3
                }.toByte()
            }
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = BigInteger(1, bytes)
        val text = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (number > BigInteger.ZERO) {
            val (quotient, remainder) = number.divideAndRemainder(base)
            text.append(alphabet[remainder.toInt()])
            number = quotient
        }
        return text.reverse().toString()
    }

    private val program = key(70)
    private val start = 456_789_012L
    private val a1 = FakeAccount(key(11), program, 2001, false, byteArrayOf(1, 2, 3, 4))
    private val a2 = FakeAccount(key(12), program, 2002, false, byteArrayOf(5, 6, 7, 8))

    private fun fake(): FakeRpcServer {
        val server = FakeRpcServer.start(Snapshot(slot = start, epoch = 802, accounts = listOf(a1, a2)))
        toClose += server
        return server
    }

    private fun client(
        url: URI,
        observer: RpcObserver,
        timeout: Duration = Duration.ofSeconds(5),
    ): SolanaRpcClient {
        val client = SolanaRpcClient("qa-78", url, timeout, observer)
        toClose += client
        return client
    }

    private class Events : RpcObserver {
        val list: MutableList<RpcCallEvent> = CopyOnWriteArrayList()

        override fun onCall(event: RpcCallEvent) {
            list += event
        }
    }

    private class Collect : ScanConsumer {
        override fun onAccount(
            address: String,
            account: Account,
        ) = Unit

        override fun onRestart() = Unit
    }

    /** A raw JSON-RPC call, without the client: what the server really answers. */
    private fun raw(
        url: URI,
        method: String,
        params: Any,
    ): Pair<Int, JsonNode> {
        val body = mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params))
        val answer =
            HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(url).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        return answer.statusCode() to mapper.readTree(answer.body())
    }

    /** A small HTTP server with one fixed answer. */
    private class CannedServer(
        status: Int,
        body: String,
        contentType: String,
    ) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

        init {
            server.executor = Executors.newVirtualThreadPerTaskExecutor()
            server.createContext("/") { exchange ->
                exchange.requestBody.readAllBytes()
                val bytes = body.encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", contentType)
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            server.start()
        }

        val url: URI get() = URI.create("http://127.0.0.1:${server.address.port}/")

        override fun close() = server.stop(0)
    }

    private fun canned(
        status: Int,
        body: String,
        contentType: String = "application/json",
    ): URI = CannedServer(status, body, contentType).also { toClose += it }.url

    /** The five calls of the client, by JSON-RPC method name. */
    private fun calls(client: SolanaRpcClient): List<Pair<String, () -> Unit>> =
        listOf(
            "getSlot" to { client.getSlot() },
            "getEpochInfo" to { client.getEpochInfo() },
            "getAccountInfo" to { client.getAccountInfo(a1.pubkey) },
            "getMultipleAccounts" to { client.getMultipleAccounts(listOf(a1.pubkey, a2.pubkey)) },
            "getProgramAccounts" to { client.getProgramAccounts(program, emptyList(), null, Collect()) },
        )

    /** Runs one failing call; gives the thrown exception and the single failure event of the call. */
    private fun failingCall(
        events: Events,
        call: () -> Unit,
    ): Pair<RpcException, RpcOutcome.Failure> {
        val before = events.list.size
        val error = assertFailsWith<RpcException> { call() }
        assertEquals(before + 1, events.list.size, "exactly one event for the call")
        val event = events.list.last()
        assertEquals("qa-78", event.providerName)
        assertFalse(event.duration.isNegative)
        return error to assertIs<RpcOutcome.Failure>(event.outcome)
    }

    /** The event values equal the exception values of the same call (criterion 8). */
    private fun assertSameAsException(
        error: RpcException,
        outcome: RpcOutcome.Failure,
    ) {
        assertEquals(error.kind, outcome.kind, "kind")
        assertEquals(error.rpcCode, outcome.rpcCode, "RPC code")
        assertEquals(error.rpcMessage, outcome.rpcMessage, "RPC message")
        assertEquals(error.httpStatus, outcome.httpStatus, "HTTP status")
    }

    // ---------- HTTP_STATUS ----------

    @Test
    fun `Q-078-1 mode DOWN gives an HTTP_STATUS event with HTTP status 503 and no code or message, for every method`() {
        val server = fake().also { it.mode = FakeRpcMode.DOWN }
        val events = Events()
        calls(client(server.url, events)).forEach { (method, call) ->
            val (error, outcome) = failingCall(events, call)
            assertEquals(RpcErrorKind.HTTP_STATUS, outcome.kind, method)
            assertEquals(503, outcome.httpStatus, method)
            assertNull(outcome.rpcCode, method)
            assertNull(outcome.rpcMessage, method)
            assertSameAsException(error, outcome)
        }
    }

    @Test
    fun `Q-078-2 a non-2xx answer with no JSON-RPC error (HTTP 429 text) gives an HTTP_STATUS event with status 429`() {
        val events = Events()
        val (error, outcome) = failingCall(events) { client(canned(429, "Too Many Requests", "text/plain"), events).getSlot() }
        assertEquals(RpcErrorKind.HTTP_STATUS, outcome.kind)
        assertEquals(429, outcome.httpStatus)
        assertNull(outcome.rpcCode)
        assertNull(outcome.rpcMessage)
        assertSameAsException(error, outcome)
    }

    // ---------- RPC_ERROR ----------

    @Test
    fun `Q-078-3 a refused method gives an RPC_ERROR event with code -32602, HTTP status 403, and the message Refused by fake server`() {
        val server = fake().also { it.setRefusals(setOf("getSlot", "getEpochInfo", "getAccountInfo", "getMultipleAccounts", "getProgramAccounts")) }
        val events = Events()
        calls(client(server.url, events)).forEach { (method, call) ->
            val (error, outcome) = failingCall(events, call)
            assertEquals(RpcErrorKind.RPC_ERROR, outcome.kind, method)
            assertEquals(-32602, outcome.rpcCode, method)
            assertEquals(403, outcome.httpStatus, method)
            assertEquals("Refused by fake server", outcome.rpcMessage, method)
            assertSameAsException(error, outcome)
        }
    }

    @Test
    fun `Q-078-4 a getMultipleAccounts call over the fake account limit gives an RPC_ERROR event with code -32602 and HTTP status 403`() {
        val server = fake().also { it.setRefusals(emptySet(), maxMultipleAccounts = 1) }
        val events = Events()
        val client = client(server.url, events)
        val (error, outcome) = failingCall(events) { client.getMultipleAccounts(listOf(a1.pubkey, a2.pubkey)) }
        val (status, body) = raw(server.url, "getMultipleAccounts", listOf(listOf(a1.pubkey, a2.pubkey), mapOf("encoding" to "base64")))
        assertEquals(RpcErrorKind.RPC_ERROR, outcome.kind)
        assertEquals(-32602, outcome.rpcCode)
        assertEquals(403, outcome.httpStatus)
        assertEquals(403, status)
        assertEquals(body.get("error").get("message").asString(), outcome.rpcMessage, "the message the server sent")
        assertSameAsException(error, outcome)
    }

    @Test
    fun `Q-078-5 mode RPC_ERROR gives an RPC_ERROR event with code -32005, HTTP status 200, and the server's message, for every method`() {
        val server = fake().also { it.mode = FakeRpcMode.RPC_ERROR }
        val (status, body) = raw(server.url, "getSlot", listOf(mapOf("commitment" to "confirmed")))
        assertEquals(200, status)
        val serverMessage = body.get("error").get("message").asString()
        assertTrue(serverMessage.isNotBlank())
        val events = Events()
        calls(client(server.url, events)).forEach { (method, call) ->
            val (error, outcome) = failingCall(events, call)
            assertEquals(RpcErrorKind.RPC_ERROR, outcome.kind, method)
            assertEquals(-32005, outcome.rpcCode, method)
            assertEquals(200, outcome.httpStatus, method)
            assertEquals(serverMessage, outcome.rpcMessage, method)
            assertSameAsException(error, outcome)
        }
    }

    @Test
    fun `Q-078-6 a JSON-RPC error inside an HTTP 200 answer (code 429) gives an RPC_ERROR event with code 429, status 200, and the message`() {
        val url = canned(200, """{"jsonrpc":"2.0","id":1,"error":{"code":429,"message":"Too many requests for a specific RPC call"}}""")
        val events = Events()
        val (error, outcome) = failingCall(events) { client(url, events).getAccountInfo(a1.pubkey) }
        assertEquals(RpcErrorKind.RPC_ERROR, outcome.kind)
        assertEquals(429, outcome.rpcCode)
        assertEquals(200, outcome.httpStatus)
        assertEquals("Too many requests for a specific RPC call", outcome.rpcMessage)
        assertSameAsException(error, outcome)
    }

    @Test
    fun `Q-078-7 a non-2xx answer with a JSON-RPC error object (HTTP 500) gives an RPC_ERROR event with that status, code, and message`() {
        val url = canned(500, """{"jsonrpc":"2.0","id":1,"error":{"code":-32603,"message":"Internal error QA-78"}}""")
        val events = Events()
        val (error, outcome) = failingCall(events) { client(url, events).getEpochInfo() }
        assertEquals(RpcErrorKind.RPC_ERROR, outcome.kind)
        assertEquals(-32603, outcome.rpcCode)
        assertEquals(500, outcome.httpStatus)
        assertEquals("Internal error QA-78", outcome.rpcMessage)
        assertSameAsException(error, outcome)
    }

    // ---------- TIMEOUT, TRANSPORT, BAD_RESPONSE ----------

    private fun assertNoDetails(
        expectedKind: RpcErrorKind,
        outcome: RpcOutcome.Failure,
        error: RpcException,
    ) {
        assertEquals(expectedKind, outcome.kind)
        assertEquals(expectedKind, error.kind)
        assertNull(outcome.httpStatus, "$expectedKind: no HTTP status")
        assertNull(outcome.rpcCode, "$expectedKind: no code")
        assertNull(outcome.rpcMessage, "$expectedKind: no message")
    }

    @Test
    fun `Q-078-8 a TIMEOUT event has no HTTP status, code, or message`() {
        val server = fake().also { it.mode = FakeRpcMode.HANG }
        val events = Events()
        val client = client(server.url, events, Duration.ofMillis(700))
        val (error, outcome) = failingCall(events) { client.getSlot() }
        assertNoDetails(RpcErrorKind.TIMEOUT, outcome, error)
        assertSameAsException(error, outcome)
    }

    @Test
    fun `Q-078-9 a TRANSPORT event has no HTTP status, code, or message`() {
        val server = fake()
        val url = server.url
        server.stop()
        val events = Events()
        val (error, outcome) = failingCall(events) { client(url, events).getAccountInfo(a1.pubkey) }
        assertNoDetails(RpcErrorKind.TRANSPORT, outcome, error)
        assertSameAsException(error, outcome)
    }

    @Test
    fun `Q-078-10 a BAD_RESPONSE event has no HTTP status, code, or message, and has the kind of the exception`() {
        val bodies =
            listOf(
                canned(200, "not json", "text/plain"),
                canned(200, """{"jsonrpc":"2.0","id":1,"result":"not a number"}"""),
                canned(204, ""),
            )
        bodies.forEach { url ->
            val events = Events()
            val (error, outcome) = failingCall(events) { client(url, events).getSlot() }
            assertNoDetails(RpcErrorKind.BAD_RESPONSE, outcome, error)
            assertEquals(error.rpcCode, outcome.rpcCode)
            assertEquals(error.rpcMessage, outcome.rpcMessage)
        }
    }

    // ---------- method name and slot ----------

    @Test
    fun `Q-078-11 method is the JSON-RPC method name in the success events of all five methods`() {
        val server = fake()
        val events = Events()
        val names = calls(client(server.url, events)).map { (method, call) -> call(); method }
        assertEquals(names, events.list.map { it.method })
        events.list.forEach { assertIs<RpcOutcome.Success>(it.outcome) }
    }

    @Test
    fun `Q-078-12 method is the JSON-RPC method name in the failure events of all five methods`() {
        val server = fake().also { it.mode = FakeRpcMode.DOWN }
        val events = Events()
        val names = calls(client(server.url, events)).map { (method, call) -> assertFailsWith<RpcException> { call() }; method }
        assertEquals(names, events.list.map { it.method })
        events.list.forEach { assertIs<RpcOutcome.Failure>(it.outcome) }
    }

    @Test
    fun `Q-078-13 a successful getEpochInfo gives an event whose slot is absoluteSlot`() {
        val server = fake().also { it.slot = start + 4321 }
        val (_, body) = raw(server.url, "getEpochInfo", listOf(mapOf("commitment" to "confirmed")))
        val absoluteSlot = body.get("result").get("absoluteSlot").asLong()
        val slotIndex = body.get("result").get("slotIndex").asLong()
        assertNotEquals(absoluteSlot, slotIndex, "test needs a slot index that differs from the absolute slot")
        val events = Events()
        client(server.url, events).getEpochInfo()
        val outcome = assertIs<RpcOutcome.Success>(events.list.single().outcome)
        assertEquals("getEpochInfo", events.list.single().method)
        assertEquals(absoluteSlot, outcome.slot)
        assertEquals(start + 4321, outcome.slot)
    }

    // ---------- refused before sending ----------

    @Test
    fun `Q-078-14 getMultipleAccounts with 101 addresses gives no event and sends no request`() {
        val server = fake()
        val events = Events()
        val client = client(server.url, events)
        assertFailsWith<IllegalArgumentException> { client.getMultipleAccounts(List(101) { key(1000 + it) }) }
        assertTrue(events.list.isEmpty(), "no event: ${events.list}")
        assertEquals(0L, server.requestCount("getMultipleAccounts"))
    }

    @Test
    fun `Q-078-15 getMultipleAccounts with 100 addresses gives exactly one event`() {
        val server = fake()
        val events = Events()
        client(server.url, events).getMultipleAccounts(List(100) { key(1000 + it) })
        assertEquals(1, events.list.size)
        assertEquals("getMultipleAccounts", events.list.single().method)
        assertEquals(start, assertIs<RpcOutcome.Success>(events.list.single().outcome).slot)
    }

    // ---------- no URL in the event ----------

    @Test
    fun `Q-078-16 no event value holds the provider URL`() {
        val marker = "QaUrlMarker78"
        val events = Events()
        val down = fake().also { it.mode = FakeRpcMode.DOWN }
        val refusing = fake().also { it.setRefusals(setOf("getSlot")) }
        val rpcError = fake().also { it.mode = FakeRpcMode.RPC_ERROR }
        listOf(down, refusing, rpcError).forEach { server ->
            val url = URI.create("http://127.0.0.1:${server.url.port}/?$marker=1")
            assertFailsWith<RpcException> { client(url, events).getSlot() }
        }
        assertEquals(3, events.list.size)
        events.list.forEach { event -> assertFalse(event.toString().contains(marker, ignoreCase = true), event.toString()) }
    }
}
