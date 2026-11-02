package dexagg.solana.rpc.qa033

// QA acceptance tests for SOLANADEXA-33: the RPC provider pool (architecture.md 4.2, SOLANADEXA-10 AC 2 to AC 8
// at RPC level, and the technical criteria of the task). Written by QA from the task's criteria. They use only the
// public API of `solana-rpc` (RpcProviderPool, PoolProvider, SolanaRpcClient, SolanaRpc, NoProviderAvailableException,
// RpcException) and fake RPC servers, or a small JDK HTTP server for answers the fake cannot give. The spec
// `acceptance-tests/tests/rpc-pool/solanadexa-33-provider-pool.spec.ts` copies this file into a clean clone of the
// commit under test and runs it there. Every test name starts with its scenario ID.

import com.sun.net.httpserver.HttpServer
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.PoolProvider
import dexagg.solana.rpc.RpcErrorKind
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.RpcProviderPool
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class Qa033ProviderPoolIntegrationTest {
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    private val shortProbe = Duration.ofMillis(100)
    private val noProbeInTest = Duration.ofHours(1)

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

    private val program = key(1)
    private val accountCount = 15
    private val addresses = (1..accountCount).map { key(100 + it) }

    private fun snapshot(slot: Long) =
        Snapshot(
            slot = slot,
            epoch = 4,
            accounts = addresses.mapIndexed { index, address -> FakeAccount(address, program, 1_000L + index, false, ByteArray(16) { index.toByte() }) },
        )

    private fun server(slot: Long = 5_000): FakeRpcServer = FakeRpcServer.start(snapshot(slot)).also { toClose += AutoCloseable { it.stop() } }

    private class Spec(
        val name: String,
        val kind: RpcProviderKind,
        val url: URI,
        val maxAccounts: Int = SolanaRpc.MAX_MULTIPLE_ACCOUNTS,
    )

    private fun free(
        name: String,
        server: FakeRpcServer,
        maxAccounts: Int = SolanaRpc.MAX_MULTIPLE_ACCOUNTS,
    ) = Spec(name, RpcProviderKind.FREE, server.url, maxAccounts)

    private fun paid(
        name: String,
        server: FakeRpcServer,
        maxAccounts: Int = SolanaRpc.MAX_MULTIPLE_ACCOUNTS,
    ) = Spec(name, RpcProviderKind.PAID, server.url, maxAccounts)

    private fun pool(
        vararg specs: Spec,
        probe: Duration = shortProbe,
        timeout: Duration = Duration.ofMillis(500),
    ): RpcProviderPool {
        val pool =
            RpcProviderPool(
                specs.map { PoolProvider(it.name, it.kind, SolanaRpcClient(it.name, it.url, timeout), it.maxAccounts) },
                probe,
            )
        pool.start()
        toClose += pool
        return pool
    }

    private fun FakeRpcServer.total(): Long = requestCounts().values.sum()

    private fun FakeRpcServer.totalExceptGetSlot(): Long = requestCounts().filterKeys { it != "getSlot" }.values.sum()

    private fun waitUntil(
        message: String,
        limit: Duration = Duration.ofSeconds(10),
        condition: () -> Boolean,
    ) {
        val end = System.nanoTime() + limit.toNanos()
        while (System.nanoTime() < end) {
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Not true within $limit: $message")
    }

    /** Runs calls until at least [rounds] rounds are done and [time] has passed. Returns the rounds done. */
    private fun callFor(
        time: Duration,
        rounds: Int,
        round: () -> Unit,
    ): Int {
        val end = System.nanoTime() + time.toNanos()
        var done = 0
        while (done < rounds || System.nanoTime() < end) {
            round()
            done++
        }
        return done
    }

    private class CountingConsumer : ScanConsumer {
        val seen = Collections.synchronizedList(mutableListOf<String>())

        override fun onAccount(
            address: String,
            account: Account,
        ) {
            seen += address
        }

        override fun onRestart() {
            seen.clear()
        }
    }

    private fun SolanaRpc.scan(): List<String> {
        val consumer = CountingConsumer()
        getProgramAccounts(program, listOf(AccountFilter.DataSize(16)), null, consumer)
        return consumer.seen.toList()
    }

    private fun SolanaRpc.assertScanComplete() = assertEquals(addresses.toSet(), scan().toSet(), "the scan gives every account")

    private fun SolanaRpc.assertMultiple(count: Int) {
        val result = getMultipleAccounts(addresses.take(count))
        assertEquals(count, result.accounts.size)
        assertTrue(result.accounts.all { it != null }, "every asked account is there")
    }

    private fun SolanaRpc.mixedRound() {
        getSlot()
        getEpochInfo()
        getAccountInfo(addresses[0])
        assertMultiple(5)
        assertScanComplete()
    }

    // ---------- SOLANADEXA-10 AC 2 ----------

    @Test
    fun `Q-033-1 SOLANADEXA-10 AC 2 - all free providers up and allowing every call - paid gets zero requests over many calls and probe intervals`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))

        val rounds = callFor(Duration.ofMillis(800), rounds = 40) { pool.mixedRound() }

        assertTrue(rounds >= 40)
        assertEquals(0L, p.total(), "paid provider requests")
        assertTrue(f1.total() > 0 && f2.total() > 0, "both free providers are used: f1=${f1.total()} f2=${f2.total()}")
        assertEquals(rounds * 5L, f1.total() + f2.total(), "one request per call, no probes of up providers")
    }

    @Test
    fun `Q-033-2 rule 3 - the first try goes round robin over the up free providers, the turn moves once per call`() {
        val f1 = server()
        val f2 = server()
        val f3 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), free("f3", f3), paid("p", p))

        repeat(30) { pool.getSlot() }
        repeat(30) { pool.getAccountInfo(addresses[it % accountCount]) }

        assertEquals(listOf(10L, 10L, 10L), listOf(f1, f2, f3).map { it.requestCount("getSlot") }, "getSlot spread")
        assertEquals(listOf(10L, 10L, 10L), listOf(f1, f2, f3).map { it.requestCount("getAccountInfo") }, "getAccountInfo spread")
        assertEquals(0L, p.total())
    }

    // ---------- SOLANADEXA-10 AC 3 ----------

    @Test
    fun `Q-033-3 SOLANADEXA-10 AC 3 - one free provider DOWN - calls still succeed through the other free provider`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.mode = FakeRpcMode.DOWN

        repeat(20) { pool.mixedRound() }

        assertEquals(0L, p.total(), "paid provider requests")
        assertFalse(pool.isUp("f1"), "f1 is down")
        assertTrue(f1.totalExceptGetSlot() <= 1, "f1 gets at most the first call before it is down: ${f1.requestCounts()}")
        assertTrue(f2.totalExceptGetSlot() >= 20 * 4 - 1, "f2 serves the calls: ${f2.requestCounts()}")
    }

    @Test
    fun `Q-033-4 SOLANADEXA-10 AC 3 - one free provider HANG - calls still succeed through the other free provider`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p), timeout = Duration.ofMillis(300))
        f1.mode = FakeRpcMode.HANG

        repeat(10) { pool.mixedRound() }

        assertEquals(0L, p.total(), "paid provider requests")
        assertFalse(pool.isUp("f1"), "f1 is down")
        assertTrue(f1.totalExceptGetSlot() <= 1, "f1 gets at most the first call before it is down: ${f1.requestCounts()}")
    }

    // ---------- SOLANADEXA-10 AC 4 ----------

    @Test
    fun `Q-033-5 SOLANADEXA-10 AC 4 - all free providers DOWN - calls succeed through the paid provider`() {
        val f1 = server()
        val f2 = server()
        val p = server(slot = 9_000)
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.mode = FakeRpcMode.DOWN
        f2.mode = FakeRpcMode.DOWN

        repeat(10) {
            assertEquals(9_000L, pool.getSlot(), "the slot of the paid provider")
            pool.mixedRound()
        }

        assertTrue(p.totalExceptGetSlot() >= 40, "paid serves the calls: ${p.requestCounts()}")
        assertTrue(f1.totalExceptGetSlot() + f2.totalExceptGetSlot() <= 2, "free providers get at most one call each before down")
    }

    // ---------- SOLANADEXA-10 AC 5 ----------

    @Test
    fun `Q-033-6 SOLANADEXA-10 AC 5 - a failed free provider set back to UP is used again with no restart, and paid gets no new requests`() {
        val f1 = server(slot = 6_000)
        val f2 = server(slot = 6_000)
        val p = server(slot = 9_000)
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.mode = FakeRpcMode.DOWN
        f2.mode = FakeRpcMode.DOWN
        repeat(5) { assertEquals(9_000L, pool.getSlot()) }

        f1.mode = FakeRpcMode.UP
        waitUntil("f1 answers calls again") { pool.getSlot() == 6_000L }
        val paidBefore = p.total()
        val f1Before = f1.totalExceptGetSlot()

        callFor(Duration.ofMillis(500), rounds = 20) {
            assertEquals(6_000L, pool.getSlot())
            pool.mixedRound()
        }

        assertEquals(paidBefore, p.total(), "paid gets no new requests after f1 is back")
        assertTrue(f1.totalExceptGetSlot() - f1Before >= 80, "f1 serves the calls again")

        f2.mode = FakeRpcMode.UP
        waitUntil("f2 is used again") {
            pool.getAccountInfo(addresses[0])
            f2.requestCount("getAccountInfo") > 0
        }
        assertEquals(paidBefore, p.total(), "paid still gets no new requests")
    }

    @Test
    fun `Q-033-7 SOLANADEXA-10 AC 5 - one of two free providers fails and comes back - it gets its turn again, paid gets nothing`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.mode = FakeRpcMode.DOWN
        repeat(4) { pool.getAccountInfo(addresses[0]) }
        assertFalse(pool.isUp("f1"))

        f1.mode = FakeRpcMode.UP
        val before = f1.requestCount("getAccountInfo")
        waitUntil("f1 gets getAccountInfo calls again") {
            pool.getAccountInfo(addresses[0])
            f1.requestCount("getAccountInfo") > before
        }
        repeat(20) { pool.getAccountInfo(addresses[1]) }

        assertTrue(f1.requestCount("getAccountInfo") - before >= 10, "f1 has its turn again: ${f1.requestCounts()}")
        assertEquals(0L, p.total())
    }

    // ---------- SOLANADEXA-10 AC 6 ----------

    @Test
    fun `Q-033-8 SOLANADEXA-10 AC 6 - all providers DOWN - calls fail with NoProviderAvailable, the pool keeps running, one free provider UP again - calls succeed`() {
        val f1 = server(slot = 6_000)
        val f2 = server(slot = 6_000)
        val p = server(slot = 9_000)
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        listOf(f1, f2, p).forEach { it.mode = FakeRpcMode.DOWN }

        assertFailsWith<NoProviderAvailableException> { pool.getSlot() }
        assertFailsWith<NoProviderAvailableException> { pool.getEpochInfo() }
        assertFailsWith<NoProviderAvailableException> { pool.getAccountInfo(addresses[0]) }
        assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(addresses.take(3)) }
        assertFailsWith<NoProviderAvailableException> { pool.scan() }
        assertFailsWith<NoProviderAvailableException> { pool.getSlot() }

        val probesBefore = listOf(f1, f2, p).map { it.requestCount("getSlot") }
        waitUntil("every down provider is probed again") {
            listOf(f1, f2, p).map { it.requestCount("getSlot") }.zip(probesBefore).all { (now, then) -> now >= then + 2 }
        }

        f2.mode = FakeRpcMode.UP
        waitUntil("calls succeed again") { runCatching { pool.getSlot() }.getOrNull() == 6_000L }
        repeat(5) { pool.mixedRound() }
    }

    @Test
    fun `Q-033-9 SOLANADEXA-10 AC 6 - all providers DOWN, then only the paid provider UP again - calls succeed through it`() {
        val f1 = server()
        val f2 = server()
        val p = server(slot = 9_000)
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        listOf(f1, f2, p).forEach { it.mode = FakeRpcMode.DOWN }
        assertFailsWith<NoProviderAvailableException> { pool.getSlot() }

        p.mode = FakeRpcMode.UP
        waitUntil("calls succeed again through paid") { runCatching { pool.getSlot() }.getOrNull() == 9_000L }
        repeat(5) { pool.mixedRound() }
    }

    // ---------- SOLANADEXA-10 AC 7 ----------

    @Test
    fun `Q-033-10 SOLANADEXA-10 AC 7 - F1 refuses getProgramAccounts, F2 allows it - all scans succeed through F2, paid zero, F1 up and still gets other calls`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.setRefusals(setOf("getProgramAccounts"))

        repeat(30) { pool.assertScanComplete() }

        assertEquals(30L, f2.requestCount("getProgramAccounts"), "F2 serves every scan")
        assertTrue(f1.requestCount("getProgramAccounts") in 1..30, "F1 is tried for some scans")
        assertEquals(0L, p.total(), "paid provider requests")
        assertTrue(pool.isUp("f1"), "F1 is still up")

        repeat(10) { pool.getSlot() }
        repeat(10) { pool.assertMultiple(5) }
        assertEquals(5L, f1.requestCount("getSlot"), "F1 gets its turn of getSlot")
        assertEquals(5L, f1.requestCount("getMultipleAccounts"), "F1 gets its turn of getMultipleAccounts")
        assertEquals(0L, p.total())
    }

    @Test
    fun `Q-033-11 SOLANADEXA-10 AC 7 - F1 refuses getMultipleAccounts above 10 accounts - those calls succeed through F2, paid zero, F1 still gets other calls`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.setRefusals(emptySet(), maxMultipleAccounts = 10)

        repeat(20) { pool.assertMultiple(11) }
        val f1Big = f1.requestCount("getMultipleAccounts")

        assertEquals(20L, f2.requestCount("getMultipleAccounts"), "F2 serves every 11-account call")
        assertTrue(f1Big in 1..20)
        assertEquals(0L, p.total(), "paid provider requests")
        assertTrue(pool.isUp("f1"), "F1 is still up")

        repeat(10) { pool.getSlot() }
        repeat(10) { pool.assertMultiple(10) }
        assertEquals(5L, f1.requestCount("getSlot"), "F1 gets its turn of getSlot")
        assertEquals(f1Big + 5, f1.requestCount("getMultipleAccounts"), "F1 serves its turn of 10-account calls")
        assertEquals(0L, p.total())
    }

    // ---------- SOLANADEXA-10 AC 8 ----------

    @Test
    fun `Q-033-12 SOLANADEXA-10 AC 8 - both free refuse getProgramAccounts - scans go to paid, other calls at the same time go only to free, no free provider down`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.setRefusals(setOf("getProgramAccounts"))
        f2.setRefusals(setOf("getProgramAccounts"))

        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        repeat(8) { thread ->
            executor.submit {
                start.await()
                repeat(15) {
                    try {
                        if (thread % 2 == 0) {
                            pool.assertScanComplete()
                        } else {
                            pool.getSlot()
                            pool.assertMultiple(5)
                        }
                    } catch (error: Throwable) {
                        errors += error
                    }
                }
            }
        }
        start.countDown()
        executor.shutdown()
        assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS))

        assertEquals(emptyList(), errors.map { it.toString() })
        assertEquals(60L, p.requestCount("getProgramAccounts"), "paid serves every scan")
        assertEquals(0L, p.requestCount("getSlot"), "paid getSlot")
        assertEquals(0L, p.requestCount("getMultipleAccounts"), "paid getMultipleAccounts")
        assertEquals(60L, f1.requestCount("getProgramAccounts"), "every scan tried on F1 once")
        assertEquals(60L, f2.requestCount("getProgramAccounts"), "every scan tried on F2 once")
        assertEquals(60L, f1.requestCount("getSlot") + f2.requestCount("getSlot"))
        assertTrue(pool.isUp("f1") && pool.isUp("f2"), "no free provider is down")
    }

    // ---------- Technical criteria ----------

    @Test
    fun `Q-033-13 technical - all providers refuse a call - NoProviderAvailable holds each refusal, all stay up, other calls still succeed`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        listOf(f1, f2, p).forEach { it.setRefusals(setOf("getProgramAccounts")) }

        val error = assertFailsWith<NoProviderAvailableException> { pool.scan() }

        assertEquals(setOf("f1", "f2", "p"), error.errors.map { it.providerName }.toSet(), "one error per provider")
        assertEquals(3, error.errors.size)
        error.errors.forEach {
            assertEquals(RpcErrorKind.RPC_ERROR, it.kind)
            assertEquals(-32602, it.rpcCode)
        }
        listOf(f1, f2, p).forEach { assertEquals(1L, it.requestCount("getProgramAccounts"), "each provider tried once") }
        assertTrue(pool.isUp("f1") && pool.isUp("f2") && pool.isUp("p"), "all providers stay up")

        repeat(6) { pool.getSlot() }
        assertEquals(0L, p.requestCount("getSlot"), "other calls still go to free providers")
        assertEquals(6L, f1.requestCount("getSlot") + f2.requestCount("getSlot"))
    }

    /** A provider that answers every call with HTTP 200 and a JSON-RPC error with [code]. */
    private class ErrorProvider(
        code: Int,
    ) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val calls = AtomicInteger()
        val url: URI get() = URI.create("http://127.0.0.1:${server.address.port}/")

        init {
            server.createContext("/") { exchange ->
                calls.incrementAndGet()
                val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
                val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1) ?: "1"
                val bytes = """{"jsonrpc":"2.0","id":$id,"error":{"code":$code,"message":"qa error $code"}}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private fun assertCodeMarksDown(code: Int) {
        val bad = ErrorProvider(code).also { toClose += it }
        val f2 = server()
        val p = server()
        val pool =
            pool(
                Spec("bad", RpcProviderKind.FREE, bad.url),
                free("f2", f2),
                paid("p", p),
                probe = noProbeInTest,
            )

        repeat(2) { pool.getAccountInfo(addresses[0]) }
        assertEquals(1, bad.calls.get(), "the provider got one call")
        assertFalse(pool.isUp("bad"), "code $code marks the provider down")

        repeat(10) { pool.getAccountInfo(addresses[0]) }
        assertEquals(1, bad.calls.get(), "a down provider gets no further calls")
        assertEquals(12L, f2.requestCount("getAccountInfo"))
        assertEquals(0L, p.total())
    }

    @Test
    fun `Q-033-14 technical - a JSON-RPC error -32005 in HTTP 200 marks the provider down`() = assertCodeMarksDown(-32005)

    @Test
    fun `Q-033-15 technical - a JSON-RPC error 429 in an HTTP 200 answer marks the provider down`() = assertCodeMarksDown(429)

    @Test
    fun `Q-033-16 technical - a JSON-RPC error -32603 marks the provider down (ADR-009)`() = assertCodeMarksDown(-32603)

    @Test
    fun `Q-033-17 technical - fake server mode RPC_ERROR (-32005) marks the provider down`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.mode = FakeRpcMode.RPC_ERROR

        repeat(10) { pool.getAccountInfo(addresses[0]) }

        assertFalse(pool.isUp("f1"))
        assertEquals(1L, f1.requestCount("getAccountInfo"))
        assertEquals(0L, p.total())
    }

    @Test
    fun `Q-033-18 technical - each provider is tried at most once per call, also when all fail`() {
        val servers = List(4) { server() }
        val pool =
            pool(
                free("f1", servers[0]),
                free("f2", servers[1]),
                free("f3", servers[2]),
                paid("p", servers[3]),
                probe = noProbeInTest,
            )
        servers.forEach { it.mode = FakeRpcMode.DOWN }

        val error = assertFailsWith<NoProviderAvailableException> { pool.getAccountInfo(addresses[0]) }

        assertEquals(listOf(1L, 1L, 1L, 1L), servers.map { it.total() }, "one request per provider")
        assertEquals(setOf("f1", "f2", "f3", "p"), error.errors.map { it.providerName }.toSet())
        assertEquals(4, error.errors.size)

        assertFailsWith<NoProviderAvailableException> { pool.getAccountInfo(addresses[0]) }
        assertEquals(listOf(1L, 1L, 1L, 1L), servers.map { it.total() }, "no up provider is left: nothing is sent")
    }

    @Test
    fun `Q-033-19 4_2 example 4 - F1 DOWN, F2 refuses - F1 marked down, F2 refused and up, then P answers, each once`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p), probe = noProbeInTest)
        f1.mode = FakeRpcMode.DOWN
        f2.setRefusals(setOf("getProgramAccounts"))

        repeat(2) { pool.assertScanComplete() }

        assertEquals(1L, f1.requestCount("getProgramAccounts"), "F1 tried once, then down")
        assertEquals(2L, f2.requestCount("getProgramAccounts"), "F2 tried once per scan")
        assertEquals(2L, p.requestCount("getProgramAccounts"), "P tried once per scan")
        assertFalse(pool.isUp("f1"))
        assertTrue(pool.isUp("f2"))
        assertTrue(pool.isUp("p"))
    }

    @Test
    fun `Q-033-20 technical - 16 threads while a provider goes down and another refuses calls - every call right, state right`() {
        val f1 = server()
        val f2 = server()
        val f3 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), free("f3", f3), paid("p", p))
        f1.setRefusals(setOf("getProgramAccounts"))

        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val done = AtomicInteger()
        val halfway = CountDownLatch(16 * 20)
        val executor = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        repeat(16) { thread ->
            executor.submit {
                start.await()
                repeat(40) { step ->
                    try {
                        when ((thread + step) % 4) {
                            0 -> assertEquals(5_000L, pool.getSlot())
                            1 -> pool.assertMultiple(7)
                            2 -> pool.assertScanComplete()
                            else -> assertEquals(5_000L, pool.getEpochInfo().absoluteSlot)
                        }
                        done.incrementAndGet()
                    } catch (error: Throwable) {
                        errors += error
                    }
                    halfway.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(halfway.await(60, TimeUnit.SECONDS))
        f3.mode = FakeRpcMode.DOWN
        executor.shutdown()
        assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS))

        assertEquals(emptyList(), errors.map { it.toString() })
        assertEquals(16 * 40, done.get())
        assertEquals(0L, p.total(), "paid provider requests")
        assertTrue(pool.isUp("f1"), "the refusing provider is up")
        assertTrue(pool.isUp("f2"))
        waitUntil("f3 is down") {
            pool.getSlot()
            !pool.isUp("f3")
        }
        assertTrue(pool.isUp("f1") && pool.isUp("f2"))
    }

    @Test
    fun `Q-033-21 rule 7 - only down providers are probed, with getSlot, and a never used paid provider gets no requests`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1), free("f2", f2), paid("p", p))
        f1.mode = FakeRpcMode.DOWN
        repeat(2) { pool.getAccountInfo(addresses[0]) }
        assertFalse(pool.isUp("f1"))
        val f2Before = f2.total()
        val f1Other = f1.totalExceptGetSlot()

        val probesBefore = f1.requestCount("getSlot")
        waitUntil("f1 gets 5 probes") { f1.requestCount("getSlot") >= probesBefore + 5 }

        assertEquals(f1Other, f1.totalExceptGetSlot(), "probes use getSlot only")
        assertEquals(f2Before, f2.total(), "the up free provider is not probed")
        assertEquals(0L, p.total(), "the up paid provider is not probed")
    }

    @Test
    fun `Q-033-22 rule 3 - getMultipleAccounts above a provider's max-accounts never goes to it`() {
        val f1 = server()
        val f2 = server()
        val p = server()
        val pool = pool(free("f1", f1, maxAccounts = 5), free("f2", f2), paid("p", p, maxAccounts = 5))

        repeat(10) { pool.assertMultiple(6) }
        assertEquals(0L, f1.requestCount("getMultipleAccounts"), "f1 gets no call above its max-accounts")
        assertEquals(10L, f2.requestCount("getMultipleAccounts"))
        assertTrue(pool.isUp("f1"), "a skip does not mark down")

        repeat(10) { pool.assertMultiple(5) }
        assertEquals(5L, f1.requestCount("getMultipleAccounts"), "f1 gets its turn at max-accounts")
        assertEquals(0L, p.total())

        f2.mode = FakeRpcMode.DOWN
        assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(addresses.take(6)) }
        assertEquals(0L, p.total(), "paid with max-accounts 5 gets no 6-account call")
        assertEquals(5L, f1.requestCount("getMultipleAccounts"))
    }
}
