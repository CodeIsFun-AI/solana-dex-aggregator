package dexagg.solana.rpc.qa058

// QA acceptance tests for SOLANADEXA-58 (architecture.md 3.1, 4.1, 4.2, ADR-009, ADR-011).
// Written by QA from the task's criteria. They use only the public API of `solana-rpc`
// (SolanaRpc, SolanaRpcClient, RpcProviderPool, ScanConsumer) and the fake RPC server, or a small
// JDK HTTP server for answers the fake cannot give (slow or cut answers). The spec
// `acceptance-tests/tests/rpc-client/solanadexa-58-rpc-scans.spec.ts` copies this file into a
// clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import com.sun.net.httpserver.HttpServer
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.PoolProvider
import dexagg.solana.rpc.RpcCallEvent
import dexagg.solana.rpc.RpcErrorKind
import dexagg.solana.rpc.RpcException
import dexagg.solana.rpc.RpcObserver
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.RpcProviderPool
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Qa058ScanIntegrationTest {
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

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
        return text.reverse().toString()
    }

    private fun keyBytes(seed: Int) = ByteArray(32) { index -> if (index == 0) 9 else (seed * 3 + index * 5 + 1).toByte() }

    private fun key(seed: Int): String = base58(keyBytes(seed))

    private val tokenProgram = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    private val otherProgram = key(71)
    private val mint = 201
    private val otherMint = 202
    private val owner = 301
    private val otherOwner = 302
    private val start = 456_789_012L

    private fun tokenData(
        mintSeed: Int,
        ownerSeed: Int,
        amount: Long,
    ): ByteArray {
        val data = ByteArray(165)
        keyBytes(mintSeed).copyInto(data, 0)
        keyBytes(ownerSeed).copyInto(data, 32)
        for (i in 0 until 8) data[64 + i] = (amount shr (8 * i)).toByte()
        return data
    }

    private fun tokenAccount(
        seed: Int,
        mintSeed: Int,
        ownerSeed: Int,
        amount: Long,
    ) = FakeAccount(key(seed), tokenProgram, 2000L + seed, false, tokenData(mintSeed, ownerSeed, amount))

    // Matching token accounts T1..T3 (mint, owner); T4 other mint; T5 other owner.
    private val t1 = tokenAccount(1, mint, owner, 111)
    private val t2 = tokenAccount(2, mint, owner, 222)
    private val t3 = tokenAccount(3, mint, owner, 333)
    private val t4 = tokenAccount(4, otherMint, owner, 444)
    private val t5 = tokenAccount(5, mint, otherOwner, 555)
    private val g1 = FakeAccount(key(11), otherProgram, 1011, false, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
    private val g2 = FakeAccount(key(12), otherProgram, 1012, false, byteArrayOf(9, 2, 3, 4, 5, 6, 7, 8))
    private val g3 = FakeAccount(key(13), otherProgram, 1013, false, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
    private val missing = key(99)

    private fun fake(vararg extra: FakeAccount): FakeRpcServer {
        val server = FakeRpcServer.start(Snapshot(slot = start, epoch = 802, accounts = listOf(t1, t2, t3, t4, t5, g1, g2, g3) + extra))
        toClose += server
        return server
    }

    private fun client(
        url: URI,
        request: Duration = Duration.ofSeconds(5),
        scan: Duration = Duration.ofSeconds(5),
        observer: RpcObserver = RpcObserver.NONE,
        name: String = "qa-provider",
    ): SolanaRpcClient {
        val client = SolanaRpcClient(name, url, request, observer, null, scan)
        toClose += client
        return client
    }

    /** Like a real caller: forgets everything on restart. */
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
            accounts.clear()
        }
    }

    private class Events : RpcObserver {
        val list: MutableList<RpcCallEvent> = CopyOnWriteArrayList()

        override fun onCall(event: RpcCallEvent) {
            list += event
        }
    }

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun entry(account: FakeAccount): String =
        """{"pubkey":"${account.pubkey}","account":{"data":["${b64(account.data)}","base64"],"executable":false,"lamports":${account.lamports},"owner":"${account.owner}","rentEpoch":0,"space":${account.data.size}}}"""

    /** A small server. [handler] decides the answer for each POST. */
    private class Canned(
        private val handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
    ) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        private val executor = Executors.newVirtualThreadPerTaskExecutor()
        val requests = AtomicLong()
        val url: URI get() = URI.create("http://127.0.0.1:${server.address.port}/")

        init {
            server.executor = executor
            server.createContext("/") { exchange ->
                requests.incrementAndGet()
                try {
                    exchange.requestBody.readAllBytes()
                    handler(exchange)
                } catch (_: Exception) {
                    // the client may have gone
                } finally {
                    runCatching { exchange.close() }
                }
            }
            server.start()
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun canned(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): Canned = Canned(handler).also { toClose += it }

    private fun send(
        exchange: com.sun.net.httpserver.HttpExchange,
        body: String,
    ) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    /** Sends a 200 header that promises more bytes than it sends, then closes: a cut answer. */
    private fun sendCut(
        exchange: com.sun.net.httpserver.HttpExchange,
        accounts: List<FakeAccount>,
    ) {
        val head = """{"jsonrpc":"2.0","result":{"context":{"slot":$start},"value":[${accounts.joinToString(",") { entry(it) }},"""
        val bytes = head.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong() + 5000)
        exchange.responseBody.write(bytes)
        exchange.responseBody.flush()
        exchange.close()
    }

    private fun fullAnswer(accounts: List<FakeAccount>) =
        """{"jsonrpc":"2.0","result":{"context":{"slot":$start},"value":[${accounts.joinToString(",") { entry(it) }}]},"id":1}"""

    private fun pool(vararg providers: PoolProvider): RpcProviderPool {
        val pool = RpcProviderPool(providers.toList(), Duration.ofSeconds(30))
        toClose += pool
        return pool
    }

    private fun free(
        name: String,
        url: URI,
        observer: RpcObserver = RpcObserver.NONE,
    ) = PoolProvider(name, RpcProviderKind.FREE, client(url, observer = observer, name = name))

    private fun paid(
        name: String,
        url: URI,
    ) = PoolProvider(name, RpcProviderKind.PAID, client(url, name = name))

    private val expectedTokenAddresses get() = listOf(t1, t2, t3).map { it.pubkey }.toSet()

    // ---------- Q-058-1 .. 2: getMultipleAccounts with dataSlice ----------

    @Test
    fun `Q-058-1 getMultipleAccounts with dataSlice gives only the slice, in order, missing kept`() {
        val server = fake()
        val rpc = client(server.url)
        val result = rpc.getMultipleAccounts(listOf(g3.pubkey, missing, g1.pubkey), DataSlice(2, 4))
        assertEquals(start, result.contextSlot)
        assertEquals(3, result.accounts.size)
        assertContentEquals(g3.data.copyOfRange(2, 6), result.accounts[0]!!.data)
        assertNull(result.accounts[1])
        assertContentEquals(g1.data.copyOfRange(2, 6), result.accounts[2]!!.data)
        assertEquals(g3.lamports, result.accounts[0]!!.lamports)
        assertEquals(g3.owner, result.accounts[0]!!.owner)
    }

    @Test
    fun `Q-058-2 getMultipleAccounts with a slice beyond the data gives empty data, without slice gives all`() {
        val server = fake()
        val rpc = client(server.url)
        val full = rpc.getMultipleAccounts(listOf(g1.pubkey))
        assertContentEquals(g1.data, full.accounts[0]!!.data)
        val beyond = rpc.getMultipleAccounts(listOf(g1.pubkey), DataSlice(50, 4))
        assertEquals(0, beyond.accounts[0]!!.data.size)
    }

    // ---------- Q-058-3 .. 6: getTokenAccountsByOwner and getProgramAccounts ----------

    @Test
    fun `Q-058-3 getTokenAccountsByOwner gives the token accounts of the owner and mint, with the slot`() {
        val server = fake()
        val rpc = client(server.url)
        val consumer = Collect()
        val slot = rpc.getTokenAccountsByOwner(key(owner), key(mint), null, consumer)
        assertEquals(start, slot)
        assertEquals(expectedTokenAddresses, consumer.accounts.map { it.first }.toSet())
        assertEquals(3, consumer.accounts.size)
        assertEquals(0, consumer.restarts)
        val first = consumer.accounts.first { it.first == t1.pubkey }.second
        assertContentEquals(t1.data, first.data)
        assertEquals(tokenProgram, first.owner)
        assertEquals(t1.lamports, first.lamports)
    }

    @Test
    fun `Q-058-4 getTokenAccountsByOwner with dataSlice of the amount gives 8 bytes per account`() {
        val server = fake()
        val rpc = client(server.url)
        val consumer = Collect()
        rpc.getTokenAccountsByOwner(key(owner), key(mint), DataSlice(64, 8), consumer)
        assertEquals(3, consumer.accounts.size)
        for ((address, account) in consumer.accounts) {
            val source = listOf(t1, t2, t3).first { it.pubkey == address }
            assertContentEquals(source.data.copyOfRange(64, 72), account.data)
        }
    }

    @Test
    fun `Q-058-5 getTokenAccountsByOwner with no match gives no account and the slot`() {
        val server = fake()
        val rpc = client(server.url)
        val consumer = Collect()
        val slot = rpc.getTokenAccountsByOwner(key(owner), key(777), null, consumer)
        assertEquals(start, slot)
        assertEquals(0, consumer.accounts.size)
    }

    @Test
    fun `Q-058-6 getProgramAccounts with filters and dataSlice gives the slice of each match`() {
        val server = fake()
        val rpc = client(server.url)
        val consumer = Collect()
        val slot =
            rpc.getProgramAccounts(
                otherProgram,
                listOf(AccountFilter.DataSize(8), AccountFilter.Memcmp(1, byteArrayOf(2, 3))),
                DataSlice(0, 3),
                consumer,
            )
        assertEquals(start, slot)
        assertEquals(setOf(g1.pubkey, g2.pubkey), consumer.accounts.map { it.first }.toSet())
        for ((address, account) in consumer.accounts) {
            val source = listOf(g1, g2).first { it.pubkey == address }
            assertContentEquals(source.data.copyOfRange(0, 3), account.data)
        }
    }

    // ---------- Q-058-7: large scan with heap 256 MB ----------

    @Test
    fun `Q-058-7 a scan of 200000 accounts runs with a heap of 256 MB and no full list`() {
        assertTrue(Runtime.getRuntime().maxMemory() < 400L * 1024 * 1024, "the test JVM must have about 256 MB of heap")
        // The fake server builds a whole answer in memory, so it cannot send 200,000 accounts inside a 256 MB JVM.
        // QA's own server writes the answer account by account (chunked), so only the client is measured.
        val total = 200_000
        val server =
            canned { exchange ->
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 0)
                val out = java.io.BufferedOutputStream(exchange.responseBody, 64 * 1024)
                out.write("""{"jsonrpc":"2.0","result":{"context":{"slot":$start},"value":[""".toByteArray())
                for (i in 0 until total) {
                    if (i > 0) out.write(','.code)
                    val address = base58(ByteArray(32) { index -> if (index == 0) 9 else if (index < 4) (i shr (8 * (index - 1))).toByte() else 3 })
                    out.write(
                        """{"pubkey":"$address","account":{"data":["AQIDBA==","base64"],"executable":false,"lamports":5,"owner":"$otherProgram","rentEpoch":0,"space":4}}""".toByteArray(),
                    )
                }
                out.write("""]},"id":1}""".toByteArray())
                out.flush()
            }
        val rpc = client(server.url, request = Duration.ofSeconds(60), scan = Duration.ofSeconds(120))
        var count = 0L
        var bytes = 0L
        val slot =
            rpc.getProgramAccounts(
                otherProgram,
                emptyList(),
                null,
                object : ScanConsumer {
                    override fun onAccount(
                        address: String,
                        account: Account,
                    ) {
                        count++
                        bytes += account.dataSize
                    }

                    override fun onRestart() = Unit
                },
            )
        assertEquals(start, slot)
        assertEquals(200_000L, count)
        assertEquals(800_000L, bytes)
    }

    // ---------- Q-058-8 .. 10: timeouts ----------

    @Test
    fun `Q-058-8 a slow answer within scan-timeout works for a scan but fails other calls at request-timeout`() {
        val server =
            canned { exchange ->
                Thread.sleep(1500)
                send(exchange, fullAnswer(listOf(t1)))
            }
        // The same slow server serves both calls: the scan waits (scan-timeout), the other call gives up (request-timeout).
        val rpc = client(server.url, request = Duration.ofMillis(500), scan = Duration.ofSeconds(10))
        val consumer = Collect()
        val slot = rpc.getTokenAccountsByOwner(key(owner), key(mint), null, consumer)
        assertEquals(start, slot)
        assertEquals(1, consumer.accounts.size)
        val error = assertFailsWith<RpcException> { rpc.getMultipleAccounts(listOf(t1.pubkey)) }
        assertEquals(RpcErrorKind.TIMEOUT, error.kind)
    }

    @Test
    fun `Q-058-9 a scan with a short scan-timeout fails with TIMEOUT while a call of the same speed works with request-timeout`() {
        val server =
            canned { exchange ->
                Thread.sleep(1500)
                send(exchange, """{"jsonrpc":"2.0","result":{"context":{"slot":$start},"value":[null]},"id":1}""")
            }
        val rpc = client(server.url, request = Duration.ofSeconds(10), scan = Duration.ofMillis(500))
        val began = System.nanoTime()
        val error = assertFailsWith<RpcException> { rpc.getProgramAccounts(otherProgram, emptyList(), null, Collect()) }
        assertEquals(RpcErrorKind.TIMEOUT, error.kind)
        assertTrue(Duration.ofNanos(System.nanoTime() - began) < Duration.ofSeconds(1500L / 1000 + 3), "must give up near scan-timeout")
        val other = rpc.getMultipleAccounts(listOf(t1.pubkey))
        assertEquals(start, other.contextSlot)
    }

    @Test
    fun `Q-058-10 a scan on a hanging server fails with TIMEOUT near scan-timeout, getTokenAccountsByOwner too`() {
        val server = fake()
        server.mode = FakeRpcMode.HANG
        val rpc = client(server.url, request = Duration.ofSeconds(20), scan = Duration.ofMillis(700))
        val began = System.nanoTime()
        val error = assertFailsWith<RpcException> { rpc.getTokenAccountsByOwner(key(owner), key(mint), null, Collect()) }
        assertEquals(RpcErrorKind.TIMEOUT, error.kind)
        assertTrue(Duration.ofNanos(System.nanoTime() - began) < Duration.ofSeconds(8), "must give up near scan-timeout, not request-timeout")
    }

    // ---------- Q-058-11: broken answer ----------

    @Test
    fun `Q-058-11 an answer cut in the middle of a scan fails with TRANSPORT or BAD_RESPONSE and the client never calls onRestart`() {
        val server = canned { sendCut(it, listOf(t1, t2)) }
        val rpc = client(server.url)
        val consumer = Collect()
        val error = assertFailsWith<RpcException> { rpc.getTokenAccountsByOwner(key(owner), key(mint), null, consumer) }
        assertTrue(error.kind == RpcErrorKind.TRANSPORT || error.kind == RpcErrorKind.BAD_RESPONSE, "kind was ${error.kind}")
        assertEquals(0, consumer.restarts)
        assertEquals(1L, server.requests.get())
    }

    @Test
    fun `Q-058-12 a body that is not JSON in a 2xx scan answer fails with BAD_RESPONSE`() {
        val server = canned { send(it, "this is not json") }
        val rpc = client(server.url)
        val error = assertFailsWith<RpcException> { rpc.getProgramAccounts(otherProgram, emptyList(), null, Collect()) }
        assertEquals(RpcErrorKind.BAD_RESPONSE, error.kind)
    }

    // ---------- Q-058-13 .. 17: the pool ----------

    @Test
    fun `Q-058-13 pool - a scan that breaks on one provider and works on the next gives onRestart once, then every account`() {
        val broken = canned { sendCut(it, listOf(t1, t2)) }
        val good = fake()
        val pool = pool(free("broken", broken.url), free("good", good.url))
        val consumer = Collect()
        val slot = pool.getTokenAccountsByOwner(key(owner), key(mint), null, consumer)
        assertEquals(start, slot)
        assertEquals(1, consumer.restarts)
        assertEquals(3, consumer.accounts.size)
        assertEquals(expectedTokenAddresses, consumer.accounts.map { it.first }.toSet())
        assertEquals(1L, broken.requests.get())
        assertEquals(1L, good.requestCount("getTokenAccountsByOwner"))
    }

    @Test
    fun `Q-058-14 pool - a refused token account scan goes to the next provider, the refuser stays up`() {
        val refuser = fake()
        refuser.setRefusals(setOf("getTokenAccountsByOwner"))
        val good = fake()
        val pool = pool(free("refuser", refuser.url), free("good", good.url))
        val consumer = Collect()
        pool.getTokenAccountsByOwner(key(owner), key(mint), null, consumer)
        assertEquals(expectedTokenAddresses, consumer.accounts.map { it.first }.toSet())
        assertTrue(pool.isUp("refuser"))
        assertTrue(pool.isUp("good"))
        assertEquals(1L, refuser.requestCount("getTokenAccountsByOwner"))
        assertEquals(1L, good.requestCount("getTokenAccountsByOwner"))
        // other calls still reach the refuser
        repeat(2) { pool.getSlot() }
        assertTrue(refuser.requestCount("getSlot") >= 1)
    }

    @Test
    fun `Q-058-15 pool - a refused getProgramAccounts scan goes to the paid backup only when all free providers refuse`() {
        val f1 = fake()
        val f2 = fake()
        val p = fake()
        f1.setRefusals(setOf("getProgramAccounts"))
        f2.setRefusals(setOf("getProgramAccounts"))
        val pool = pool(free("f1", f1.url), free("f2", f2.url), paid("p", p.url))
        val consumer = Collect()
        pool.getProgramAccounts(otherProgram, listOf(AccountFilter.DataSize(8)), null, consumer)
        assertEquals(setOf(g1.pubkey, g2.pubkey), consumer.accounts.map { it.first }.toSet())
        assertEquals(1L, p.requestCount("getProgramAccounts"))
        assertTrue(pool.isUp("f1") && pool.isUp("f2"))
        // other calls never reach the paid backup
        repeat(4) { pool.getSlot() }
        assertEquals(0L, p.requestCount("getSlot"))
    }

    @Test
    fun `Q-058-16 pool - all providers refusing a scan gives NoProviderAvailable and all stay up`() {
        val f1 = fake()
        val p = fake()
        f1.setRefusals(setOf("getTokenAccountsByOwner"))
        p.setRefusals(setOf("getTokenAccountsByOwner"))
        val pool = pool(free("f1", f1.url), paid("p", p.url))
        val error =
            assertFailsWith<NoProviderAvailableException> {
                pool.getTokenAccountsByOwner(key(owner), key(mint), null, Collect())
            }
        assertEquals(2, error.errors.size)
        assertTrue(error.errors.all { it.kind == RpcErrorKind.RPC_ERROR && it.rpcCode == -32602 })
        assertTrue(pool.isUp("f1") && pool.isUp("p"))
    }

    @Test
    fun `Q-058-17 pool - getMultipleAccounts with dataSlice works through the pool and a failing provider fails over`() {
        val down = fake()
        down.mode = FakeRpcMode.DOWN
        val good = fake()
        val pool = pool(free("down", down.url), free("good", good.url))
        val result = pool.getMultipleAccounts(listOf(g2.pubkey, missing), DataSlice(1, 3))
        assertEquals(start, result.contextSlot)
        assertContentEquals(g2.data.copyOfRange(1, 4), result.accounts[0]!!.data)
        assertNull(result.accounts[1])
        assertEquals(false, pool.isUp("down"))
    }

    @Test
    fun `Q-058-18 pool - a scan with no working provider fails with NoProviderAvailable that holds each error`() {
        val d1 = fake()
        val d2 = fake()
        d1.mode = FakeRpcMode.DOWN
        d2.mode = FakeRpcMode.DOWN
        val pool = pool(free("d1", d1.url), free("d2", d2.url))
        val consumer = Collect()
        val error = assertFailsWith<NoProviderAvailableException> { pool.getTokenAccountsByOwner(key(owner), key(mint), null, consumer) }
        assertEquals(2, error.errors.size)
        assertTrue(error.errors.all { it.kind == RpcErrorKind.HTTP_STATUS })
        assertEquals(0, consumer.accounts.size)
    }

    // ---------- Q-058-19: observer ----------

    @Test
    fun `Q-058-19 the observer gets one success event per scan, with method and slot`() {
        val server = fake()
        val events = Events()
        val rpc = client(server.url, observer = events)
        rpc.getTokenAccountsByOwner(key(owner), key(mint), null, Collect())
        rpc.getProgramAccounts(otherProgram, emptyList(), null, Collect())
        rpc.getMultipleAccounts(listOf(g1.pubkey), DataSlice(0, 2))
        assertEquals(3, events.list.size)
        assertEquals(listOf("getTokenAccountsByOwner", "getProgramAccounts", "getMultipleAccounts"), events.list.map { it.method })
        events.list.forEach {
            assertEquals("qa-provider", it.providerName)
            val outcome = it.outcome
            assertIs<dexagg.solana.rpc.RpcOutcome.Success>(outcome)
            assertEquals(start, outcome.slot)
        }
    }

    @Test
    fun `Q-058-20 the observer gets one failure event for a cut scan`() {
        val server = canned { sendCut(it, listOf(t1)) }
        val events = Events()
        val rpc = client(server.url, observer = events)
        assertFailsWith<RpcException> { rpc.getTokenAccountsByOwner(key(owner), key(mint), null, Collect()) }
        assertEquals(1, events.list.size)
        assertEquals("getTokenAccountsByOwner", events.list[0].method)
        assertIs<dexagg.solana.rpc.RpcOutcome.Failure>(events.list[0].outcome)
    }
}
