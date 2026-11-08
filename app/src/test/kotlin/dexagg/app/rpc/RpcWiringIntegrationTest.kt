package dexagg.app.rpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.app.settings.SettingsConfiguration
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.RpcErrorKind
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.RpcProviderPool
import dexagg.solana.rpc.RpcStatisticsCollector
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * SOLANADEXA-33: `app` builds the provider pool and the statistics collector from `dexagg.rpc.*`, with fake RPC
 * servers as providers. No database is needed: only the settings and the RPC beans are started.
 */
class RpcWiringIntegrationTest {
    private val servers = List(4) { FakeRpcServer.start(Snapshot(slot = 7_000, epoch = 3)) }

    private val runner =
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(SettingsConfiguration::class.java, RpcConfiguration::class.java)

    @AfterTest
    fun tearDown() = servers.forEach { it.stop() }

    private fun providerProperties(vararg providers: Triple<String, String, FakeRpcServer>): Array<String> =
        providers
            .flatMapIndexed { index, (name, kind, server) ->
                listOf(
                    "dexagg.rpc.providers[$index].name=$name",
                    "dexagg.rpc.providers[$index].kind=$kind",
                    "dexagg.rpc.providers[$index].url=${server.url}",
                )
            }.plus("dexagg.rpc.probe-interval=100ms")
            .toTypedArray()

    private fun FakeRpcServer.total(): Long = requestCounts().values.sum()

    @Test
    fun `SOLANADEXA-10 AC 1 - the pool uses the provider list from the settings - first list`() {
        val (a, b, c, d) = servers
        runner
            .withPropertyValues(*providerProperties(Triple("alpha", "FREE", a), Triple("beta", "PAID", b)))
            .run { context ->
                assertNull(context.startupFailure)
                val pool = context.getBean(RpcProviderPool::class.java)
                assertSame(pool, context.getBean(SolanaRpc::class.java))
                assertEquals(listOf("alpha", "beta"), pool.providerNames)
                repeat(4) { assertEquals(7_000, pool.getSlot()) }
                assertEquals(4, a.requestCount("getSlot"))
                assertEquals(0, b.total() + c.total() + d.total())

                val statistics = context.getBean(RpcStatisticsCollector::class.java).snapshot()
                assertEquals(
                    listOf("alpha" to RpcProviderKind.FREE, "beta" to RpcProviderKind.PAID),
                    statistics.providers.map {
                        it.name to
                            it.kind
                    },
                )
                assertEquals(4, statistics.providers.first().requests)
            }
    }

    @Test
    fun `SOLANADEXA-10 AC 1 - the pool uses the provider list from the settings - second list`() {
        val (a, b, c, d) = servers
        runner
            .withPropertyValues(
                *providerProperties(Triple("gamma", "FREE", c), Triple("delta", "FREE", d), Triple("backup", "PAID", b)),
            ).run { context ->
                assertNull(context.startupFailure)
                val pool = context.getBean(RpcProviderPool::class.java)
                assertEquals(listOf("gamma", "delta", "backup"), pool.providerNames)
                repeat(4) { pool.getSlot() }
                assertEquals(2, c.requestCount("getSlot"))
                assertEquals(2, d.requestCount("getSlot"))
                assertEquals(0, a.total() + b.total())

                val statistics = context.getBean(RpcStatisticsCollector::class.java).snapshot()
                assertEquals(listOf("gamma", "delta", "backup"), statistics.providers.map { it.name })
                assertEquals(listOf(2L, 2L, 0L), statistics.providers.map { it.requests })
            }
    }

    @Test
    fun `the probe starts with the context, and every provider client reports to the statistics`() {
        val (a, b) = servers
        runner
            .withPropertyValues(*providerProperties(Triple("free-1", "FREE", a), Triple("paid", "PAID", b)))
            .run { context ->
                val pool = context.getBean(RpcProviderPool::class.java)
                a.mode = FakeRpcMode.DOWN
                pool.getSlot()
                assertFalse(pool.isUp("free-1"))
                a.mode = FakeRpcMode.UP
                waitUntil("free-1 is up again through the probe") { pool.isUp("free-1") }
                val requests =
                    context
                        .getBean(RpcStatisticsCollector::class.java)
                        .snapshot()
                        .providers
                        .map { it.requests }
                // free-1: the failed call and at least one probe; paid: the one call it got.
                assertTrue(requests[0] >= 2, "free-1 requests: ${requests[0]}")
                assertEquals(1, requests[1])
            }
    }

    @Test
    fun `the probe stops when the context closes`() {
        val (a, b) = servers
        lateinit var pool: RpcProviderPool
        runner
            .withPropertyValues(*providerProperties(Triple("free-1", "FREE", a), Triple("paid", "PAID", b)))
            .run { context ->
                pool = context.getBean(RpcProviderPool::class.java)
                a.mode = FakeRpcMode.DOWN
                pool.getSlot()
                waitUntil("free-1 got a probe") { a.requestCount("getSlot") >= 2 }
            }
        // The context is closed: the pool is closed and cannot start again.
        assertFailsWith<IllegalStateException> { pool.start() }
    }

    @Test
    fun `no log line of the pool holds a provider URL`() {
        val poolLogger = LoggerFactory.getLogger(RpcProviderPool::class.java) as Logger
        val oldLevel = poolLogger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        poolLogger.level = Level.DEBUG
        poolLogger.addAppender(appender)
        try {
            val (a, b, c) = servers
            runner
                .withPropertyValues(
                    *providerProperties(Triple("free-1", "FREE", a), Triple("free-2", "FREE", b), Triple("paid", "PAID", c)),
                ).run { context ->
                    val pool = context.getBean(RpcProviderPool::class.java)
                    // A refusal (DEBUG), a provider down (WARN), and up again (INFO).
                    a.setRefusals(setOf("getProgramAccounts"))
                    b.setRefusals(setOf("getProgramAccounts"))
                    c.setRefusals(setOf("getProgramAccounts"))
                    assertFailsWith<NoProviderAvailableException> {
                        pool.getProgramAccounts(
                            PROGRAM,
                            listOf(AccountFilter.DataSize(8)),
                            null,
                            NO_ACCOUNTS,
                        )
                    }
                    a.mode = FakeRpcMode.DOWN
                    b.mode = FakeRpcMode.DOWN
                    c.mode = FakeRpcMode.DOWN
                    assertFailsWith<NoProviderAvailableException> { pool.getSlot() }
                    a.mode = FakeRpcMode.UP
                    waitUntil("free-1 is up again") { pool.isUp("free-1") }
                }
        } finally {
            poolLogger.detachAppender(appender)
            poolLogger.level = oldLevel
        }
        val lines = appender.list.map { it.formattedMessage }
        assertTrue(lines.any { it.contains("refused") && it.contains("free-1") }, "refusal line missing: $lines")
        assertTrue(lines.any { it.contains("is down") && it.contains("paid") }, "down line missing: $lines")
        assertTrue(lines.any { it.contains("is up again") && it.contains("free-1") }, "up line missing: $lines")
        val levels = appender.list.associate { it.formattedMessage to it.level }
        assertEquals(Level.WARN, levels.entries.first { it.key.contains("is down") }.value)
        assertEquals(Level.INFO, levels.entries.first { it.key.contains("is up again") }.value)
        assertEquals(Level.DEBUG, levels.entries.first { it.key.contains("refused") }.value)
        servers.forEach { server ->
            val hostAndPort = "127.0.0.1:${server.port}"
            assertTrue(lines.none { it.contains(hostAndPort) || it.contains("http://") }, "a log line holds a URL: $lines")
        }
    }

    @Test
    fun `SOLANADEXA-11 AC 1 - the pool scans with dexagg rpc scan-timeout and calls other methods with request-timeout`() {
        // A held provider gives no answer at all: each call can only end at its own time limit.
        val (a) = servers
        a.mode = FakeRpcMode.HANG
        lateinit var scanTiming: Pair<Duration, RpcErrorKind>
        runner
            .withPropertyValues(
                *providerProperties(Triple("free-1", "FREE", a)),
                "dexagg.rpc.request-timeout=500ms",
                "dexagg.rpc.scan-timeout=2s",
                "dexagg.rpc.probe-interval=5m",
            ).run { context ->
                assertNull(context.startupFailure)
                val pool = context.getBean(RpcProviderPool::class.java)
                val started = System.nanoTime()
                val scanError =
                    assertFailsWith<NoProviderAvailableException> {
                        pool.getProgramAccounts(PROGRAM, listOf(AccountFilter.DataSize(8)), null, NO_ACCOUNTS)
                    }
                scanTiming = Duration.ofNanos(System.nanoTime() - started) to scanError.errors.single().kind
            }
        // A scan held to request-timeout (500 ms) would be far below 2 s.
        assertTrue(scanTiming.first >= Duration.ofSeconds(2), "the scan gave up after ${scanTiming.first}")
        assertEquals(RpcErrorKind.TIMEOUT, scanTiming.second)

        // The failed scan marked the provider down (4.2 rule 4), so the other call gets its own new context.
        val (b) = servers
        b.mode = FakeRpcMode.HANG
        lateinit var otherTiming: Pair<Duration, RpcErrorKind>
        runner
            .withPropertyValues(
                *providerProperties(Triple("free-1", "FREE", b)),
                "dexagg.rpc.request-timeout=500ms",
                "dexagg.rpc.scan-timeout=2s",
                "dexagg.rpc.probe-interval=5m",
            ).run { context ->
                assertNull(context.startupFailure)
                val pool = context.getBean(RpcProviderPool::class.java)
                val started = System.nanoTime()
                val error = assertFailsWith<NoProviderAvailableException> { pool.getSlot() }
                otherTiming = Duration.ofNanos(System.nanoTime() - started) to error.errors.single().kind
            }
        // request-timeout is 500 ms: a call held to scan-timeout (2 s) cannot pass this test.
        assertTrue(otherTiming.first < Duration.ofSeconds(2), "the other call gave up after ${otherTiming.first}")
        assertEquals(RpcErrorKind.TIMEOUT, otherTiming.second)
    }

    private companion object {
        const val PROGRAM = "11111111111111111111111111111111"

        val NO_ACCOUNTS =
            object : ScanConsumer {
                override fun onAccount(
                    address: String,
                    account: dexagg.solana.rpc.Account,
                ) = Unit

                override fun onRestart() = Unit
            }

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
