package dexagg.solana.rpc

import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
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

/**
 * SOLANADEXA-33: the provider pool (architecture.md 4.2) with fake RPC servers as two free providers F1, F2 and one
 * paid provider P. Probe interval 100 ms; waits are for a condition, with a time limit.
 */
class RpcProviderPoolIntegrationTest {
    private val closeables = mutableListOf<AutoCloseable>()
    private val observer = RecordingObserver()

    private val f1 = server()
    private val f2 = server()
    private val paid = server()

    @AfterTest
    fun tearDown() = closeables.reversed().forEach { it.close() }

    private fun server(): FakeRpcServer = FakeRpcServer.start(SNAPSHOT).also { closeables += it }

    private fun pool(
        requestTimeout: Duration = Duration.ofSeconds(2),
        f1MaxAccounts: Int = 100,
        maxAccountsByName: Map<String, Int> = emptyMap(),
        providers: List<Triple<String, RpcProviderKind, FakeRpcServer>> =
            listOf(
                Triple("F1", RpcProviderKind.FREE, f1),
                Triple("F2", RpcProviderKind.FREE, f2),
                Triple("P", RpcProviderKind.PAID, paid),
            ),
    ): RpcProviderPool {
        val poolProviders =
            providers.map { (name, kind, server) ->
                PoolProvider(
                    name = name,
                    kind = kind,
                    rpc = SolanaRpcClient(name, server.url, requestTimeout, observer),
                    maxAccounts = maxAccountsByName[name] ?: if (name == "F1") f1MaxAccounts else 100,
                )
            }
        return RpcProviderPool(poolProviders, PROBE_INTERVAL).also {
            closeables += it
            it.start()
        }
    }

    private fun FakeRpcServer.total(): Long = requestCounts().values.sum()

    private fun scan(rpc: SolanaRpc): RecordingConsumer {
        val consumer = RecordingConsumer()
        rpc.getProgramAccounts(PROGRAM, listOf(AccountFilter.DataSize(8)), null, consumer)
        return consumer
    }

    /** One call of each kind the pool has. */
    private fun mixedCalls(rpc: SolanaRpc) {
        assertEquals(SLOT, rpc.getSlot())
        assertEquals(SLOT, rpc.getEpochInfo().absoluteSlot)
        assertEquals(SLOT, rpc.getAccountInfo(ACCOUNT_A).contextSlot)
        assertEquals(2, rpc.getMultipleAccounts(listOf(ACCOUNT_A, ACCOUNT_B)).accounts.size)
        assertEquals(2, scan(rpc).accounts.size)
    }

    @Test
    fun `round robin - the turn moves on once per call over the up free providers`() {
        val pool = pool()
        repeat(10) { pool.getSlot() }
        assertEquals(5, f1.requestCount("getSlot"))
        assertEquals(5, f2.requestCount("getSlot"))
        assertEquals(0, paid.total())
    }

    @Test
    fun `SOLANADEXA-10 AC 2 - all free providers up - the paid provider gets zero requests over many probe intervals`() {
        val pool = pool()
        val started = System.nanoTime()
        var calls = 0
        // Keep calling for at least five probe intervals: many calls, and many chances for a wrong probe.
        while (System.nanoTime() - started < PROBE_INTERVAL.multipliedBy(5).toNanos() || calls < 20) {
            mixedCalls(pool)
            calls++
        }
        assertEquals(0, paid.total(), "the paid provider must get no request")
        assertTrue(f1.total() > 0 && f2.total() > 0)
        assertTrue(pool.isUp("F1") && pool.isUp("F2") && pool.isUp("P"))
    }

    @Test
    fun `SOLANADEXA-10 AC 3 - one free provider DOWN - calls succeed through the other free provider`() {
        val pool = pool()
        f1.mode = FakeRpcMode.DOWN
        repeat(10) { mixedCalls(pool) }
        assertFalse(pool.isUp("F1"))
        assertEquals(0, paid.total())
        assertEquals(10, f2.requestCount("getSlot"))
    }

    @Test
    fun `SOLANADEXA-10 AC 3 - one free provider HANG - calls succeed through the other free provider`() {
        val pool = pool(requestTimeout = Duration.ofMillis(300))
        f1.mode = FakeRpcMode.HANG
        repeat(5) { mixedCalls(pool) }
        assertFalse(pool.isUp("F1"))
        assertEquals(0, paid.total())
        assertEquals(5, f2.requestCount("getSlot"))
    }

    @Test
    fun `SOLANADEXA-10 AC 4 - all free providers DOWN - calls succeed through the paid provider`() {
        val pool = pool()
        f1.mode = FakeRpcMode.DOWN
        f2.mode = FakeRpcMode.DOWN
        repeat(5) { mixedCalls(pool) }
        assertFalse(pool.isUp("F1"))
        assertFalse(pool.isUp("F2"))
        assertEquals(5, paid.requestCount("getSlot"))
    }

    @Test
    fun `SOLANADEXA-10 AC 5 - a failed free provider is used again with no restart, and the paid provider gets no new requests`() {
        val pool = pool()
        f1.mode = FakeRpcMode.DOWN
        f2.mode = FakeRpcMode.DOWN
        mixedCalls(pool)
        assertTrue(paid.total() > 0)

        f1.mode = FakeRpcMode.UP
        waitUntil("F1 is up again") { pool.isUp("F1") }
        paid.resetRequestCounts()
        f1.resetRequestCounts()
        repeat(10) { mixedCalls(pool) }
        assertEquals(0, paid.total(), "the paid provider must get no new request")
        assertEquals(10, f1.requestCount("getSlot"))
    }

    @Test
    fun `SOLANADEXA-10 AC 6 - all providers DOWN - NoProviderAvailable, then one provider UP - calls succeed with no restart`() {
        val pool = pool()
        listOf(f1, f2, paid).forEach { it.mode = FakeRpcMode.DOWN }

        val first = assertFailsWith<NoProviderAvailableException> { pool.getSlot() }
        assertEquals(listOf("F1", "F2", "P"), first.errors.map { it.providerName }.sorted())
        assertTrue(first.errors.all { it.kind == RpcErrorKind.HTTP_STATUS })
        // The pool keeps running: further calls fail the same way, and nothing else breaks.
        assertFailsWith<NoProviderAvailableException> { pool.getAccountInfo(ACCOUNT_A) }
        assertFailsWith<NoProviderAvailableException> { scan(pool) }

        f2.mode = FakeRpcMode.UP
        waitUntil("F2 is up again") { pool.isUp("F2") }
        repeat(3) { mixedCalls(pool) }
    }

    @Test
    fun `SOLANADEXA-10 AC 7 - F1 refuses getProgramAccounts - calls go to F2, paid gets nothing, F1 stays up and gets other calls`() {
        val pool = pool()
        f1.setRefusals(setOf("getProgramAccounts"))
        repeat(20) {
            val consumer = scan(pool)
            assertEquals(2, consumer.accounts.size)
        }
        // Separate loops: with the turn moving once per call, each kind of call reaches both free providers.
        repeat(10) { pool.getSlot() }
        repeat(10) { pool.getMultipleAccounts(listOf(ACCOUNT_A)) }
        assertEquals(20, f2.requestCount("getProgramAccounts"))
        assertEquals(0, paid.total())
        assertTrue(pool.isUp("F1"))
        assertTrue(f1.requestCount("getSlot") > 0)
        assertTrue(f1.requestCount("getMultipleAccounts") > 0)
    }

    @Test
    fun `SOLANADEXA-10 AC 7 - F1 refuses getMultipleAccounts above 10 accounts - calls go to F2, F1 stays up`() {
        val pool = pool()
        f1.setRefusals(emptySet(), maxMultipleAccounts = 10)
        val eleven = (1..11).map { address(it) }
        repeat(20) { assertEquals(11, pool.getMultipleAccounts(eleven).accounts.size) }
        // Separate loops: with the turn moving once per call, each kind of call reaches both free providers.
        repeat(10) { pool.getSlot() }
        repeat(10) { pool.getMultipleAccounts(listOf(ACCOUNT_A)) }
        assertEquals(0, paid.total())
        assertTrue(pool.isUp("F1"))
        assertTrue(f1.requestCount("getSlot") > 0)
        assertTrue(f1.requestCount("getMultipleAccounts") > 0)
    }

    @Test
    fun `SOLANADEXA-10 AC 8 - both free providers refuse getProgramAccounts - only those calls go to the paid provider`() {
        val pool = pool()
        f1.setRefusals(setOf("getProgramAccounts"))
        f2.setRefusals(setOf("getProgramAccounts"))
        repeat(10) {
            assertEquals(2, scan(pool).accounts.size)
            pool.getSlot()
            pool.getMultipleAccounts(listOf(ACCOUNT_A, ACCOUNT_B))
        }
        assertEquals(mapOf("getProgramAccounts" to 10L), paid.requestCounts().filterValues { it > 0 })
        assertEquals(10, f1.requestCount("getProgramAccounts"))
        assertEquals(10, f2.requestCount("getProgramAccounts"))
        assertTrue(pool.isUp("F1") && pool.isUp("F2") && pool.isUp("P"))
        assertEquals(10, f1.requestCount("getSlot") + f2.requestCount("getSlot"))
        assertEquals(10, f1.requestCount("getMultipleAccounts") + f2.requestCount("getMultipleAccounts"))
    }

    @Test
    fun `all providers refuse a call - NoProviderAvailable holds each refusal, all stay up, other calls succeed`() {
        val pool = pool()
        listOf(f1, f2, paid).forEach { it.setRefusals(setOf("getProgramAccounts")) }
        val error = assertFailsWith<NoProviderAvailableException> { scan(pool) }
        assertEquals("getProgramAccounts", error.method)
        assertEquals(setOf("F1", "F2", "P"), error.errors.map { it.providerName }.toSet())
        assertTrue(error.errors.all { it.kind == RpcErrorKind.RPC_ERROR && it.rpcCode == -32602 })
        assertTrue(pool.isUp("F1") && pool.isUp("F2") && pool.isUp("P"))
        repeat(4) { pool.getSlot() }
        assertEquals(0, paid.requestCount("getSlot"))
    }

    @Test
    fun `a JSON-RPC error -32005 marks the provider down`() {
        val pool = pool()
        f1.mode = FakeRpcMode.RPC_ERROR
        repeat(4) { pool.getSlot() }
        assertFalse(pool.isUp("F1"))
        assertEquals(0, paid.total())
    }

    @Test
    fun `a JSON-RPC error 429 in an HTTP 200 answer marks the provider down`() {
        val tooMany =
            FixedAnswerServer(200, """{"jsonrpc":"2.0","id":1,"error":{"code":429,"message":"Too many requests"}}""")
                .also { closeables += it }
        val pool =
            RpcProviderPool(
                listOf(
                    PoolProvider("F1", RpcProviderKind.FREE, SolanaRpcClient("F1", tooMany.url, Duration.ofSeconds(2))),
                    PoolProvider("F2", RpcProviderKind.FREE, SolanaRpcClient("F2", f2.url, Duration.ofSeconds(2))),
                ),
                PROBE_INTERVAL,
            ).also { closeables += it }
        repeat(4) { assertEquals(SLOT, pool.getSlot()) }
        assertFalse(pool.isUp("F1"))
        assertEquals(1, tooMany.requestBodies.size)
    }

    @Test
    fun `each provider is tried at most once per call`() {
        val pool = pool()
        listOf(f1, f2, paid).forEach { it.mode = FakeRpcMode.DOWN }
        assertFailsWith<NoProviderAvailableException> { pool.getSlot() }
        listOf(f1, f2, paid).forEach { assertEquals(1, it.requestCount("getSlot")) }

        listOf(f1, f2, paid).forEach {
            it.mode = FakeRpcMode.UP
            it.setRefusals(setOf("getProgramAccounts"))
        }
        waitUntil("all providers are up again") { pool.providerNames.all { pool.isUp(it) } }
        assertFailsWith<NoProviderAvailableException> { scan(pool) }
        listOf(f1, f2, paid).forEach { assertEquals(1, it.requestCount("getProgramAccounts")) }
    }

    @Test
    fun `example 4 of 4_2 - F1 DOWN, F2 refuses - F1 marked down, F2 refused, then P`() {
        val pool = pool()
        f1.mode = FakeRpcMode.DOWN
        f2.setRefusals(setOf("getProgramAccounts"))
        val consumer = scan(pool)
        assertEquals(2, consumer.accounts.size)
        assertEquals(listOf("F1", "F2", "P"), observer.events.map { it.providerName })
        assertFalse(pool.isUp("F1"))
        assertTrue(pool.isUp("F2"))
    }

    @Test
    fun `a scan sent to another provider calls onRestart before it, and keeps only the last provider's accounts`() {
        val pool = pool()
        f1.setRefusals(setOf("getProgramAccounts"))
        f2.setRefusals(setOf("getProgramAccounts"))
        val consumer = scan(pool)
        assertEquals(2, consumer.restarts)
        assertEquals(2, consumer.accounts.size)

        f1.clearRefusals()
        f2.clearRefusals()
        assertEquals(0, scan(pool).restarts)
    }

    @Test
    fun `a getMultipleAccounts call above a provider's max-accounts skips it with no request and no event`() {
        val pool = pool(f1MaxAccounts = 10)
        val eleven = (1..11).map { address(it) }
        repeat(6) { pool.getMultipleAccounts(eleven) }
        assertEquals(0, f1.requestCount("getMultipleAccounts"))
        assertTrue(observer.events.none { it.providerName == "F1" })
        assertEquals(6, f2.requestCount("getMultipleAccounts"))
        assertEquals(0, paid.total())
        assertTrue(pool.isUp("F1"))
        // Calls within the limit still go to F1.
        repeat(4) { pool.getMultipleAccounts(eleven.take(10)) }
        assertEquals(2, f1.requestCount("getMultipleAccounts"))
    }

    @Test
    fun `SOLANADEXA-10 AC 2 and AC 7 - F1 10, F2 100, paid - 100 addresses go only to F2, F1 still gets 10 and other methods`() {
        val pool = pool(f1MaxAccounts = 10)
        val hundred = (1..100).map { address(it) }
        repeat(6) { pool.getMultipleAccounts(hundred) }
        assertEquals(0, f1.requestCount("getMultipleAccounts"))
        assertEquals(6, f2.requestCount("getMultipleAccounts"))
        assertEquals(0, paid.total())
        repeat(4) { pool.getMultipleAccounts(hundred.take(10)) }
        repeat(4) { pool.getSlot() }
        assertEquals(2, f1.requestCount("getMultipleAccounts"))
        assertTrue(f1.requestCount("getSlot") > 0)
        assertEquals(0, paid.total())
    }

    @Test
    fun `every provider skipped by max-accounts - NoProviderAvailable with no request, no error, all stay up`() {
        val pool = pool(maxAccountsByName = mapOf("F1" to 10, "F2" to 20, "P" to 30))
        val fifty = (1..50).map { address(it) }
        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(fifty) }
        assertTrue(failure.errors.isEmpty())
        assertEquals(0, f1.total() + f2.total() + paid.total())
        assertTrue(observer.events.isEmpty())
        assertTrue(pool.isUp("F1") && pool.isUp("F2") && pool.isUp("P"))
    }

    @Test
    fun `SOLANADEXA-111 - every provider skipped by max-accounts names each one, its limit, and the addresses`() {
        val pool = pool(maxAccountsByName = mapOf("F1" to 10, "F2" to 10, "P" to 10))
        val eleven = (1..11).map { address(it) }
        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(eleven) }

        assertTrue(failure.errors.isEmpty())
        assertEquals(listOf("F1", "F2", "P"), failure.skippedByMaxAccounts)
        val message = failure.message!!
        assertTrue("'F1' (limit 10)" in message, message)
        assertTrue("'F2' (limit 10)" in message, message)
        assertTrue("'P' (limit 10)" in message, message)
        assertTrue("11 addresses" in message, message)
        assertFalse("no provider was up" in message, message)
        assertFalse(message.contains(f1.url.toString()), message)
        assertEquals(0, f1.total() + f2.total() + paid.total())
        assertTrue(pool.isUp("F1") && pool.isUp("F2") && pool.isUp("P"))
    }

    @Test
    fun `SOLANADEXA-111 - tried and skipped providers are named with their true reasons`() {
        val pool = pool(maxAccountsByName = mapOf("F2" to 10))
        f1.mode = FakeRpcMode.DOWN
        paid.mode = FakeRpcMode.DOWN
        val eleven = (1..11).map { address(it) }

        val failure = assertFailsWith<NoProviderAvailableException> { pool.getMultipleAccounts(eleven) }

        assertEquals(listOf("F1", "P"), failure.errors.map { it.providerName })
        assertEquals(listOf("F2"), failure.skippedByMaxAccounts)
        val message = failure.message!!
        assertTrue("'F1' HTTP_STATUS" in message, message)
        assertTrue("'P' HTTP_STATUS" in message, message)
        assertTrue("'F2' (limit 10)" in message, message)
        assertTrue("11 addresses" in message, message)
        assertFalse("no provider was up" in message, message)
        assertFalse(message.contains(f2.url.toString()), message)
        assertEquals(0, f2.total(), "the skipped provider gets no request")
    }

    @Test
    fun `SOLANADEXA-111 - all providers down and none tried says no provider was up`() {
        val pool = pool()
        f1.mode = FakeRpcMode.DOWN
        f2.mode = FakeRpcMode.DOWN
        paid.mode = FakeRpcMode.DOWN
        // The first call tries every provider and marks each one down.
        assertFailsWith<NoProviderAvailableException> { pool.getSlot() }

        val failure = assertFailsWith<NoProviderAvailableException> { pool.getSlot() }

        assertTrue(failure.errors.isEmpty())
        assertTrue(failure.skippedByMaxAccounts.isEmpty())
        assertTrue("no provider was up" in failure.message!!, failure.message!!)
    }

    @Test
    fun `a skipped free provider does not stop the paid one from taking the call when the other free ones fail`() {
        val pool = pool(f1MaxAccounts = 10)
        f2.mode = FakeRpcMode.DOWN
        val eleven = (1..11).map { address(it) }
        assertEquals(11, pool.getMultipleAccounts(eleven).accounts.size)
        assertEquals(0, f1.total())
        assertEquals(1, paid.requestCount("getMultipleAccounts"))
    }

    @Test
    fun `only down providers are probed, with getSlot`() {
        val pool = pool()
        f1.mode = FakeRpcMode.DOWN
        pool.getSlot()
        pool.getSlot()
        assertFalse(pool.isUp("F1"))
        waitUntil("F1 got three probes") { f1.requestCount("getSlot") >= 4 }
        assertEquals(setOf("getSlot"), f1.requestCounts().filterValues { it > 0 }.keys)
        assertEquals(0, paid.total())
        assertEquals(
            0,
            f2
                .requestCounts()
                .filterKeys { it != "getSlot" }
                .values
                .sum(),
        )
    }

    @Test
    fun `after stop no probe is sent`() {
        val pool = pool()
        f1.mode = FakeRpcMode.DOWN
        pool.getSlot()
        waitUntil("F1 got a probe") { f1.requestCount("getSlot") >= 2 }
        pool.stop()
        val afterStop = f1.requestCount("getSlot")
        f1.mode = FakeRpcMode.UP
        // A call still works through F2; F1 stays down with no probe.
        repeat(3) { pool.getSlot() }
        assertFalse(pool.isUp("F1"))
        assertTrue(f1.requestCount("getSlot") <= afterStop + 1)
    }

    @Test
    fun `16 threads at once while a provider goes down and another refuses calls give no wrong state`() {
        val pool = pool()
        f1.setRefusals(setOf("getProgramAccounts"))
        val threads = 16
        val callsPerThread = 30
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val done = AtomicInteger()
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        repeat(threads) {
            executor.submit {
                ready.countDown()
                go.await()
                repeat(callsPerThread) {
                    try {
                        mixedCalls(pool)
                    } catch (e: Throwable) {
                        failures += e
                    }
                    done.incrementAndGet()
                }
            }
        }
        ready.await()
        go.countDown()
        waitUntil("a quarter of the calls are done") { done.get() >= threads * callsPerThread / 4 }
        f2.mode = FakeRpcMode.DOWN
        executor.shutdown()
        assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS))

        assertEquals(emptyList(), failures.map { it.toString() })
        assertTrue(pool.isUp("F1"), "a refusing provider must stay up")
        assertFalse(pool.isUp("F2"))
        assertTrue(pool.isUp("P"))
        // While F2 is down and F1 refuses scans, only scans may reach the paid provider.
        assertEquals(setOf("getProgramAccounts"), paid.requestCounts().filterValues { it > 0 }.keys)

        f2.mode = FakeRpcMode.UP
        waitUntil("F2 is up again") { pool.isUp("F2") }
    }

    private companion object {
        val PROBE_INTERVAL: Duration = Duration.ofMillis(100)
        const val SLOT = 5_000L
        val PROGRAM = address(9)
        val ACCOUNT_A = address(1, 100)
        val ACCOUNT_B = address(1, 101)
        val SNAPSHOT =
            Snapshot(
                slot = SLOT,
                epoch = 7,
                accounts =
                    listOf(
                        FakeAccount(ACCOUNT_A, PROGRAM, 1_000, false, ByteArray(8) { 1 }),
                        FakeAccount(ACCOUNT_B, PROGRAM, 2_000, false, ByteArray(8) { 2 }),
                    ),
            )

        /** Waits up to 10 s for [condition], checking every 10 ms. */
        fun waitUntil(
            what: String,
            condition: () -> Boolean,
        ) {
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (!condition()) {
                if (System.nanoTime() > deadline) throw AssertionError("Waited 10 s, but not true: $what")
                Thread.sleep(10)
            }
        }
    }
}
