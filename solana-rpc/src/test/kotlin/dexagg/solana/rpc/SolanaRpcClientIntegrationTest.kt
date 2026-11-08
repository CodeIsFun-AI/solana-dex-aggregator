package dexagg.solana.rpc

import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SOLANADEXA-31: the client for one provider, against the fake RPC server (architecture.md 4.1, 4.4). */
class SolanaRpcClientIntegrationTest {
    private val program = address(7)
    private val otherProgram = address(8)
    private val tag = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    private val accountA = FakeAccount(address(1), program, 1_000, false, tag + ByteArray(32) { it.toByte() })
    private val accountB = FakeAccount(address(2), program, 2_000, true, tag + ByteArray(32) { (100 + it).toByte() })
    private val accountWrongTag = FakeAccount(address(3), program, 3_000, false, ByteArray(40) { 9 })
    private val accountWrongSize = FakeAccount(address(4), program, 4_000, false, tag + ByteArray(10))
    private val accountOtherProgram = FakeAccount(address(5), otherProgram, 5_000, false, tag + ByteArray(32))

    private val server =
        FakeRpcServer.start(
            Snapshot(
                slot = 1_234,
                epoch = 5,
                accounts = listOf(accountA, accountB, accountWrongTag, accountWrongSize, accountOtherProgram),
            ),
        )
    private val observer = RecordingObserver()
    private val closeables = mutableListOf<AutoCloseable>(server)

    @AfterTest
    fun tearDown() = closeables.reversed().forEach { it.close() }

    private fun client(
        url: URI = server.url,
        timeout: Duration = Duration.ofSeconds(3),
        scanTimeout: Duration = timeout,
        name: String = "free-1",
    ) = SolanaRpcClient(name, url, timeout, observer, scanTimeout = scanTimeout).also { closeables += it }

    private fun assertSameAccount(
        expected: FakeAccount,
        actual: Account?,
    ) {
        requireNotNull(actual)
        assertEquals(expected.owner, actual.owner)
        assertEquals(expected.lamports, actual.lamports)
        assertEquals(expected.executable, actual.executable)
        assertContentEquals(expected.data, actual.data)
    }

    // ---- Results ----

    @Test
    fun `getSlot gives the slot`() {
        assertEquals(1_234L, client().getSlot())
        server.slot = 1_300
        assertEquals(1_300L, client().getSlot())
    }

    @Test
    fun `getEpochInfo gives epoch, slot index, slots in epoch, and absolute slot`() {
        val info = client().getEpochInfo()
        assertEquals(5L, info.epoch)
        assertEquals(1_234L, info.absoluteSlot)
        assertEquals(432_000L, info.slotsInEpoch)
        assertEquals(1_234L, info.slotIndex)
    }

    @Test
    fun `getAccountInfo gives the account and the context slot`() {
        val result = client().getAccountInfo(accountB.pubkey)
        assertEquals(1_234L, result.contextSlot)
        assertSameAccount(accountB, result.account)
    }

    @Test
    fun `getAccountInfo gives missing for an unknown account`() {
        val result = client().getAccountInfo(address(99))
        assertEquals(1_234L, result.contextSlot)
        assertNull(result.account)
    }

    @Test
    fun `getMultipleAccounts keeps the order and gives missing accounts`() {
        val result = client().getMultipleAccounts(listOf(accountB.pubkey, address(99), accountA.pubkey))
        assertEquals(1_234L, result.contextSlot)
        assertEquals(3, result.accounts.size)
        assertSameAccount(accountB, result.accounts[0])
        assertNull(result.accounts[1])
        assertSameAccount(accountA, result.accounts[2])
    }

    @Test
    fun `getMultipleAccounts takes 100 addresses`() {
        val addresses = (0 until 100).map { address(50, it) }
        val result = client().getMultipleAccounts(addresses)
        assertEquals(100, result.accounts.size)
        assertEquals(1L, server.requestCount("getMultipleAccounts"))
    }

    @Test
    fun `getMultipleAccounts refuses more than 100 addresses before sending`() {
        val addresses = (0 until 101).map { address(50, it) }
        val error = assertFailsWith<IllegalArgumentException> { client().getMultipleAccounts(addresses) }
        assertTrue(error.message!!.contains("at most 100"), error.message)
        assertEquals(0L, server.requestCount("getMultipleAccounts"))
        assertTrue(observer.events.isEmpty())
    }

    @Test
    fun `getProgramAccounts with dataSize and memcmp hands each matching account once and returns the context slot`() {
        val consumer = RecordingConsumer()
        val slot =
            client().getProgramAccounts(
                program,
                listOf(AccountFilter.DataSize(40), AccountFilter.Memcmp(0, tag)),
                null,
                consumer,
            )
        assertEquals(1_234L, slot)
        assertEquals(setOf(accountA.pubkey, accountB.pubkey), consumer.accounts.map { it.first }.toSet())
        assertEquals(2, consumer.accounts.size)
        consumer.accounts.forEach { (address, account) ->
            assertSameAccount(if (address == accountA.pubkey) accountA else accountB, account)
        }
        assertEquals(0, consumer.restarts)
    }

    @Test
    fun `getProgramAccounts with dataSlice gives only the sliced bytes`() {
        val consumer = RecordingConsumer()
        val slot =
            client().getProgramAccounts(
                program,
                listOf(AccountFilter.Memcmp(0, tag)),
                DataSlice(offset = 8, length = 4),
                consumer,
            )
        assertEquals(1_234L, slot)
        val byAddress = consumer.accounts.toMap()
        assertEquals(setOf(accountA.pubkey, accountB.pubkey, accountWrongSize.pubkey), byAddress.keys)
        assertContentEquals(byteArrayOf(0, 1, 2, 3), byAddress.getValue(accountA.pubkey).data)
        assertContentEquals(byteArrayOf(100, 101, 102, 103), byAddress.getValue(accountB.pubkey).data)
        assertContentEquals(byteArrayOf(0, 0, 0, 0), byAddress.getValue(accountWrongSize.pubkey).data)
        assertEquals(0, consumer.restarts)
    }

    @Test
    fun `getProgramAccounts with no match gives no account and the context slot`() {
        val consumer = RecordingConsumer()
        assertEquals(1_234L, client().getProgramAccounts(address(60), emptyList(), null, consumer))
        assertTrue(consumer.accounts.isEmpty())
    }

    // ---- Error kinds ----

    @Test
    fun `mode DOWN gives HTTP_STATUS`() {
        server.mode = FakeRpcMode.DOWN
        val error = assertFailsWith<RpcException> { client().getSlot() }
        assertEquals(RpcErrorKind.HTTP_STATUS, error.kind)
        assertEquals(503, error.httpStatus)
        assertNull(error.rpcCode)
    }

    @Test
    fun `mode HANG gives TIMEOUT within the timeout plus 1 second`() {
        server.mode = FakeRpcMode.HANG
        val timeout = Duration.ofSeconds(1)
        val started = System.nanoTime()
        val error = assertFailsWith<RpcException> { client(timeout = timeout).getSlot() }
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertEquals(RpcErrorKind.TIMEOUT, error.kind)
        assertTrue(elapsed >= timeout, "Gave up after $elapsed, before the timeout")
        assertTrue(elapsed < timeout.plusSeconds(1), "Gave up after $elapsed")
    }

    @Test
    fun `mode HANG gives TIMEOUT for getProgramAccounts after scan-timeout, not request-timeout`() {
        server.mode = FakeRpcMode.HANG
        // request-timeout 3 s, scan-timeout 1 s: a scan held to the request limit cannot pass this test.
        val scanTimeout = Duration.ofSeconds(1)
        val started = System.nanoTime()
        val error =
            assertFailsWith<RpcException> {
                client(timeout = Duration.ofSeconds(3), scanTimeout = scanTimeout)
                    .getProgramAccounts(program, emptyList(), null, RecordingConsumer())
            }
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertEquals(RpcErrorKind.TIMEOUT, error.kind)
        assertTrue(elapsed >= scanTimeout, "Gave up after $elapsed, before the scan-timeout")
        assertTrue(elapsed < scanTimeout.plusSeconds(1), "Gave up after $elapsed")
    }

    @Test
    fun `mode RPC_ERROR gives RPC_ERROR with code -32005`() {
        server.mode = FakeRpcMode.RPC_ERROR
        val error = assertFailsWith<RpcException> { client().getAccountInfo(accountA.pubkey) }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(-32005, error.rpcCode)
        assertEquals(200, error.httpStatus)
    }

    @Test
    fun `a stopped server gives TRANSPORT`() {
        val url = server.url
        server.stop()
        val error = assertFailsWith<RpcException> { client(url = url).getSlot() }
        assertEquals(RpcErrorKind.TRANSPORT, error.kind)
        assertNull(error.httpStatus)
    }

    @Test
    fun `a non-JSON 2xx answer gives BAD_RESPONSE`() {
        val other = FixedAnswerServer(200, "<html>hello</html>", "text/html").also { closeables += it }
        val error = assertFailsWith<RpcException> { client(url = other.url).getSlot() }
        assertEquals(RpcErrorKind.BAD_RESPONSE, error.kind)
        assertEquals(200, error.httpStatus)
    }

    @Test
    fun `a refused method (HTTP 403 with code -32602) gives RPC_ERROR with code -32602 and HTTP status 403`() {
        server.setRefusals(setOf("getProgramAccounts"))
        val error =
            assertFailsWith<RpcException> { client().getProgramAccounts(program, emptyList(), null, RecordingConsumer()) }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(-32602, error.rpcCode)
        assertEquals(403, error.httpStatus)
        assertEquals("Refused by fake server", error.rpcMessage)
    }

    @Test
    fun `a JSON-RPC error inside an HTTP 200 answer gives RPC_ERROR with its code`() {
        val other =
            FixedAnswerServer(
                200,
                """{"jsonrpc":"2.0","error":{"code":429,"message":"Too many requests for a specific RPC call"},"id":1}""",
            ).also { closeables += it }
        val error = assertFailsWith<RpcException> { client(url = other.url).getSlot() }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(429, error.rpcCode)
        assertEquals(200, error.httpStatus)
    }

    // ---- Observer ----

    @Test
    fun `the observer gets one success event per call with its slot`() {
        val rpc = client()
        rpc.getSlot()
        rpc.getEpochInfo()
        rpc.getAccountInfo(accountA.pubkey)
        rpc.getMultipleAccounts(listOf(accountA.pubkey))
        server.slot = 2_000
        rpc.getProgramAccounts(program, emptyList(), null, RecordingConsumer())
        assertEquals(
            listOf("getSlot", "getEpochInfo", "getAccountInfo", "getMultipleAccounts", "getProgramAccounts"),
            observer.events.map { it.method },
        )
        assertEquals(
            listOf(1_234L, 1_234L, 1_234L, 1_234L, 2_000L),
            observer.events.map { assertIs<RpcOutcome.Success>(it.outcome).slot },
        )
        observer.events.forEach {
            assertEquals("free-1", it.providerName)
            assertFalse(it.duration.isNegative)
        }
    }

    /** Runs [call], which must fail; checks that it gave exactly one event, and gives the exception and the event. */
    private fun failureOf(call: () -> Unit): Pair<RpcException, RpcCallEvent> {
        observer.events.clear()
        val error = assertFailsWith<RpcException> { call() }
        assertEquals(1, observer.events.size)
        val event = observer.events.single()
        assertIs<RpcOutcome.Failure>(event.outcome)
        return error to event
    }

    private val RpcCallEvent.failure get() = outcome as RpcOutcome.Failure

    /** SOLANADEXA-78: the event values are the values of the thrown exception for the same call. */
    private fun assertSameAsException(
        error: RpcException,
        event: RpcCallEvent,
    ) {
        assertEquals(error.providerName, event.providerName)
        assertEquals(error.method, event.method)
        assertEquals(error.kind, event.failure.kind)
        assertEquals(error.rpcCode, event.failure.rpcCode)
        assertEquals(error.httpStatus, event.failure.httpStatus)
        assertEquals(error.rpcMessage, event.failure.rpcMessage)
    }

    @Test
    fun `SOLANADEXA-78 mode DOWN gives an HTTP_STATUS event with status 503`() {
        server.mode = FakeRpcMode.DOWN
        val (error, event) = failureOf { client().getSlot() }
        assertEquals(RpcOutcome.Failure(RpcErrorKind.HTTP_STATUS, rpcCode = null, httpStatus = 503, rpcMessage = null), event.outcome)
        assertSameAsException(error, event)
    }

    @Test
    fun `SOLANADEXA-78 a refused method gives an RPC_ERROR event with code -32602, status 403, and the message`() {
        server.setRefusals(setOf("getAccountInfo"))
        val (error, event) = failureOf { client().getAccountInfo(accountA.pubkey) }
        assertEquals(
            RpcOutcome.Failure(RpcErrorKind.RPC_ERROR, rpcCode = -32602, httpStatus = 403, rpcMessage = "Refused by fake server"),
            event.outcome,
        )
        assertSameAsException(error, event)
    }

    @Test
    fun `SOLANADEXA-78 mode RPC_ERROR gives an RPC_ERROR event with code -32005, status 200, and the server message`() {
        server.mode = FakeRpcMode.RPC_ERROR
        val (error, event) = failureOf { client().getEpochInfo() }
        assertEquals(
            RpcOutcome.Failure(RpcErrorKind.RPC_ERROR, rpcCode = -32005, httpStatus = 200, rpcMessage = "Node is unhealthy"),
            event.outcome,
        )
        assertSameAsException(error, event)
    }

    @Test
    fun `SOLANADEXA-78 TIMEOUT, TRANSPORT, and BAD_RESPONSE events have no HTTP status, code, or message`() {
        server.mode = FakeRpcMode.HANG
        val (timeoutError, timeout) =
            failureOf { client(timeout = Duration.ofMillis(300)).getMultipleAccounts(listOf(accountA.pubkey)) }
        assertEquals(RpcOutcome.Failure(RpcErrorKind.TIMEOUT, null, null, null), timeout.outcome)
        assertEquals("getMultipleAccounts", timeout.method)
        assertSameAsException(timeoutError, timeout)

        val stopped = FixedAnswerServer(200, "{}")
        val stoppedUrl = stopped.url
        stopped.close()
        val (transportError, transport) = failureOf { client(url = stoppedUrl).getSlot() }
        assertEquals(RpcOutcome.Failure(RpcErrorKind.TRANSPORT, null, null, null), transport.outcome)
        assertSameAsException(transportError, transport)

        // The exception keeps the HTTP status of a BAD_RESPONSE answer; the event does not (architecture.md 4.1).
        val bad = FixedAnswerServer(200, "nope").also { closeables += it }
        val (badError, badEvent) = failureOf { client(url = bad.url).getSlot() }
        assertEquals(RpcOutcome.Failure(RpcErrorKind.BAD_RESPONSE, null, null, null), badEvent.outcome)
        assertEquals(badError.kind, badEvent.failure.kind)
        assertEquals(badError.rpcCode, badEvent.failure.rpcCode)
        assertEquals(badError.rpcMessage, badEvent.failure.rpcMessage)
    }

    @Test
    fun `SOLANADEXA-78 an RPC_ERROR in a non-2xx answer keeps its own status, code, and message`() {
        val other =
            FixedAnswerServer(429, """{"jsonrpc":"2.0","error":{"code":-32429,"message":"Rate limit"},"id":1}""")
                .also { closeables += it }
        val (error, event) = failureOf { client(url = other.url).getAccountInfo(accountA.pubkey) }
        assertEquals(
            RpcOutcome.Failure(RpcErrorKind.RPC_ERROR, rpcCode = -32429, httpStatus = 429, rpcMessage = "Rate limit"),
            event.outcome,
        )
        assertSameAsException(error, event)
    }

    @Test
    fun `SOLANADEXA-78 method is the JSON-RPC method name in success and failure events of all five methods`() {
        val names = listOf("getSlot", "getEpochInfo", "getAccountInfo", "getMultipleAccounts", "getProgramAccounts")
        val calls: List<(SolanaRpc) -> Unit> =
            listOf(
                { it.getSlot() },
                { it.getEpochInfo() },
                { it.getAccountInfo(accountA.pubkey) },
                { it.getMultipleAccounts(listOf(accountA.pubkey)) },
                { it.getProgramAccounts(program, emptyList(), null, RecordingConsumer()) },
            )
        val rpc = client()
        calls.forEach { it(rpc) }
        assertEquals(names, observer.events.map { it.method })
        assertTrue(observer.events.all { it.outcome is RpcOutcome.Success })

        server.mode = FakeRpcMode.DOWN
        observer.events.clear()
        calls.forEach { call -> assertFailsWith<RpcException> { call(rpc) } }
        assertEquals(names, observer.events.map { it.method })
        assertTrue(observer.events.all { it.outcome is RpcOutcome.Failure })
    }

    @Test
    fun `SOLANADEXA-78 a successful getEpochInfo gives an event whose slot is absoluteSlot`() {
        server.slot = 987_654
        val info = client().getEpochInfo()
        assertEquals(987_654L, info.absoluteSlot)
        val event = observer.events.single()
        assertEquals("getEpochInfo", event.method)
        assertEquals(RpcOutcome.Success(info.absoluteSlot), event.outcome)
    }

    @Test
    fun `SOLANADEXA-78 getMultipleAccounts with 101 addresses is refused before sending and gives no event`() {
        val addresses = (0 until 101).map { address(50, it) }
        assertFailsWith<IllegalArgumentException> { client().getMultipleAccounts(addresses) }
        assertEquals(0L, server.requestCount("getMultipleAccounts"))
        assertTrue(observer.events.isEmpty())
    }

    // ---- Requests ----

    @Test
    fun `one call sends exactly one HTTP request`() {
        val rpc = client()
        rpc.getSlot()
        rpc.getEpochInfo()
        rpc.getAccountInfo(accountA.pubkey)
        rpc.getMultipleAccounts(listOf(accountA.pubkey, accountB.pubkey))
        rpc.getProgramAccounts(program, listOf(AccountFilter.DataSize(40)), DataSlice(0, 8), RecordingConsumer())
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
    fun `a failed call is not retried`() {
        server.mode = FakeRpcMode.DOWN
        assertFailsWith<RpcException> { client().getSlot() }
        server.mode = FakeRpcMode.RPC_ERROR
        assertFailsWith<RpcException> { client().getAccountInfo(accountA.pubkey) }
        assertEquals(mapOf("getSlot" to 1L, "getAccountInfo" to 1L), server.requestCounts())
    }

    @Test
    fun `requests use commitment confirmed, encoding base64, and withContext for getProgramAccounts`() {
        val other =
            FixedAnswerServer(200, """{"jsonrpc":"2.0","result":{"context":{"slot":1},"value":[]},"id":1}""").also {
                closeables +=
                    it
            }
        val rpc = client(url = other.url)
        rpc.getProgramAccounts(
            program,
            listOf(AccountFilter.DataSize(637), AccountFilter.Memcmp(0, byteArrayOf(1, 0))),
            DataSlice(72, 160),
            RecordingConsumer(),
        )
        assertFailsWith<RpcException> { rpc.getAccountInfo(accountA.pubkey) } // the fixed answer has no account value shape
        val mapper = JsonMapper.builder().build()
        val scan = mapper.readTree(other.requestBodies[0])
        assertEquals("2.0", scan.get("jsonrpc").stringValue())
        assertEquals("getProgramAccounts", scan.get("method").stringValue())
        assertEquals(program, scan.get("params").get(0).stringValue())
        val config = scan.get("params").get(1)
        assertEquals("confirmed", config.get("commitment").stringValue())
        assertEquals("base64", config.get("encoding").stringValue())
        assertTrue(config.get("withContext").booleanValue())
        assertEquals(
            637L,
            config
                .get("filters")
                .get(0)
                .get("dataSize")
                .longValue(),
        )
        assertEquals(
            0,
            config
                .get("filters")
                .get(1)
                .get("memcmp")
                .get("offset")
                .intValue(),
        )
        assertEquals(
            "5R",
            config
                .get("filters")
                .get(1)
                .get("memcmp")
                .get("bytes")
                .stringValue(),
        )
        assertEquals(72, config.get("dataSlice").get("offset").intValue())
        assertEquals(160, config.get("dataSlice").get("length").intValue())

        val info = mapper.readTree(other.requestBodies[1]).get("params").get(1)
        assertEquals("confirmed", info.get("commitment").stringValue())
        assertEquals("base64", info.get("encoding").stringValue())
    }

    // ---- No URL in messages ----

    @Test
    fun `no exception message holds the URL`() {
        val marker = "SECRET-MARKER-31"
        val markedUrl = URI.create("${server.url}?api-key=$marker")
        val errors = mutableListOf<Throwable>()
        val rpc = client(url = markedUrl, timeout = Duration.ofMillis(300))
        for (mode in FakeRpcMode.entries - FakeRpcMode.UP) {
            server.mode = mode
            errors += assertFailsWith<RpcException> { rpc.getSlot() }
        }
        server.mode = FakeRpcMode.UP
        server.setRefusals(setOf("getSlot"))
        errors += assertFailsWith<RpcException> { rpc.getSlot() }

        val bad = FixedAnswerServer(200, "nope").also { closeables += it }
        errors += assertFailsWith<RpcException> { client(url = URI.create("${bad.url}?api-key=$marker")).getSlot() }

        val markedHostUrl = URI.create("http://$marker.invalid:1/")
        errors += assertFailsWith<RpcException> { client(url = markedHostUrl).getSlot() }

        server.stop()
        errors += assertFailsWith<RpcException> { client(url = markedUrl).getSlot() }

        errors.forEach { error ->
            generateSequence(error) { it.cause }.forEach { inChain ->
                assertFalse(inChain.message.orEmpty().contains(marker), "Message holds the URL: ${inChain.message}")
                assertFalse(inChain.toString().contains(marker), "Text holds the URL: $inChain")
            }
            assertTrue(error.message!!.contains("free-1"), "Message names the provider: ${error.message}")
        }
        assertFalse(rpc.toString().contains(marker))
    }

    @Test
    fun `a URL the client cannot use is refused at construction, and the message does not hold the URL`() {
        val marker = "SECRET-MARKER-31"
        val badUrls =
            listOf(
                URI.create("http:///path?api-key=$marker"),
                URI.create("ftp://host.invalid/path?api-key=$marker"),
                URI.create("path/only?api-key=$marker"),
                URI.create("mailto:$marker@host.invalid"),
                URI.create("http://user:$marker@/path"),
            )
        for (badUrl in badUrls) {
            val error = assertFailsWith<IllegalArgumentException> { SolanaRpcClient("free-1", badUrl, Duration.ofSeconds(1), observer) }
            generateSequence<Throwable>(error) { it.cause }.forEach { inChain ->
                assertFalse(inChain.message.orEmpty().contains(marker), "Message holds the URL: ${inChain.message}")
                assertFalse(inChain.toString().contains(marker), "Text holds the URL: $inChain")
            }
            assertNull(error.cause, "The JDK error is not kept as the cause")
            assertTrue(error.message!!.contains("free-1"), "Message names the provider: ${error.message}")
        }
        assertTrue(observer.events.isEmpty(), "No call was made, so the observer gets no event")
    }
}
