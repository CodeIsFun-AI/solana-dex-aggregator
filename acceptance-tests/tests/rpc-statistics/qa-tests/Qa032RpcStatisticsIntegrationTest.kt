package dexagg.solana.rpc.qa032

// QA acceptance tests for SOLANADEXA-32: the RPC provider statistics collector (architecture.md 4.3,
// SOLANADEXA-16). Written by QA from the task's criteria. They use only the public API of `solana-rpc`
// (RpcStatisticsCollector, RpcStatistics, RpcObserver, RpcCallEvent, SolanaRpcClient) and the fake RPC
// server, or a small JDK HTTP server for answers the fake cannot give. The spec
// `acceptance-tests/tests/rpc-statistics/solanadexa-32-rpc-statistics.spec.ts` copies this file into a
// clean clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import com.sun.net.httpserver.HttpServer
import dexagg.solana.rpc.ProviderStatistics
import dexagg.solana.rpc.RpcCallEvent
import dexagg.solana.rpc.RpcErrorKind
import dexagg.solana.rpc.RpcException
import dexagg.solana.rpc.RpcOutcome
import dexagg.solana.rpc.RpcProviderInfo
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.RpcStatistics
import dexagg.solana.rpc.RpcStatisticsCollector
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import java.math.BigDecimal
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Qa032RpcStatisticsIntegrationTest {
    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    // ---------- helpers ----------

    private val startTime = Instant.parse("2026-11-02T08:00:00Z")

    private fun fixedClock(at: Instant = startTime): Clock = Clock.fixed(at, ZoneOffset.UTC)

    /** A clock the test can move, to show that `startedAt` is taken once. */
    private class MovableClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?): Clock = this

        override fun instant(): Instant = now
    }

    private val free1 = RpcProviderInfo("qa-free-1", RpcProviderKind.FREE)
    private val free2 = RpcProviderInfo("qa-free-2", RpcProviderKind.FREE)
    private val paid = RpcProviderInfo("qa-paid", RpcProviderKind.PAID)
    private val three = listOf(free1, free2, paid)

    private fun collector(
        providers: List<RpcProviderInfo> = three,
        clock: Clock = fixedClock(),
    ) = RpcStatisticsCollector(providers, clock)

    private fun ok(
        provider: String,
        slot: Long,
        millis: Long = 10,
        method: String = "getSlot",
    ) = RpcCallEvent(provider, method, Duration.ofMillis(millis), RpcOutcome.Success(slot))

    private fun fail(
        provider: String,
        kind: RpcErrorKind = RpcErrorKind.TRANSPORT,
        millis: Long = 10,
        method: String = "getSlot",
        rpcCode: Int? = null,
        httpStatus: Int? = null,
    ) = RpcCallEvent(provider, method, Duration.ofMillis(millis), RpcOutcome.Failure(kind, rpcCode, httpStatus, null))

    private fun RpcStatistics.of(name: String): ProviderStatistics = snapshot().providers.single { it.name == name }

    private fun assertDelay(
        expected: String,
        actual: BigDecimal?,
        message: String = "",
    ) {
        assertNotNull(actual, "$message: data delay must be a number")
        assertEquals(expected, actual.toPlainString(), "$message: data delay with one decimal place")
    }

    private fun assertAllZero(
        stats: ProviderStatistics,
        message: String,
    ) {
        assertEquals(0L, stats.requests, "$message requests")
        assertEquals(0L, stats.errors, "$message errors")
        assertEquals(0L, stats.p80, "$message p80")
        assertEquals(0L, stats.p90, "$message p90")
        assertEquals(0L, stats.p95, "$message p95")
        assertEquals(0L, stats.p99, "$message p99")
    }

    private fun key(seed: Int): String {
        val bytes =
            ByteArray(32) { index ->
                when (index) {
                    0 -> 7
                    1 -> seed shr 8
                    2 -> seed
                    else -> index * 3 + 1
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

    private val program = key(90)
    private val account = FakeAccount(key(21), program, 3001, false, byteArrayOf(1, 2, 3))

    private fun fake(slot: Long): FakeRpcServer {
        val server = FakeRpcServer.start(Snapshot(slot = slot, epoch = 700, accounts = listOf(account)))
        toClose += server
        return server
    }

    private fun client(
        name: String,
        url: URI,
        statistics: RpcStatisticsCollector,
        timeout: Duration = Duration.ofSeconds(5),
    ): SolanaRpcClient {
        val client = SolanaRpcClient(name, url, timeout, statistics)
        toClose += client
        return client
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
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            server.start()
        }

        val url: URI get() = URI.create("http://127.0.0.1:${server.address.port}/")

        override fun close() = server.stop(0)
    }

    // ---------- AC 1: every provider with every number, in settings order ----------

    @Test
    fun `Q-032-1 SOLANADEXA-16 AC 1 - every set provider is in the snapshot in settings order, with name, kind, requests, errors, four percentiles, and data delay`() {
        val providers =
            listOf(
                RpcProviderInfo("zeta-paid", RpcProviderKind.PAID),
                RpcProviderInfo("alpha-free", RpcProviderKind.FREE),
                RpcProviderInfo("mid-free", RpcProviderKind.FREE),
            )
        val statistics = collector(providers)
        repeat(4) { statistics.onCall(ok("alpha-free", 500, millis = 20)) }
        statistics.onCall(fail("alpha-free", millis = 40))
        statistics.onCall(ok("mid-free", 498, millis = 30))
        val snapshot = statistics.snapshot()
        assertEquals(listOf("zeta-paid", "alpha-free", "mid-free"), snapshot.providers.map { it.name }, "settings order")
        assertEquals(listOf(RpcProviderKind.PAID, RpcProviderKind.FREE, RpcProviderKind.FREE), snapshot.providers.map { it.kind })
        val alpha = snapshot.providers[1]
        assertEquals(5L, alpha.requests)
        assertEquals(1L, alpha.errors)
        assertEquals(20L, alpha.p80)
        assertEquals(40L, alpha.p90)
        assertEquals(40L, alpha.p95)
        assertEquals(40L, alpha.p99)
        assertDelay("0.0", alpha.dataDelaySeconds, "alpha")
        val mid = snapshot.providers[2]
        assertEquals(1L, mid.requests)
        assertEquals(0L, mid.errors)
        assertEquals(30L, mid.p80)
        assertEquals(30L, mid.p99)
        assertDelay("0.8", mid.dataDelaySeconds, "mid")
    }

    @Test
    fun `Q-032-2 SOLANADEXA-16 AC 1 - a snapshot already taken does not change when more calls come`() {
        val statistics = collector()
        statistics.onCall(ok(free1.name, 100))
        val first = statistics.snapshot()
        repeat(10) { statistics.onCall(fail(free1.name, millis = 900)) }
        assertEquals(1L, first.providers.single { it.name == free1.name }.requests)
        assertEquals(0L, first.providers.single { it.name == free1.name }.errors)
        assertEquals(11L, statistics.of(free1.name).requests)
    }

    // ---------- percentiles ----------

    @Test
    fun `Q-032-3 percentiles - 100 known durations 1 to 100 ms in mixed order give p80 80, p90 90, p95 95, p99 99`() {
        val statistics = collector()
        val durations = (1L..100L).shuffled(kotlin.random.Random(32))
        durations.forEach { statistics.onCall(ok(free1.name, 10, millis = it)) }
        val stats = statistics.of(free1.name)
        assertEquals(100L, stats.requests)
        assertEquals(80L, stats.p80)
        assertEquals(90L, stats.p90)
        assertEquals(95L, stats.p95)
        assertEquals(99L, stats.p99)
    }

    @Test
    fun `Q-032-4 percentiles - 100 durations of 4 groups give the expected p80, p90, p95, p99`() {
        // 80 calls of 15 ms, 10 of 120 ms, 5 of 350 ms, 4 of 800 ms, 1 of 1900 ms.
        val statistics = collector()
        val durations = List(80) { 15L } + List(10) { 120L } + List(5) { 350L } + List(4) { 800L } + listOf(1900L)
        durations.shuffled(kotlin.random.Random(7)).forEach { statistics.onCall(ok(free2.name, 10, millis = it)) }
        val stats = statistics.of(free2.name)
        assertEquals(15L, stats.p80)
        assertEquals(120L, stats.p90)
        assertEquals(350L, stats.p95)
        assertEquals(800L, stats.p99)
    }

    @Test
    fun `Q-032-5 percentiles - failed calls count in the response times too`() {
        val statistics = collector()
        repeat(50) { statistics.onCall(ok(free1.name, 10, millis = 10)) }
        repeat(50) { statistics.onCall(fail(free1.name, RpcErrorKind.TIMEOUT, millis = 1000)) }
        val stats = statistics.of(free1.name)
        assertEquals(1000L, stats.p80)
        assertEquals(1000L, stats.p99)
    }

    @Test
    fun `Q-032-6 percentiles - a 60 s call is recorded as about 60000 ms, and a sub-millisecond call is still counted`() {
        val statistics = collector()
        statistics.onCall(ok(free1.name, 10, millis = 60_000))
        val long = statistics.of(free1.name)
        assertTrue(long.p99 in 60_000L..60_060L, "p99 of one 60 s call is ${long.p99}")
        statistics.onCall(RpcCallEvent(free2.name, "getSlot", Duration.ofNanos(300_000), RpcOutcome.Success(10)))
        val short = statistics.of(free2.name)
        assertEquals(1L, short.requests)
        assertTrue(short.p99 in 0L..1L, "p99 of one 0.3 ms call is ${short.p99}")
    }

    // ---------- AC 2 and data delay ----------

    @Test
    fun `Q-032-7 SOLANADEXA-16 AC 2 - slots 1000, 995, and none give data delay 0_0, 2_0, and null`() {
        val statistics = collector()
        statistics.onCall(ok(free1.name, 1000))
        statistics.onCall(ok(free2.name, 995))
        assertDelay("0.0", statistics.of(free1.name).dataDelaySeconds, "slot 1000")
        assertDelay("2.0", statistics.of(free2.name).dataDelaySeconds, "slot 995")
        assertNull(statistics.of(paid.name).dataDelaySeconds, "no slot")
    }

    @Test
    fun `Q-032-8 data delay - 0_4 s per slot, one decimal place, for 1, 3, 25, and 1000000 slots behind`() {
        listOf(1L to "0.4", 3L to "1.2", 25L to "10.0", 1_000_000L to "400000.0").forEach { (behind, expected) ->
            val statistics = collector()
            statistics.onCall(ok(free1.name, 300_000_000L + behind))
            statistics.onCall(ok(free2.name, 300_000_000L))
            assertDelay(expected, statistics.of(free2.name).dataDelaySeconds, "$behind slots behind")
            assertDelay("0.0", statistics.of(free1.name).dataDelaySeconds, "newest")
        }
    }

    @Test
    fun `Q-032-9 data delay - the highest slot of a provider counts, a lower later slot and a failure do not lower it, and the newest provider moves`() {
        val statistics = collector()
        statistics.onCall(ok(free1.name, 1000))
        statistics.onCall(ok(free2.name, 990))
        statistics.onCall(ok(free1.name, 980)) // older answer arrives later
        statistics.onCall(fail(free1.name))
        assertDelay("0.0", statistics.of(free1.name).dataDelaySeconds, "free1 keeps 1000")
        assertDelay("4.0", statistics.of(free2.name).dataDelaySeconds, "free2 10 slots behind")
        statistics.onCall(ok(free2.name, 1005))
        assertDelay("0.0", statistics.of(free2.name).dataDelaySeconds, "free2 now newest")
        assertDelay("2.0", statistics.of(free1.name).dataDelaySeconds, "free1 now 5 slots behind")
    }

    @Test
    fun `Q-032-10 data delay - every provider at the same slot shows 0_0`() {
        val statistics = collector()
        three.forEach { statistics.onCall(ok(it.name, 777)) }
        statistics.snapshot().providers.forEach { assertDelay("0.0", it.dataDelaySeconds, it.name) }
    }

    // ---------- AC 3: errors ----------

    @Test
    fun `Q-032-11 SOLANADEXA-16 AC 3 - every error kind, also -32602 with HTTP 403, raises the error count and the request count by one`() {
        val statistics = collector()
        val failures =
            listOf(
                fail(free1.name, RpcErrorKind.TRANSPORT),
                fail(free1.name, RpcErrorKind.TIMEOUT),
                fail(free1.name, RpcErrorKind.HTTP_STATUS, httpStatus = 429),
                fail(free1.name, RpcErrorKind.RPC_ERROR, rpcCode = -32602, httpStatus = 403),
                fail(free1.name, RpcErrorKind.RPC_ERROR, rpcCode = -32005, httpStatus = 200),
                fail(free1.name, RpcErrorKind.BAD_RESPONSE),
            )
        assertEquals(RpcErrorKind.entries.toSet(), failures.map { (it.outcome as RpcOutcome.Failure).kind }.toSet(), "every kind is tried")
        failures.forEachIndexed { index, event ->
            statistics.onCall(event)
            val stats = statistics.of(free1.name)
            assertEquals(index + 1L, stats.errors, "errors after $event")
            assertEquals(index + 1L, stats.requests, "requests after $event")
        }
        assertAllZero(statistics.of(free2.name), "other provider")
        assertNull(statistics.of(free1.name).dataDelaySeconds, "failures give no slot")
    }

    @Test
    fun `Q-032-12 SOLANADEXA-16 AC 3 - with the real client, a provider in mode DOWN raises its error count, and other providers stay the same`() {
        val statistics = collector()
        val down = fake(5000).also { it.mode = FakeRpcMode.DOWN }
        val up = fake(5000)
        val downClient = client(free1.name, down.url, statistics)
        val upClient = client(free2.name, up.url, statistics)
        upClient.getSlot()
        repeat(3) { assertFailsWith<RpcException> { downClient.getSlot() } }
        assertFailsWith<RpcException> { downClient.getAccountInfo(account.pubkey) }
        val failing = statistics.of(free1.name)
        assertEquals(4L, failing.requests)
        assertEquals(4L, failing.errors)
        assertNull(failing.dataDelaySeconds)
        val working = statistics.of(free2.name)
        assertEquals(1L, working.requests)
        assertEquals(0L, working.errors)
        assertDelay("0.0", working.dataDelaySeconds, "working provider")
    }

    @Test
    fun `Q-032-13 SOLANADEXA-16 AC 3 - with the real client, refused -32602, RPC_ERROR, TIMEOUT, TRANSPORT, and BAD_RESPONSE each raise the error count`() {
        val statistics = collector()
        val refusing = fake(5000).also { it.setRefusals(setOf("getSlot")) }
        val rpcError = fake(5000).also { it.mode = FakeRpcMode.RPC_ERROR }
        val hanging = fake(5000).also { it.mode = FakeRpcMode.HANG }
        val stopped = fake(5000).also { it.stop() }
        val broken = CannedServer(200, "not json", "text/plain").also { toClose += it }
        val urls = listOf(refusing.url, rpcError.url, hanging.url, stopped.url, broken.url)
        urls.forEachIndexed { index, url ->
            val timeout = if (url == hanging.url) Duration.ofMillis(500) else Duration.ofSeconds(5)
            assertFailsWith<RpcException> { client(free1.name, url, statistics, timeout).getSlot() }
            val stats = statistics.of(free1.name)
            assertEquals(index + 1L, stats.errors, "errors after call to server ${index + 1}")
            assertEquals(index + 1L, stats.requests, "requests after call to server ${index + 1}")
        }
        assertTrue(statistics.of(free1.name).p99 >= 500L, "the timed-out call (500 ms) is in the response times")
    }

    // ---------- AC 4: restart ----------

    @Test
    fun `Q-032-14 SOLANADEXA-16 AC 4 - a new collector (a restart) starts with every number at zero and startedAt from its clock`() {
        val before = collector(clock = fixedClock(startTime))
        three.forEach { provider ->
            repeat(5) { before.onCall(ok(provider.name, 1234L + it, millis = 50)) }
            before.onCall(fail(provider.name))
        }
        assertEquals(6L, before.of(free1.name).requests)
        val restartTime = startTime.plusSeconds(3600)
        val after = collector(clock = fixedClock(restartTime))
        val snapshot = after.snapshot()
        assertEquals(restartTime, snapshot.startedAt)
        assertEquals(three.map { it.name }, snapshot.providers.map { it.name })
        snapshot.providers.forEach {
            assertAllZero(it, it.name)
            assertNull(it.dataDelaySeconds, "${it.name} delay after restart")
        }
        assertEquals(6L, before.of(free1.name).requests, "the old collector is not touched by the new one")
    }

    @Test
    fun `Q-032-15 SOLANADEXA-16 AC 4 - startedAt is the time the collector was made and does not move with the clock`() {
        val clock = MovableClock(startTime)
        val statistics = collector(clock = clock)
        clock.now = startTime.plusSeconds(500)
        statistics.onCall(ok(free1.name, 1))
        assertEquals(startTime, statistics.snapshot().startedAt)
    }

    // ---------- AC 6: no credit count ----------

    @Test
    fun `Q-032-16 SOLANADEXA-16 AC 6 - neither the snapshot nor a provider entry has a credit count`() {
        val providerFields = ProviderStatistics::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }
        assertEquals(
            setOf("name", "kind", "requests", "errors", "p80", "p90", "p95", "p99", "dataDelaySeconds"),
            providerFields.toSet(),
        )
        val statistics = collector()
        statistics.onCall(ok(free1.name, 1))
        val snapshot = statistics.snapshot()
        assertFalse(snapshot.toString().contains("credit", ignoreCase = true), snapshot.toString())
        val snapshotFields = snapshot.javaClass.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }
        assertEquals(setOf("startedAt", "providers"), snapshotFields.toSet())
    }

    // ---------- AC 7: not known ----------

    @Test
    fun `Q-032-17 SOLANADEXA-16 AC 7 - a provider with no calls has null data delay and zeros, and after its first successful answer a number`() {
        val statistics = collector()
        statistics.onCall(ok(free1.name, 2000))
        val paidBefore = statistics.of(paid.name)
        assertEquals(RpcProviderKind.PAID, paidBefore.kind)
        assertAllZero(paidBefore, "unused paid")
        assertNull(paidBefore.dataDelaySeconds, "unused paid")
        statistics.onCall(fail(paid.name))
        assertNull(statistics.of(paid.name).dataDelaySeconds, "only a failure: still not known")
        statistics.onCall(ok(paid.name, 1990, method = "getAccountInfo"))
        assertDelay("4.0", statistics.of(paid.name).dataDelaySeconds, "after first success")
    }

    @Test
    fun `Q-032-18 SOLANADEXA-16 AC 2 and AC 7 - with the real client and three fake providers at slots 1000, 995, and unused, delays are 0_0, 2_0, and null`() {
        val statistics = collector()
        val newest = fake(1000)
        val older = fake(995)
        client(free1.name, newest.url, statistics).getAccountInfo(account.pubkey)
        client(free2.name, older.url, statistics).getMultipleAccounts(listOf(account.pubkey))
        assertDelay("0.0", statistics.of(free1.name).dataDelaySeconds, "slot 1000")
        assertDelay("2.0", statistics.of(free2.name).dataDelaySeconds, "slot 995")
        val unused = statistics.of(paid.name)
        assertNull(unused.dataDelaySeconds)
        assertAllZero(unused, "unused paid")
    }

    // ---------- getEpochInfo ----------

    @Test
    fun `Q-032-19 a successful getEpochInfo through the real client sets the provider slot from absoluteSlot`() {
        val statistics = collector()
        val epochProvider = fake(432_000L * 700 + 12_345)
        val slotProvider = fake(432_000L * 700 + 12_340)
        val info = client(free1.name, epochProvider.url, statistics).getEpochInfo()
        client(free2.name, slotProvider.url, statistics).getSlot()
        assertEquals(432_000L * 700 + 12_345, info.absoluteSlot)
        assertDelay("0.0", statistics.of(free1.name).dataDelaySeconds, "getEpochInfo provider")
        // If the slot index (12,345) were used instead, free1 would be far behind and free2 would not be 2.0.
        assertDelay("2.0", statistics.of(free2.name).dataDelaySeconds, "getSlot provider 5 slots behind")
    }

    // ---------- refused before sending ----------

    @Test
    fun `Q-032-20 getMultipleAccounts with 101 addresses refused before sending counts no request and no error, 100 addresses count one`() {
        val statistics = collector()
        val server = fake(5000)
        val client = client(free1.name, server.url, statistics)
        assertFailsWith<IllegalArgumentException> { client.getMultipleAccounts(List(101) { key(1000 + it) }) }
        assertEquals(0L, server.requestCount("getMultipleAccounts"))
        val afterRefused = statistics.of(free1.name)
        assertAllZero(afterRefused, "after refused call")
        assertNull(afterRefused.dataDelaySeconds)
        client.getMultipleAccounts(List(100) { key(1000 + it) })
        assertEquals(1L, statistics.of(free1.name).requests)
        assertEquals(0L, statistics.of(free1.name).errors)
    }

    // ---------- many threads ----------

    @Test
    fun `Q-032-21 many threads recording at once give the exact total requests and errors, while snapshots are taken`() {
        val statistics = collector()
        val threads = 32
        val perThread = 4000
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads + 1)
        try {
            val writers =
                (0 until threads).map { thread ->
                    pool.submit {
                        startGate.await()
                        repeat(perThread) { index ->
                            val provider = three[(thread + index) % 3].name
                            if (index % 4 == 0) {
                                statistics.onCall(fail(provider, millis = 1L + index % 50))
                            } else {
                                statistics.onCall(ok(provider, 1_000L + index, millis = 1L + index % 50))
                            }
                        }
                    }
                }
            val reader =
                pool.submit {
                    startGate.await()
                    repeat(200) {
                        statistics.snapshot().providers.forEach { stats -> assertTrue(stats.errors <= stats.requests) }
                    }
                }
            startGate.countDown()
            writers.forEach { it.get(2, TimeUnit.MINUTES) }
            reader.get(2, TimeUnit.MINUTES)
        } finally {
            pool.shutdownNow()
        }
        val snapshot = statistics.snapshot()
        assertEquals(threads.toLong() * perThread, snapshot.providers.sumOf { it.requests }, "total requests")
        assertEquals(threads.toLong() * (perThread / 4), snapshot.providers.sumOf { it.errors }, "total errors")
        snapshot.providers.forEach { assertTrue(it.p99 in 49L..50L, "${it.name} p99 ${it.p99}") }
        snapshot.providers.forEach { assertDelay("0.0", it.dataDelaySeconds, it.name) }
    }
}
