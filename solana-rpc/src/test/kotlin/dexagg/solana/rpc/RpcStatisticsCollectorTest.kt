package dexagg.solana.rpc

import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SOLANADEXA-32: the provider statistics collector (architecture.md 4.3). */
class RpcStatisticsCollectorTest {
    private val start = Instant.parse("2026-10-27T10:00:00Z")
    private val clock = Clock.fixed(start, ZoneOffset.UTC)
    private val providers =
        listOf(
            RpcProviderInfo("free-1", RpcProviderKind.FREE),
            RpcProviderInfo("free-2", RpcProviderKind.FREE),
            RpcProviderInfo("paid", RpcProviderKind.PAID),
        )

    private fun collector() = RpcStatisticsCollector(providers, clock)

    private fun success(
        provider: String,
        slot: Long,
        millis: Long = 10,
        method: String = "getSlot",
    ) = RpcCallEvent(provider, method, Duration.ofMillis(millis), RpcOutcome.Success(slot))

    private fun failure(
        provider: String,
        kind: RpcErrorKind,
        millis: Long = 10,
        rpcCode: Int? = null,
        httpStatus: Int? = null,
    ) = RpcCallEvent(provider, "getSlot", Duration.ofMillis(millis), RpcOutcome.Failure(kind, rpcCode, httpStatus))

    private fun RpcStatisticsSnapshot.of(name: String) = providers.single { it.name == name }

    private fun assertAllZero(stats: ProviderStatistics) {
        assertEquals(0, stats.requests)
        assertEquals(0, stats.errors)
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf(stats.p80, stats.p90, stats.p95, stats.p99))
        assertNull(stats.dataDelaySeconds)
    }

    @Test
    fun `SOLANADEXA-16 AC 1 - every provider is in the snapshot with name and kind, in settings order, and startedAt from the clock`() {
        val snapshot = collector().snapshot()
        assertEquals(start, snapshot.startedAt)
        assertEquals(providers, snapshot.providers.map { RpcProviderInfo(it.name, it.kind) })
    }

    @Test
    fun `SOLANADEXA-16 AC 1 - requests, errors, the four percentiles, and the data delay of a provider`() {
        val collector = collector()
        collector.onCall(success("free-1", slot = 1_000, millis = 20))
        collector.onCall(failure("free-1", RpcErrorKind.TIMEOUT, millis = 40))
        val stats = collector.snapshot().of("free-1")
        assertEquals(2, stats.requests)
        assertEquals(1, stats.errors)
        assertEquals(listOf(40L, 40L, 40L, 40L), listOf(stats.p80, stats.p90, stats.p95, stats.p99))
        assertEquals(BigDecimal("0.0"), stats.dataDelaySeconds)
    }

    @Test
    fun `SOLANADEXA-16 AC 3 - every error kind raises the error count, also -32602, and counts as a request`() {
        val collector = collector()
        RpcErrorKind.entries.forEach { collector.onCall(failure("free-1", it)) }
        collector.onCall(failure("free-1", RpcErrorKind.RPC_ERROR, rpcCode = -32602, httpStatus = 403))
        val stats = collector.snapshot().of("free-1")
        assertEquals(RpcErrorKind.entries.size + 1L, stats.errors)
        assertEquals(RpcErrorKind.entries.size + 1L, stats.requests)
    }

    @Test
    fun `SOLANADEXA-16 AC 3 - a failed call changes no slot`() {
        val collector = collector()
        collector.onCall(failure("free-1", RpcErrorKind.HTTP_STATUS, httpStatus = 503))
        assertNull(collector.snapshot().of("free-1").dataDelaySeconds)
    }

    @Test
    fun `percentiles - 100 known durations give the expected p80, p90, p95, p99`() {
        val collector = collector()
        // 1, 2, ..., 100 ms in a mixed order: p80 = 80, p90 = 90, p95 = 95, p99 = 99.
        (1L..100L).shuffled(kotlin.random.Random(32)).forEach { collector.onCall(success("free-1", 1, millis = it)) }
        val stats = collector.snapshot().of("free-1")
        assertEquals(listOf(80L, 90L, 95L, 99L), listOf(stats.p80, stats.p90, stats.p95, stats.p99))
    }

    @Test
    fun `percentiles - 100 durations with repeated values, success and failure together`() {
        val collector = collector()
        // 70 calls of 5 ms, 15 of 120 ms, 10 of 300 ms, 4 of 1500 ms, 1 of 2000 ms.
        repeat(70) { collector.onCall(success("free-1", 1, millis = 5)) }
        repeat(15) { collector.onCall(failure("free-1", RpcErrorKind.HTTP_STATUS, millis = 120)) }
        repeat(10) { collector.onCall(success("free-1", 1, millis = 300)) }
        repeat(4) { collector.onCall(failure("free-1", RpcErrorKind.TIMEOUT, millis = 1_500)) }
        collector.onCall(success("free-1", 1, millis = 2_000))
        val stats = collector.snapshot().of("free-1")
        assertEquals(listOf(120L, 300L, 300L, 1_500L), listOf(stats.p80, stats.p90, stats.p95, stats.p99))
    }

    @Test
    fun `percentiles are whole milliseconds, and durations under 1 ms or over the limit are still counted`() {
        val collector = collector()
        collector.onCall(RpcCallEvent("free-1", "getSlot", Duration.ofNanos(300_000), RpcOutcome.Success(1)))
        collector.onCall(RpcCallEvent("free-2", "getSlot", Duration.ofMinutes(90), RpcOutcome.Success(1)))
        val snapshot = collector.snapshot()
        assertEquals(1, snapshot.of("free-1").p99)
        assertEquals(1, snapshot.of("free-2").requests)
        assertTrue(snapshot.of("free-2").p99 >= 60_000)
    }

    @Test
    fun `SOLANADEXA-16 AC 2 - data delay - slots 1000, 995, and none give 0_0, 2_0, and null`() {
        val collector = collector()
        collector.onCall(success("free-1", slot = 1_000))
        collector.onCall(success("free-2", slot = 995))
        val snapshot = collector.snapshot()
        assertEquals(BigDecimal("0.0"), snapshot.of("free-1").dataDelaySeconds)
        assertEquals(BigDecimal("2.0"), snapshot.of("free-2").dataDelaySeconds)
        assertNull(snapshot.of("paid").dataDelaySeconds)
    }

    @Test
    fun `data delay uses the highest slot of each provider, and has one decimal place`() {
        val collector = collector()
        collector.onCall(success("free-1", slot = 1_003))
        collector.onCall(success("free-1", slot = 900)) // an older answer does not lower the highest slot
        collector.onCall(success("free-2", slot = 1_002))
        val snapshot = collector.snapshot()
        assertEquals(BigDecimal("0.0"), snapshot.of("free-1").dataDelaySeconds)
        assertEquals(BigDecimal("0.4"), snapshot.of("free-2").dataDelaySeconds)
        assertEquals(1, snapshot.of("free-2").dataDelaySeconds!!.scale())
    }

    @Test
    fun `a successful getEpochInfo event sets the slot from its absoluteSlot`() {
        val collector = collector()
        collector.onCall(success("free-1", slot = 2_000, method = "getEpochInfo"))
        collector.onCall(success("free-2", slot = 1_990))
        val snapshot = collector.snapshot()
        assertEquals(BigDecimal("0.0"), snapshot.of("free-1").dataDelaySeconds)
        assertEquals(BigDecimal("4.0"), snapshot.of("free-2").dataDelaySeconds)
    }

    @Test
    fun `SOLANADEXA-16 AC 7 - a provider with no data shows null delay and zeros, then a number after its first successful answer`() {
        val collector = collector()
        collector.onCall(success("free-1", slot = 1_000))
        assertAllZero(collector.snapshot().of("paid"))

        collector.onCall(success("paid", slot = 990, millis = 50))
        val paid = collector.snapshot().of("paid")
        assertEquals(BigDecimal("4.0"), paid.dataDelaySeconds)
        assertEquals(1, paid.requests)
        assertEquals(50, paid.p80)
    }

    @Test
    fun `SOLANADEXA-16 AC 4 - a new collector (a restart) starts with every number at zero`() {
        val first = collector()
        first.onCall(success("free-1", slot = 1_000, millis = 30))
        first.onCall(failure("free-2", RpcErrorKind.TRANSPORT))
        assertEquals(1, first.snapshot().of("free-1").requests)

        val later = Instant.parse("2026-10-28T08:00:00Z")
        val restarted = RpcStatisticsCollector(providers, Clock.fixed(later, ZoneOffset.UTC))
        val snapshot = restarted.snapshot()
        assertEquals(later, snapshot.startedAt)
        snapshot.providers.forEach { assertAllZero(it) }
    }

    @Test
    fun `SOLANADEXA-16 AC 6 - the snapshot has no credit count`() {
        val names = ProviderStatistics::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(names.none { it.contains("credit") }, names.toString())
        assertEquals(
            setOf("name", "kind", "requests", "errors", "p80", "p90", "p95", "p99", "datadelayseconds"),
            names.toSet(),
        )
    }

    @Test
    fun `an event of an unknown provider is not counted`() {
        val collector = collector()
        collector.onCall(success("other", slot = 5_000))
        val snapshot = collector.snapshot()
        assertEquals(3, snapshot.providers.size)
        snapshot.providers.forEach { assertAllZero(it) }
    }

    @Test
    fun `provider names must be unique`() {
        assertFailsWith<IllegalArgumentException> {
            RpcStatisticsCollector(listOf(providers[0], RpcProviderInfo("free-1", RpcProviderKind.PAID)), clock)
        }
    }

    @Test
    fun `many threads recording at once give the exact total count`() {
        val collector = collector()
        val threads = 16
        val eventsPerThread = 5_000
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        Executors.newFixedThreadPool(threads).use { executor ->
            repeat(threads) { thread ->
                executor.submit {
                    ready.countDown()
                    go.await()
                    repeat(eventsPerThread) { i ->
                        val name = providers[(thread + i) % providers.size].name
                        collector.onCall(
                            if (i % 4 == 0) {
                                failure(name, RpcErrorKind.TIMEOUT, millis = 1L + i % 50)
                            } else {
                                success(name, slot = i.toLong(), millis = 1L + i % 50)
                            },
                        )
                        if (i % 500 == 0) collector.snapshot()
                    }
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            go.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
        }
        val snapshot = collector.snapshot()
        assertEquals(threads.toLong() * eventsPerThread, snapshot.providers.sumOf { it.requests })
        assertEquals(threads.toLong() * eventsPerThread / 4, snapshot.providers.sumOf { it.errors })
    }
}
