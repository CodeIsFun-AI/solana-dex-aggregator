package dexagg.solana.rpc

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * SOLANADEXA-58: data slices, token accounts by owner, and large streamed scans, against the fake RPC server
 * (architecture.md 4.1, 4.2, 4.4). Covers SOLANADEXA-11 AC 1 (discovery calls).
 */
class ScanIntegrationTest {
    private val tokenProgram = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    private val mint = address(21)
    private val otherMint = address(22)
    private val owner = address(23)
    private val otherOwner = address(24)

    private fun tokenData(
        mintAddress: String,
        ownerAddress: String,
        amount: Long,
    ): ByteArray = decode(mintAddress) + decode(ownerAddress) + ByteArray(8) { (amount shr (8 * it)).toByte() } + ByteArray(100)

    /** Decodes a base58 address of 32 bytes (the module has no decoder; tests need one). */
    private fun decode(text: String): ByteArray {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var number = java.math.BigInteger.ZERO
        text.forEach {
            number =
                number.multiply(java.math.BigInteger.valueOf(58)).add(java.math.BigInteger.valueOf(alphabet.indexOf(it).toLong()))
        }
        val raw = number.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        val leadingZeros = text.takeWhile { it == '1' }.length
        return ByteArray(leadingZeros) + raw
    }

    private val vaultA = FakeAccount(address(31), tokenProgram, 10, false, tokenData(mint, owner, 111))
    private val vaultB = FakeAccount(address(32), tokenProgram, 11, false, tokenData(mint, owner, 222))
    private val wrongMint = FakeAccount(address(33), tokenProgram, 12, false, tokenData(otherMint, owner, 3))
    private val wrongOwner = FakeAccount(address(34), tokenProgram, 13, false, tokenData(mint, otherOwner, 4))
    private val program = address(40)
    private val poolA = FakeAccount(address(41), program, 20, false, ByteArray(64) { it.toByte() })

    private val closeables = mutableListOf<AutoCloseable>()
    private val observer = RecordingObserver()

    @AfterTest
    fun tearDown() = closeables.reversed().forEach { it.close() }

    private fun fake(vararg accounts: FakeAccount): FakeRpcServer =
        FakeRpcServer.start(Snapshot(slot = 900, epoch = 1, accounts = accounts.toList())).also { closeables += it }

    private fun client(
        url: URI,
        requestTimeout: Duration = Duration.ofSeconds(3),
        scanTimeout: Duration = Duration.ofSeconds(10),
    ) = SolanaRpcClient("p", url, requestTimeout, observer, scanTimeout = scanTimeout).also { closeables += it }

    private fun standardServer() = fake(vaultA, vaultB, wrongMint, wrongOwner, poolA)

    // ---- Slices ----

    @Test
    fun `getMultipleAccounts with a data slice returns only those bytes`() {
        val server = standardServer()
        val result = client(server.url).getMultipleAccounts(listOf(poolA.pubkey, address(99)), DataSlice(8, 4))
        assertEquals(900L, result.contextSlot)
        assertContentEquals(byteArrayOf(8, 9, 10, 11), result.accounts[0]!!.data)
        assertEquals(null, result.accounts[1])
    }

    @Test
    fun `getMultipleAccounts without a data slice returns the whole data`() {
        val server = standardServer()
        assertEquals(64, client(server.url).getMultipleAccounts(listOf(poolA.pubkey)).accounts[0]!!.dataSize)
    }

    @Test
    fun `getProgramAccounts with a data slice streams sliced data`() {
        val server = standardServer()
        val consumer = RecordingConsumer()
        val slot = client(server.url).getProgramAccounts(program, emptyList(), DataSlice(0, 2), consumer)
        assertEquals(900L, slot)
        assertContentEquals(
            byteArrayOf(0, 1),
            consumer.accounts
                .single()
                .second.data,
        )
    }

    // ---- Token accounts by owner ----

    @Test
    fun `getTokenAccountsByOwner gives the token accounts of the owner for the mint with the slot`() {
        val server = standardServer()
        val consumer = RecordingConsumer()
        val slot = client(server.url).getTokenAccountsByOwner(owner, mint, null, consumer)
        assertEquals(900L, slot)
        assertEquals(setOf(vaultA.pubkey, vaultB.pubkey), consumer.accounts.map { it.first }.toSet())
        assertEquals(0, consumer.restarts)
    }

    @Test
    fun `getTokenAccountsByOwner with a data slice gives only those bytes`() {
        val server = standardServer()
        val consumer = RecordingConsumer()
        client(server.url).getTokenAccountsByOwner(owner, mint, DataSlice(64, 8), consumer)
        val amounts = consumer.accounts.associate { it.first to it.second.data }
        assertContentEquals(byteArrayOf(111, 0, 0, 0, 0, 0, 0, 0), amounts[vaultA.pubkey])
        assertContentEquals(byteArrayOf(-34, 0, 0, 0, 0, 0, 0, 0), amounts[vaultB.pubkey])
    }

    @Test
    fun `a scan with no match gives no account and the slot`() {
        val server = standardServer()
        val consumer = RecordingConsumer()
        assertEquals(900L, client(server.url).getTokenAccountsByOwner(address(77), mint, null, consumer))
        assertTrue(consumer.accounts.isEmpty())
    }

    @Test
    fun `scans give one observer event each with method and slot`() {
        val server = standardServer()
        val rpc = client(server.url)
        rpc.getTokenAccountsByOwner(owner, mint, null, RecordingConsumer())
        rpc.getProgramAccounts(program, emptyList(), null, RecordingConsumer())
        assertEquals(listOf("getTokenAccountsByOwner", "getProgramAccounts"), observer.events.map { it.method })
        observer.events.forEach { assertEquals(RpcOutcome.Success(900L), it.outcome) }
        assertEquals(1L, server.requestCount("getTokenAccountsByOwner"))
    }

    @Test
    fun `an RPC error of a scan keeps its code and status`() {
        val server = standardServer()
        server.setRefusals(setOf("getTokenAccountsByOwner"))
        val error = assertFailsWith<RpcException> { client(server.url).getTokenAccountsByOwner(owner, mint, null, RecordingConsumer()) }
        assertEquals(RpcErrorKind.RPC_ERROR, error.kind)
        assertEquals(-32602, error.rpcCode)
        assertEquals(403, error.httpStatus)
    }

    @Test
    fun `an HTTP error status of a scan is HTTP_STATUS`() {
        val server = standardServer()
        server.mode = FakeRpcMode.DOWN
        val error = assertFailsWith<RpcException> { client(server.url).getProgramAccounts(program, emptyList(), null, RecordingConsumer()) }
        assertEquals(RpcErrorKind.HTTP_STATUS, error.kind)
        assertEquals(503, error.httpStatus)
    }

    // ---- Large scan (streamed) ----

    @Test
    fun `a scan of 200000 accounts is handed on while the answer is still arriving (heap 256 MB)`() {
        val total = 200_000
        val handedBeforeSecondHalf = AtomicLong(-1)
        val count = AtomicLong()
        val server =
            StreamingServer { out, release ->
                out.write("""{"jsonrpc":"2.0","result":{"context":{"slot":4242},"value":[""".toByteArray())
                for (i in 0 until total) {
                    if (i == total / 2) {
                        out.flush()
                        // The client must have handed on accounts already, before the rest is sent.
                        release.await(20, TimeUnit.SECONDS)
                        handedBeforeSecondHalf.set(count.get())
                    }
                    if (i > 0) out.write(','.code)
                    out.write(accountJson(i).toByteArray())
                }
                out.write("]},\"id\":1}".toByteArray())
            }.also { closeables += it }
        val consumer =
            object : ScanConsumer {
                override fun onAccount(
                    address: String,
                    account: Account,
                ) {
                    if (count.incrementAndGet() == (total / 4).toLong()) server.release.countDown()
                }

                override fun onRestart() = error("the client must not restart")
            }
        val slot =
            client(
                server.url,
                scanTimeout = Duration.ofSeconds(60),
            ).getProgramAccounts(program, emptyList(), DataSlice(0, 8), consumer)
        assertEquals(4242L, slot)
        assertEquals(total.toLong(), count.get())
        assertTrue(handedBeforeSecondHalf.get() >= (total / 4).toLong(), "accounts must arrive before the answer is complete")
    }

    // ---- Broken answers ----

    @Test
    fun `a scan cut in the middle fails with BAD_RESPONSE or TRANSPORT and the client does not call onRestart`() {
        val broken =
            StreamingServer { out, _ ->
                out.write(
                    """{"result":{"context":{"slot":1},"value":[${accountJson(1)},${accountJson(2)},{"pubkey":"x","acc""".toByteArray(),
                )
            }.also { closeables += it }
        val consumer = RecordingConsumer()
        val error = assertFailsWith<RpcException> { client(broken.url).getProgramAccounts(program, emptyList(), null, consumer) }
        assertTrue(error.kind == RpcErrorKind.BAD_RESPONSE || error.kind == RpcErrorKind.TRANSPORT, "was ${error.kind}")
        assertEquals(0, consumer.restarts)
        assertEquals(RpcErrorKind.valueOf(error.kind.name), (observer.events.single().outcome as RpcOutcome.Failure).kind)
    }

    @Test
    fun `a scan that breaks on one provider and works on the next gives onRestart once, then every account`() {
        val broken =
            StreamingServer { out, _ ->
                out.write(
                    """{"result":{"context":{"slot":1},"value":[${accountJson(1)},${accountJson(2)},{"pubkey":"x","acc""".toByteArray(),
                )
            }.also { closeables += it }
        val good = standardServer()
        val pool =
            RpcProviderPool(
                listOf(
                    PoolProvider("F1", RpcProviderKind.FREE, client(broken.url)),
                    PoolProvider("F2", RpcProviderKind.FREE, client(good.url)),
                ),
                Duration.ofSeconds(60),
            )
        closeables += pool
        val order = mutableListOf<String>()
        val consumer =
            object : ScanConsumer {
                override fun onAccount(
                    address: String,
                    account: Account,
                ) {
                    order += address
                }

                override fun onRestart() {
                    order += "RESTART"
                }
            }
        // The first call of a pool goes to F1 (the first free provider), which breaks after two accounts.
        val slot = pool.getTokenAccountsByOwner(owner, mint, null, consumer)
        assertEquals(900L, slot)
        assertEquals(1, order.count { it == "RESTART" })
        val afterRestart = order.drop(order.indexOf("RESTART") + 1)
        assertEquals(order.indexOf("RESTART"), 2, "F1 handed on two accounts before it broke")
        assertEquals(setOf(vaultA.pubkey, vaultB.pubkey), afterRestart.toSet())
        assertEquals(2, afterRestart.size)
        assertTrue(!pool.isUp("F1"))
    }

    // ---- Timeouts ----

    @Test
    fun `scan-timeout applies to a scan, request-timeout to other calls`() {
        // A scan answer that takes about 1.5 s: longer than request-timeout, shorter than scan-timeout.
        val slow =
            StreamingServer { out, _ ->
                out.write("""{"result":{"context":{"slot":9},"value":[""".toByteArray())
                for (i in 0 until 5) {
                    if (i > 0) out.write(','.code)
                    out.write(accountJson(i).toByteArray())
                    out.flush()
                    Thread.sleep(300)
                }
                out.write("]},\"id\":1}".toByteArray())
            }.also { closeables += it }
        val rpc = client(slow.url, requestTimeout = Duration.ofMillis(500), scanTimeout = Duration.ofSeconds(10))
        val consumer = RecordingConsumer()
        assertEquals(9L, rpc.getProgramAccounts(program, emptyList(), null, consumer))
        assertEquals(5, consumer.accounts.size)
    }

    @Test
    fun `a scan that is still reading when scan-timeout ends fails with TIMEOUT`() {
        val stalled =
            StreamingServer { out, release ->
                out.write("""{"result":{"context":{"slot":9},"value":[${accountJson(1)},""".toByteArray())
                out.flush()
                release.await(20, TimeUnit.SECONDS)
            }.also { closeables += it }
        val rpc = client(stalled.url, requestTimeout = Duration.ofSeconds(30), scanTimeout = Duration.ofMillis(600))
        val started = System.nanoTime()
        val error = assertFailsWith<RpcException> { rpc.getTokenAccountsByOwner(owner, mint, null, RecordingConsumer()) }
        stalled.release.countDown()
        assertEquals(RpcErrorKind.TIMEOUT, error.kind)
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(10))
    }

    @Test
    fun `a scan whose server never answers fails with TIMEOUT after scan-timeout, other calls after request-timeout`() {
        val server = standardServer()
        server.mode = FakeRpcMode.HANG
        val rpc = client(server.url, requestTimeout = Duration.ofMillis(400), scanTimeout = Duration.ofMillis(1_200))
        var started = System.nanoTime()
        assertEquals(RpcErrorKind.TIMEOUT, assertFailsWith<RpcException> { rpc.getSlot() }.kind)
        val otherMillis = Duration.ofNanos(System.nanoTime() - started).toMillis()
        started = System.nanoTime()
        assertEquals(
            RpcErrorKind.TIMEOUT,
            assertFailsWith<RpcException> { rpc.getProgramAccounts(program, emptyList(), null, RecordingConsumer()) }.kind,
        )
        val scanMillis = Duration.ofNanos(System.nanoTime() - started).toMillis()
        assertTrue(otherMillis < 1_100, "other call took $otherMillis ms")
        assertTrue(scanMillis >= 1_100, "scan took $scanMillis ms")
    }

    @Test
    fun `scan timeout must be above zero`() {
        assertFailsWith<IllegalArgumentException> {
            SolanaRpcClient("p", URI.create("http://127.0.0.1:1/"), Duration.ofSeconds(1), scanTimeout = Duration.ZERO)
        }
    }

    // ---- Pool ----

    @Test
    fun `a refused token account scan goes to the next provider and the refuser stays up`() {
        val f1 = standardServer()
        val f2 = standardServer()
        f1.setRefusals(setOf("getTokenAccountsByOwner", "getProgramAccounts"))
        val pool =
            RpcProviderPool(
                listOf(
                    PoolProvider("F1", RpcProviderKind.FREE, client(f1.url)),
                    PoolProvider("F2", RpcProviderKind.FREE, client(f2.url)),
                ),
                Duration.ofSeconds(60),
            )
        closeables += pool
        repeat(2) {
            val consumer = RecordingConsumer()
            assertEquals(900L, pool.getTokenAccountsByOwner(owner, mint, null, consumer))
            assertEquals(2, consumer.accounts.size)
            val scan = RecordingConsumer()
            assertEquals(900L, pool.getProgramAccounts(program, emptyList(), null, scan))
            assertEquals(1, scan.accounts.size)
        }
        assertTrue(pool.isUp("F1"))
        assertTrue(f1.requestCount("getTokenAccountsByOwner") >= 1)
        assertEquals(4L, f2.requestCount("getTokenAccountsByOwner") + f2.requestCount("getProgramAccounts"))
    }

    @Test
    fun `all providers refusing a scan gives NoProviderAvailable and keeps them up`() {
        val f1 = standardServer().also { it.setRefusals(setOf("getTokenAccountsByOwner")) }
        val f2 = standardServer().also { it.setRefusals(setOf("getTokenAccountsByOwner")) }
        val pool =
            RpcProviderPool(
                listOf(
                    PoolProvider("F1", RpcProviderKind.FREE, client(f1.url)),
                    PoolProvider("F2", RpcProviderKind.FREE, client(f2.url)),
                ),
                Duration.ofSeconds(60),
            )
        closeables += pool
        val error = assertFailsWith<NoProviderAvailableException> { pool.getTokenAccountsByOwner(owner, mint, null, RecordingConsumer()) }
        assertIs<NoProviderAvailableException>(error)
        assertTrue(pool.isUp("F1") && pool.isUp("F2"))
    }

    @Test
    fun `the pool getMultipleAccounts passes the data slice on`() {
        val server = standardServer()
        val pool = RpcProviderPool(listOf(PoolProvider("F1", RpcProviderKind.FREE, client(server.url))), Duration.ofSeconds(60))
        closeables += pool
        assertContentEquals(byteArrayOf(1, 2), pool.getMultipleAccounts(listOf(poolA.pubkey), DataSlice(1, 2)).accounts[0]!!.data)
    }

    // ---- Helpers ----

    private fun accountJson(i: Int): String {
        val key = Base58.encode(ByteArray(32) { (i shr (8 * (it % 4))).toByte() }.also { it[31] = 1 })
        val data = Base64.getEncoder().encodeToString(ByteArray(8) { i.toByte() })
        return """{"pubkey":"$key","account":{"owner":"O","lamports":$i,"executable":false,"data":["$data","base64"],"rentEpoch":0}}"""
    }

    /** An HTTP server that writes its answer in chunks through [writer], so a test controls the timing and the end. */
    private class StreamingServer(
        private val writer: (java.io.OutputStream, CountDownLatch) -> Unit,
    ) : AutoCloseable {
        val release = CountDownLatch(1)
        private val executor = Executors.newVirtualThreadPerTaskExecutor()
        private val server: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                executor = this@StreamingServer.executor
                createContext("/") { exchange: HttpExchange ->
                    exchange.requestBody.readAllBytes()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, 0)
                    try {
                        java.io.BufferedOutputStream(exchange.responseBody, 8192).use { writer(it, release) }
                    } catch (e: java.io.IOException) {
                        // The client went away.
                    } finally {
                        exchange.close()
                    }
                }
                start()
            }
        val url: URI = URI.create("http://127.0.0.1:${server.address.port}/")

        override fun close() {
            release.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
