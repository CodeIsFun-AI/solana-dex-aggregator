package dexagg.solana.rpc.qa031

// QA acceptance tests for SOLANADEXA-31 (architecture.md 4.1, ADR-004, ADR-009).
// Written by QA from the task's criteria. They use only the public API of `solana-rpc`
// (SolanaRpc, SolanaRpcClient, RpcException, RpcObserver) and the fake RPC server, or a small
// JDK HTTP server for answers the fake cannot give. The spec
// `acceptance-tests/tests/rpc-client/solanadexa-31-rpc-client.spec.ts` copies this file into a
// clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import com.sun.net.httpserver.HttpServer
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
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
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class Qa031ClientIntegrationTest {
    private val mapper = JsonMapper.builder().build()
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    private fun key(seed: Int): String =
        base58(
            ByteArray(32) { index ->
                when (index) {
                    0 -> 7
                    1 -> seed shr 8
                    2 -> seed
                    else -> index * 7 + 1
                }.toByte()
            },
        )

    private fun base58(bytes: ByteArray): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = BigInteger(1, bytes)
        val text = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (number > BigInteger.ZERO) {
            val (quotient, remainder) = number.divideAndRemainder(base)
            text.append(alphabet[remainder.toInt()])
            number = quotient
        }
        bytes.takeWhile { it == 0.toByte() }.forEach { _ -> text.append('1') }
        return text.reverse().toString()
    }

    private fun items(node: JsonNode): List<JsonNode> = (0 until node.size()).map { node.get(it) }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private val program = key(70)
    private val otherProgram = key(71)
    private val start = 345_678_901L

    // Program accounts: A1, A2, A3 are 8 bytes; A4 is 12 bytes; P1 has another owner.
    private val a1 = FakeAccount(key(11), program, 1001, false, bytes(0xAA, 0xBB, 0xCC, 0xDD, 1, 2, 3, 4))
    private val a2 = FakeAccount(key(12), program, 1002, false, bytes(0x11, 0x22, 0xCC, 0xDD, 5, 6, 7, 8))
    private val a3 = FakeAccount(key(13), program, 1003, true, bytes(0xAA, 0xBB, 0x00, 0x00, 9, 9, 9, 9))
    private val a4 = FakeAccount(key(14), program, 1004, false, bytes(0xAA, 0xBB, 0xCC, 0xDD, 1, 2, 3, 4, 5, 6, 7, 8))
    private val p1 = FakeAccount(key(15), otherProgram, 1005, false, bytes(0xAA, 0xBB, 0xCC, 0xDD, 1, 2, 3, 4))
    private val missing = key(99)

    private fun fake(): FakeRpcServer {
        val server = FakeRpcServer.start(Snapshot(slot = start, epoch = 801, accounts = listOf(a1, a2, a3, a4, p1)))
        toClose += server
        return server
    }

    private fun client(
        url: URI,
        observer: RpcObserver = RpcObserver.NONE,
        timeout: Duration = Duration.ofSeconds(5),
        scanTimeout: Duration = timeout,
        name: String = "qa-provider",
    ): SolanaRpcClient {
        val client = SolanaRpcClient(name, url, timeout, observer, scanTimeout = scanTimeout)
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
        val accounts = mutableListOf<Pair<String, Account>>()
        var restarts = 0

        override fun onAccount(
            address: String,
            account: Account,
        ) {
            accounts += address to account
        }

        override fun onRestart() {
            restarts++
        }
    }

    /** A raw JSON-RPC call to a server, without the client: the expected answer. */
    private fun raw(
        url: URI,
        method: String,
        params: Any,
    ): JsonNode {
        val body = mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params))
        val http = HttpClient.newHttpClient()
        val answer =
            http.send(
                HttpRequest.newBuilder(url).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        return mapper.readTree(answer.body())
    }

    /** A small HTTP server with one fixed answer; it keeps every request body. */
    private class CannedServer(
        status: Int,
        body: String,
        contentType: String = "application/json",
    ) : AutoCloseable {
        val bodies: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

        init {
            server.executor = Executors.newVirtualThreadPerTaskExecutor()
            server.createContext("/") { exchange ->
                bodies += exchange.requestBody.readAllBytes().decodeToString()
                val bytes = body.encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", contentType)
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            server.start()
        }

        fun url(path: String = "/"): URI = URI.create("http://127.0.0.1:${server.address.port}$path")

        override fun close() = server.stop(0)
    }

    private fun canned(
        status: Int,
        body: String,
        contentType: String = "application/json",
    ): CannedServer = CannedServer(status, body, contentType).also { toClose += it }

    private fun assertAccount(
        expected: FakeAccount,
        actual: Account?,
    ) {
        assertNotNull(actual, "account ${expected.pubkey} is missing")
        assertEquals(expected.owner, actual.owner)
        assertEquals(expected.lamports, actual.lamports)
        assertEquals(expected.executable, actual.executable)
        assertContentEquals(expected.data, actual.data)
    }

    private fun rpcFailure(call: () -> Unit): RpcException = assertFailsWith<RpcException> { call() }

    private fun allTexts(error: Throwable): List<String> {
        val texts = mutableListOf<String>()
        var current: Throwable? = error
        val seen = mutableSetOf<Throwable>()
        while (current != null && seen.add(current)) {
            texts += current.message.orEmpty()
            texts += current.toString()
            current.suppressed.forEach { texts += it.toString() }
            current = current.cause
        }
        texts += error.stackTraceToString()
        return texts
    }

    private fun assertNoMarker(
        error: Throwable,
        marker: String,
    ) {
        allTexts(error).forEach { text ->
            assertFalse(text.contains(marker, ignoreCase = true), "the text holds the URL marker: $text")
        }
    }

    // ---------- each method gives the right result ----------

    @Test
    fun `Q-031-1 getSlot gives the slot of the server, also after the slot changes`() {
        val server = fake()
        val client = client(server.url)
        assertEquals(start, client.getSlot())
        server.slot = start + 500
        assertEquals(start + 500, client.getSlot())
    }

    @Test
    fun `Q-031-2 getEpochInfo gives epoch, slot index, slots in epoch and absolute slot as the server answers`() {
        val server = fake()
        val expected = raw(server.url, "getEpochInfo", listOf(mapOf("commitment" to "confirmed"))).get("result")
        val info = client(server.url).getEpochInfo()
        assertEquals(expected.get("epoch").asLong(), info.epoch)
        assertEquals(expected.get("slotIndex").asLong(), info.slotIndex)
        assertEquals(expected.get("slotsInEpoch").asLong(), info.slotsInEpoch)
        assertEquals(expected.get("absoluteSlot").asLong(), info.absoluteSlot)
        assertEquals(start, info.absoluteSlot)
    }

    @Test
    fun `Q-031-3 getAccountInfo gives the context slot and the account`() {
        val server = fake()
        server.slot = start + 7
        val result = client(server.url).getAccountInfo(a3.pubkey)
        assertEquals(start + 7, result.contextSlot)
        assertAccount(a3, result.account)
    }

    @Test
    fun `Q-031-4 getAccountInfo gives missing for an account that does not exist`() {
        val server = fake()
        val result = client(server.url).getAccountInfo(missing)
        assertEquals(start, result.contextSlot)
        assertNull(result.account)
    }

    @Test
    fun `Q-031-5 getMultipleAccounts keeps the order of the addresses and gives missing in its place`() {
        val server = fake()
        val result = client(server.url).getMultipleAccounts(listOf(a2.pubkey, missing, a1.pubkey, a4.pubkey, missing))
        assertEquals(start, result.contextSlot)
        assertEquals(5, result.accounts.size)
        assertAccount(a2, result.accounts[0])
        assertNull(result.accounts[1])
        assertAccount(a1, result.accounts[2])
        assertAccount(a4, result.accounts[3])
        assertNull(result.accounts[4])
    }

    @Test
    fun `Q-031-6 getMultipleAccounts takes exactly 100 addresses`() {
        val server = fake()
        val addresses = List(100) { index -> if (index == 42) a1.pubkey else key(1000 + index) }
        val result = client(server.url).getMultipleAccounts(addresses)
        assertEquals(100, result.accounts.size)
        assertAccount(a1, result.accounts[42])
        assertEquals(99, result.accounts.count { it == null })
        assertEquals(1L, server.requestCount("getMultipleAccounts"))
    }

    @Test
    fun `Q-031-7 getMultipleAccounts refuses 101 addresses with IllegalArgumentException before sending`() {
        val server = fake()
        val addresses = List(101) { index -> key(2000 + index) }
        val error = assertFailsWith<IllegalArgumentException> { client(server.url).getMultipleAccounts(addresses) }
        assertTrue(!error.message.isNullOrBlank(), "the message is empty")
        assertEquals(0L, server.requestCount("getMultipleAccounts"))
        assertEquals(emptyMap<String, Long>(), server.requestCounts())
    }

    @Test
    fun `Q-031-8 getProgramAccounts with dataSize hands each matching account once and returns the context slot`() {
        val server = fake()
        server.slot = start + 3
        val consumer = Collect()
        val slot = client(server.url).getProgramAccounts(program, listOf(AccountFilter.DataSize(8)), null, consumer)
        assertEquals(start + 3, slot)
        assertEquals(0, consumer.restarts)
        val byAddress = consumer.accounts.groupBy({ it.first }, { it.second })
        assertEquals(setOf(a1.pubkey, a2.pubkey, a3.pubkey), byAddress.keys)
        byAddress.values.forEach { assertEquals(1, it.size, "an account came more than once") }
        assertAccount(a1, byAddress.getValue(a1.pubkey).single())
        assertAccount(a2, byAddress.getValue(a2.pubkey).single())
        assertAccount(a3, byAddress.getValue(a3.pubkey).single())
    }

    @Test
    fun `Q-031-9 getProgramAccounts with memcmp at an offset and dataSize hands only the matching accounts`() {
        val server = fake()
        val consumer = Collect()
        val filters = listOf(AccountFilter.DataSize(8), AccountFilter.Memcmp(2, bytes(0xCC, 0xDD)))
        val slot = client(server.url).getProgramAccounts(program, filters, null, consumer)
        assertEquals(start, slot)
        assertEquals(0, consumer.restarts)
        assertEquals(listOf(a1.pubkey, a2.pubkey).sorted(), consumer.accounts.map { it.first }.sorted())

        val onlyMemcmp = Collect()
        client(server.url).getProgramAccounts(program, listOf(AccountFilter.Memcmp(0, bytes(0xAA, 0xBB))), null, onlyMemcmp)
        assertEquals(listOf(a1.pubkey, a3.pubkey, a4.pubkey).sorted(), onlyMemcmp.accounts.map { it.first }.sorted())
    }

    @Test
    fun `Q-031-10 getProgramAccounts with dataSlice gives only the sliced bytes`() {
        val server = fake()
        val consumer = Collect()
        client(server.url).getProgramAccounts(program, listOf(AccountFilter.DataSize(12)), DataSlice(4, 3), consumer)
        val (address, account) = consumer.accounts.single()
        assertEquals(a4.pubkey, address)
        assertContentEquals(bytes(1, 2, 3), account.data)
        assertEquals(a4.owner, account.owner)
        assertEquals(a4.lamports, account.lamports)

        val all = Collect()
        client(server.url).getProgramAccounts(program, emptyList(), DataSlice(0, 2), all)
        assertEquals(4, all.accounts.size)
        all.accounts.forEach { (_, sliced) -> assertEquals(2, sliced.data.size) }
    }

    @Test
    fun `Q-031-11 getProgramAccounts gives the same accounts and order as the raw answer of the server`() {
        val server = fake()
        val expected =
            raw(
                server.url,
                "getProgramAccounts",
                listOf(program, mapOf("commitment" to "confirmed", "encoding" to "base64", "withContext" to true)),
            ).get("result")
        val consumer = Collect()
        val slot = client(server.url).getProgramAccounts(program, emptyList(), null, consumer)
        assertEquals(expected.get("context").get("slot").asLong(), slot)
        val expectedOrder = items(expected.get("value")).map { it.get("pubkey").asString() }
        assertEquals(expectedOrder, consumer.accounts.map { it.first })
        items(expected.get("value")).forEachIndexed { index, item ->
            val data = Base64.getDecoder().decode(item.get("account").get("data").get(0).asString())
            assertContentEquals(data, consumer.accounts[index].second.data)
        }
    }

    @Test
    fun `Q-031-12 getProgramAccounts with no matching account calls the consumer never and returns the context slot`() {
        val server = fake()
        val consumer = Collect()
        val slot = client(server.url).getProgramAccounts(program, listOf(AccountFilter.DataSize(999)), null, consumer)
        assertEquals(start, slot)
        assertTrue(consumer.accounts.isEmpty())
        assertEquals(0, consumer.restarts)
    }

    // ---------- error kinds ----------

    @Test
    fun `Q-031-13 mode DOWN gives HTTP_STATUS for every method`() {
        val server = fake()
        server.mode = FakeRpcMode.DOWN
        val client = client(server.url)
        val calls: List<() -> Unit> =
            listOf(
                { client.getSlot() },
                { client.getEpochInfo() },
                { client.getAccountInfo(a1.pubkey) },
                { client.getMultipleAccounts(listOf(a1.pubkey)) },
                { client.getProgramAccounts(program, emptyList(), null, Collect()) },
            )
        calls.forEach { call -> assertEquals(RpcErrorKind.HTTP_STATUS, rpcFailure(call).kind) }
    }

    @Test
    fun `Q-031-14 mode HANG gives TIMEOUT at scan-timeout for a scan and at request-timeout for other calls`() {
        // Q-081-3: both limits are given apart from each other, so neither call may use the other's limit
        // (architecture.md 4.1: scans use scan-timeout, not request-timeout).
        val server = fake()
        server.mode = FakeRpcMode.HANG
        val requestTimeout = Duration.ofSeconds(1)
        val scanTimeout = Duration.ofSeconds(3)
        val client = client(server.url, timeout = requestTimeout, scanTimeout = scanTimeout)

        val scanBegan = System.nanoTime()
        val scanError = rpcFailure { client.getProgramAccounts(program, emptyList(), null, Collect()) }
        val scanTookMs = (System.nanoTime() - scanBegan) / 1_000_000
        assertEquals(RpcErrorKind.TIMEOUT, scanError.kind)
        // A scan held to request-timeout (1 s) ends far before scan-timeout (3 s) and fails this bound.
        assertTrue(scanTookMs >= scanTimeout.toMillis() - 100, "the scan gave up after $scanTookMs ms, before scan-timeout")
        assertTrue(scanTookMs <= scanTimeout.toMillis() + 1000, "the scan gave up after $scanTookMs ms")

        val slotBegan = System.nanoTime()
        val slotError = rpcFailure { client.getSlot() }
        val slotTookMs = (System.nanoTime() - slotBegan) / 1_000_000
        assertEquals(RpcErrorKind.TIMEOUT, slotError.kind)
        // A call held to scan-timeout (3 s) cannot pass this bound.
        assertTrue(slotTookMs < scanTimeout.toMillis(), "getSlot gave up after $slotTookMs ms, not at request-timeout")
        assertTrue(slotTookMs >= requestTimeout.toMillis() - 100, "getSlot gave up after $slotTookMs ms, before request-timeout")
    }

    @Test
    fun `Q-031-15 mode RPC_ERROR gives RPC_ERROR with code -32005`() {
        val server = fake()
        server.mode = FakeRpcMode.RPC_ERROR
        val client = client(server.url)
        val slotError = rpcFailure { client.getSlot() }
        assertEquals(RpcErrorKind.RPC_ERROR, slotError.kind)
        assertEquals(-32005, slotError.rpcCode)
        assertEquals(200, slotError.httpStatus)
        assertNotNull(slotError.rpcMessage)
        val scanError = rpcFailure { client.getProgramAccounts(program, emptyList(), null, Collect()) }
        assertEquals(RpcErrorKind.RPC_ERROR, scanError.kind)
        assertEquals(-32005, scanError.rpcCode)
    }

    @Test
    fun `Q-031-16 a stopped server gives TRANSPORT`() {
        val server = fake()
        val url = server.url
        server.stop()
        val client = client(url)
        assertEquals(RpcErrorKind.TRANSPORT, rpcFailure { client.getSlot() }.kind)
        assertEquals(RpcErrorKind.TRANSPORT, rpcFailure { client.getAccountInfo(a1.pubkey) }.kind)
    }

    @Test
    fun `Q-031-17 a non-JSON 2xx answer gives BAD_RESPONSE`() {
        val html = canned(200, "<html>not json</html>", "text/html")
        assertEquals(RpcErrorKind.BAD_RESPONSE, rpcFailure { client(html.url()).getSlot() }.kind)
        val empty = canned(200, "")
        assertEquals(RpcErrorKind.BAD_RESPONSE, rpcFailure { client(empty.url()).getAccountInfo(a1.pubkey) }.kind)
    }

    @Test
    fun `Q-031-18 a 2xx JSON answer of the wrong shape gives BAD_RESPONSE`() {
        val textSlot = canned(200, """{"jsonrpc":"2.0","id":1,"result":"not a slot"}""")
        assertEquals(RpcErrorKind.BAD_RESPONSE, rpcFailure { client(textSlot.url()).getSlot() }.kind)
        val noContext = canned(200, """{"jsonrpc":"2.0","id":1,"result":{"value":null}}""")
        assertEquals(RpcErrorKind.BAD_RESPONSE, rpcFailure { client(noContext.url()).getAccountInfo(a1.pubkey) }.kind)
        val scanNoValue = canned(200, """{"jsonrpc":"2.0","id":1,"result":{"context":{"slot":5}}}""")
        assertEquals(
            RpcErrorKind.BAD_RESPONSE,
            rpcFailure { client(scanNoValue.url()).getProgramAccounts(program, emptyList(), null, Collect()) }.kind,
        )
    }

    @Test
    fun `Q-031-19 a refused method (HTTP 403 with code -32602) gives RPC_ERROR -32602 with HTTP status 403`() {
        val server = fake()
        server.setRefusals(setOf("getProgramAccounts"))
        val client = client(server.url)
        val error = rpcFailure { client.getProgramAccounts(program, emptyList(), null, Collect()) }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(-32602, error.rpcCode)
        assertEquals(403, error.httpStatus)
        assertEquals("Refused by fake server", error.rpcMessage)
        // Other methods still work on the same provider.
        assertEquals(start, client.getSlot())
    }

    @Test
    fun `Q-031-20 a getMultipleAccounts call over the account limit gives RPC_ERROR -32602 with HTTP status 403`() {
        val server = fake()
        server.setRefusals(emptySet(), maxMultipleAccounts = 10)
        val client = client(server.url)
        val error = rpcFailure { client.getMultipleAccounts(List(11) { key(3000 + it) }) }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(-32602, error.rpcCode)
        assertEquals(403, error.httpStatus)
        assertEquals(10, client.getMultipleAccounts(List(10) { key(3000 + it) }).accounts.size)
    }

    @Test
    fun `Q-031-21 a JSON-RPC error inside an HTTP 200 answer (code 429) gives RPC_ERROR with that code`() {
        val server = canned(200, """{"jsonrpc":"2.0","id":1,"error":{"code":429,"message":"Too many requests for a specific RPC call"}}""")
        val error = rpcFailure { client(server.url()).getAccountInfo(a1.pubkey) }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(429, error.rpcCode)
        assertEquals(200, error.httpStatus)
        assertEquals("Too many requests for a specific RPC call", error.rpcMessage)
    }

    @Test
    fun `Q-031-22 a non-2xx answer with a JSON-RPC error object gives RPC_ERROR with the code and the HTTP status`() {
        val server = canned(429, """{"jsonrpc":"2.0","id":1,"error":{"code":-32005,"message":"busy"}}""")
        val error = rpcFailure { client(server.url()).getSlot() }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(-32005, error.rpcCode)
        assertEquals(429, error.httpStatus)
    }

    @Test
    fun `Q-031-23 a non-2xx answer without a JSON-RPC error object gives HTTP_STATUS`() {
        val text = canned(429, "Too Many Requests", "text/plain")
        assertEquals(RpcErrorKind.HTTP_STATUS, rpcFailure { client(text.url()).getSlot() }.kind)
        val jsonNoError = canned(500, """{"jsonrpc":"2.0","id":1,"result":5}""")
        assertEquals(RpcErrorKind.HTTP_STATUS, rpcFailure { client(jsonNoError.url()).getSlot() }.kind)
        val other = canned(502, """{"message":"bad gateway"}""")
        assertEquals(RpcErrorKind.HTTP_STATUS, rpcFailure { client(other.url()).getEpochInfo() }.kind)
    }

    // ---------- observer ----------

    @Test
    fun `Q-031-24 the observer gets one success event per call with provider name, method, duration and slot`() {
        val server = fake()
        server.slot = start + 11
        val events = Events()
        val client = client(server.url, events, name = "qa-observed")

        assertEquals(start + 11, client.getSlot())
        client.getEpochInfo()
        client.getAccountInfo(a1.pubkey)
        client.getMultipleAccounts(listOf(a1.pubkey, missing))
        client.getProgramAccounts(program, emptyList(), null, Collect())

        assertEquals(
            listOf("getSlot", "getEpochInfo", "getAccountInfo", "getMultipleAccounts", "getProgramAccounts"),
            events.list.map { it.method },
        )
        events.list.forEach { event ->
            assertEquals("qa-observed", event.providerName)
            assertFalse(event.duration.isNegative)
            assertIs<RpcOutcome.Success>(event.outcome)
        }
        val slots = events.list.map { (it.outcome as RpcOutcome.Success).slot }
        assertEquals(start + 11, slots[0], "getSlot: the slot is the result")
        assertEquals(start + 11, slots[2], "getAccountInfo: the context slot")
        assertEquals(start + 11, slots[3], "getMultipleAccounts: the context slot")
        assertEquals(start + 11, slots[4], "getProgramAccounts: the context slot")
    }

    @Test
    fun `Q-031-25 the observer gets one failure event per call with the kind, for each error kind`() {
        fun check(
            expectedKind: RpcErrorKind,
            expectedCode: Int?,
            url: URI,
            timeout: Duration = Duration.ofSeconds(5),
        ) {
            val events = Events()
            val client = client(url, events, timeout, name = "qa-failing")
            val error = rpcFailure { client.getSlot() }
            assertEquals(expectedKind, error.kind)
            val event = events.list.single()
            assertEquals("qa-failing", event.providerName)
            assertEquals("getSlot", event.method)
            assertFalse(event.duration.isNegative)
            val outcome = assertIs<RpcOutcome.Failure>(event.outcome)
            assertEquals(expectedKind, outcome.kind)
            if (expectedCode != null) assertEquals(expectedCode, outcome.rpcCode)
        }

        val down = fake().also { it.mode = FakeRpcMode.DOWN }
        check(RpcErrorKind.HTTP_STATUS, null, down.url)
        val hang = fake().also { it.mode = FakeRpcMode.HANG }
        check(RpcErrorKind.TIMEOUT, null, hang.url, Duration.ofMillis(800))
        val rpcError = fake().also { it.mode = FakeRpcMode.RPC_ERROR }
        check(RpcErrorKind.RPC_ERROR, -32005, rpcError.url)
        val refusing = fake().also { it.setRefusals(setOf("getSlot")) }
        check(RpcErrorKind.RPC_ERROR, -32602, refusing.url)
        val stopped = fake()
        val stoppedUrl = stopped.url
        stopped.stop()
        check(RpcErrorKind.TRANSPORT, null, stoppedUrl)
        check(RpcErrorKind.BAD_RESPONSE, null, canned(200, "not json", "text/plain").url())
    }

    // ---------- one call, one HTTP request ----------

    @Test
    fun `Q-031-26 one call sends exactly one HTTP request, for each method`() {
        val server = fake()
        val client = client(server.url)
        client.getSlot()
        client.getEpochInfo()
        client.getAccountInfo(a1.pubkey)
        client.getMultipleAccounts(listOf(a1.pubkey, a2.pubkey))
        client.getProgramAccounts(program, listOf(AccountFilter.DataSize(8)), DataSlice(0, 1), Collect())
        assertEquals(
            mapOf(
                "getSlot" to 1L,
                "getEpochInfo" to 1L,
                "getAccountInfo" to 1L,
                "getMultipleAccounts" to 1L,
                "getProgramAccounts" to 1L,
            ),
            server.requestCounts(),
        )
    }

    @Test
    fun `Q-031-27 a failed call sends exactly one HTTP request (no retry)`() {
        val cases = listOf(canned(503, ""), canned(200, """{"jsonrpc":"2.0","id":1,"error":{"code":-32005,"message":"x"}}"""), canned(200, "nope"))
        cases.forEach { server ->
            rpcFailure { client(server.url()).getSlot() }
            assertEquals(1, server.bodies.size)
        }
        val refusing = fake().also { it.setRefusals(setOf("getAccountInfo")) }
        rpcFailure { client(refusing.url).getAccountInfo(a1.pubkey) }
        assertEquals(1L, refusing.requestCount("getAccountInfo"))
        val down = fake().also { it.mode = FakeRpcMode.DOWN }
        rpcFailure { client(down.url).getProgramAccounts(program, emptyList(), null, Collect()) }
        assertTrue(down.requestCount("getProgramAccounts") <= 1L)
    }

    // ---------- request shape ----------

    @Test
    fun `Q-031-28 requests use commitment confirmed and encoding base64, and getProgramAccounts asks withContext`() {
        val server = canned(200, """{"jsonrpc":"2.0","id":1,"error":{"code":-32005,"message":"capture only"}}""")
        val client = client(server.url())
        rpcFailure { client.getSlot() }
        rpcFailure { client.getEpochInfo() }
        rpcFailure { client.getAccountInfo(a1.pubkey) }
        rpcFailure { client.getMultipleAccounts(listOf(a1.pubkey, a2.pubkey)) }
        rpcFailure {
            client.getProgramAccounts(
                program,
                listOf(AccountFilter.DataSize(8), AccountFilter.Memcmp(2, bytes(0xCC, 0xDD))),
                DataSlice(1, 2),
                Collect(),
            )
        }
        val requests = server.bodies.map { mapper.readTree(it) }
        assertEquals(listOf("getSlot", "getEpochInfo", "getAccountInfo", "getMultipleAccounts", "getProgramAccounts"), requests.map { it.get("method").asString() })
        requests.forEach { request ->
            assertEquals("2.0", request.get("jsonrpc").asString())
            val params = request.get("params")
            val config = params.get(params.size() - 1)
            assertEquals("confirmed", config.get("commitment")?.asString(), "commitment of ${request.get("method")}")
        }
        val accountInfo = requests[2].get("params")
        assertEquals(a1.pubkey, accountInfo.get(0).asString())
        assertEquals("base64", accountInfo.get(1).get("encoding").asString())
        val multiple = requests[3].get("params")
        assertEquals(listOf(a1.pubkey, a2.pubkey), items(multiple.get(0)).map { it.asString() })
        assertEquals("base64", multiple.get(1).get("encoding").asString())
        val scan = requests[4].get("params")
        assertEquals(program, scan.get(0).asString())
        val scanConfig = scan.get(1)
        assertEquals("base64", scanConfig.get("encoding").asString())
        assertTrue(scanConfig.get("withContext").asBoolean())
        assertEquals(1, scanConfig.get("dataSlice").get("offset").asInt())
        assertEquals(2, scanConfig.get("dataSlice").get("length").asInt())
        val filters = scanConfig.get("filters")
        assertEquals(2, filters.size())
        assertEquals(8, filters.get(0).get("dataSize").asInt())
        assertEquals(2, filters.get(1).get("memcmp").get("offset").asInt())
    }

    // ---------- the URL is never shown ----------

    @Test
    fun `Q-031-29 no exception message holds the URL, for each error kind`() {
        val marker = "QaUrlMarker31"
        val outBefore = System.out
        val errBefore = System.err
        val printed = ByteArrayOutputStream()
        val records = CopyOnWriteArrayList<String>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    // The JDK HTTP server of the test servers logs the request line; it is a test fixture, not the client.
                    if (record.loggerName?.startsWith("com.sun.net.httpserver") == true) return
                    records += "${record.loggerName} ${record.message} ${record.parameters?.joinToString()} ${record.thrown}"
                }

                override fun flush() {}

                override fun close() {}
            }
        val root = Logger.getLogger("")
        val levelBefore = root.level
        root.level = Level.ALL
        root.addHandler(handler)
        val tee = PrintStream(printed, true)
        System.setOut(tee)
        System.setErr(tee)
        val errors = mutableListOf<Throwable>()
        try {
            // The fake server answers JSON-RPC only on path "/", so its URLs hold the marker in the query.
            val path = "/$marker/path?api-key=$marker-key"
            val query = "/?api-key=$marker-key"
            val down = fake().also { it.mode = FakeRpcMode.DOWN }
            errors += rpcFailure { client(URI.create("http://127.0.0.1:${down.port}$query")).getSlot() }
            val hang = fake().also { it.mode = FakeRpcMode.HANG }
            errors += rpcFailure { client(URI.create("http://127.0.0.1:${hang.port}$query"), timeout = Duration.ofMillis(500)).getSlot() }
            val rpcError = fake().also { it.mode = FakeRpcMode.RPC_ERROR }
            errors += rpcFailure { client(URI.create("http://127.0.0.1:${rpcError.port}$query")).getSlot() }
            val bad = canned(200, "not json")
            errors += rpcFailure { client(bad.url(path)).getSlot() }
            val stopped = fake()
            val port = stopped.port
            stopped.stop()
            errors += rpcFailure { client(URI.create("http://127.0.0.1:$port$path")).getSlot() }
            errors +=
                rpcFailure { client(URI.create("http://$marker-host.invalid:8899$path"), timeout = Duration.ofSeconds(3)).getSlot() }
            errors +=
                assertFailsWith<IllegalArgumentException> {
                    client(URI.create("http://127.0.0.1:1$path")).getMultipleAccounts(List(101) { key(4000 + it) })
                }
        } finally {
            System.setOut(outBefore)
            System.setErr(errBefore)
            root.removeHandler(handler)
            root.level = levelBefore
        }
        assertEquals(
            listOf(RpcErrorKind.HTTP_STATUS, RpcErrorKind.TIMEOUT, RpcErrorKind.RPC_ERROR, RpcErrorKind.BAD_RESPONSE, RpcErrorKind.TRANSPORT),
            errors.take(5).map { (it as RpcException).kind },
        )
        errors.forEach { assertNoMarker(it, marker) }
        assertFalse(printed.toString().contains(marker, ignoreCase = true), "printed output holds the URL")
        records.forEach { assertFalse(it.contains(marker, ignoreCase = true), "a log record holds the URL: $it") }
    }

    @Test
    fun `Q-031-30 a URL the client cannot use is refused without the URL in the message`() {
        val marker = "QaUrlMarker31"
        val urls =
            listOf(
                "http:///$marker?api-key=$marker",
                "ftp://$marker.example/rpc",
                "$marker-no-scheme/rpc",
                "mailto:$marker@example.com",
            )
        urls.forEach { text ->
            val error =
                try {
                    SolanaRpcClient("qa-bad-url", URI.create(text), Duration.ofSeconds(1)).use { it.getSlot() }
                    fail("the client took the URL $text")
                } catch (e: IllegalArgumentException) {
                    e
                } catch (e: RpcException) {
                    e
                }
            assertNoMarker(error, marker)
        }
    }
}
