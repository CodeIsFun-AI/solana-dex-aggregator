package dexagg.app.qa033

// QA acceptance tests for SOLANADEXA-33, service level: the whole Spring Boot service (DexAggApplication) starts
// against a throwaway PostgreSQL (Testcontainers) and fake RPC servers, the way the owner's settings would be given.
// The tests take the `SolanaRpc` bean that every other part uses, and check from the outside (fake server counts,
// log output) that the provider list from the settings is used (SOLANADEXA-10 AC 1), that the probe runs with the
// service and stops at shutdown, and that no log line holds a provider URL. The spec
// `acceptance-tests/tests/rpc-pool/solanadexa-33-provider-pool.spec.ts` copies this file into a clean clone of the
// commit under test and runs it there. Every test name starts with its scenario ID.

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.app.DexAggApplication
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.PoolProvider
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.RpcProviderPool
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import org.slf4j.LoggerFactory
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

class Qa033RpcWiringIntegrationTest {
    companion object {
        private val postgres: PostgreSQLContainer by lazy { PostgreSQLContainer("postgres:18").also { it.start() } }
    }

    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    private fun server(slot: Long): FakeRpcServer = FakeRpcServer.start(Snapshot(slot = slot, epoch = 2)).also { toClose += AutoCloseable { it.stop() } }

    private fun FakeRpcServer.total(): Long = requestCounts().values.sum()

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

    private fun startService(
        providers: List<Triple<String, String, FakeRpcServer>>,
        vararg extra: String,
    ): ConfigurableApplicationContext {
        val args =
            providers.flatMapIndexed { index, (name, kind, server) ->
                listOf(
                    "--dexagg.rpc.providers[$index].name=$name",
                    "--dexagg.rpc.providers[$index].kind=$kind",
                    "--dexagg.rpc.providers[$index].url=${server.url}",
                )
            } +
                listOf(
                    "--dexagg.rpc.probe-interval=100ms",
                    "--dexagg.rpc.request-timeout=500ms",
                    "--server.port=0",
                    "--spring.datasource.url=${postgres.jdbcUrl}",
                    "--spring.datasource.username=${postgres.username}",
                    "--spring.datasource.password=${postgres.password}",
                ) + extra
        val context = SpringApplicationBuilder(DexAggApplication::class.java).run(*args.toTypedArray())
        toClose += AutoCloseable { context.close() }
        return context
    }

    // ---------- SOLANADEXA-10 AC 1 ----------

    @Test
    fun `Q-033-23 SOLANADEXA-10 AC 1 - the service uses the provider list from the settings - two different lists, each used after a restart`() {
        val a1 = server(1_001)
        val a2 = server(1_002)
        val a3 = server(1_003)
        val b1 = server(2_001)
        val b2 = server(2_002)

        val first = startService(listOf(Triple("a-free-1", "FREE", a1), Triple("a-free-2", "FREE", a2), Triple("a-paid", "PAID", a3)))
        val rpcA = first.getBean(SolanaRpc::class.java)
        val slotsA = (1..10).map { rpcA.getSlot() }.toSet()
        assertEquals(setOf(1_001L, 1_002L), slotsA, "list A: both free providers answer")
        assertEquals(5L, a1.requestCount("getSlot"))
        assertEquals(5L, a2.requestCount("getSlot"))
        assertEquals(0L, a3.total(), "list A: paid gets nothing")
        assertEquals(0L, b1.total() + b2.total(), "list B is not used")

        a1.mode = FakeRpcMode.DOWN
        a2.mode = FakeRpcMode.DOWN
        assertEquals(1_003L, rpcA.getSlot(), "list A: paid is the backup")
        first.close()

        val countsA = listOf(a1, a2, a3).map { it.total() }
        val second = startService(listOf(Triple("b-free", "FREE", b1), Triple("b-paid", "PAID", b2)))
        val rpcB = second.getBean(SolanaRpc::class.java)
        repeat(6) { assertEquals(2_001L, rpcB.getSlot(), "list B: the free provider answers") }
        assertEquals(6L, b1.requestCount("getSlot"))
        assertEquals(0L, b2.total(), "list B: paid gets nothing")
        b1.mode = FakeRpcMode.DOWN
        assertEquals(2_002L, rpcB.getSlot(), "list B: paid is the backup")
        assertEquals(countsA, listOf(a1, a2, a3).map { it.total() }, "list A is not used any more")
        second.close()
    }

    // ---------- Probe starts with the service and stops at shutdown ----------

    @Test
    fun `Q-033-24 the probe runs with the service - a failed provider is used again with no restart - and stops at shutdown`() {
        val f1 = server(3_001)
        val f2 = server(3_002)
        val p = server(3_003)
        val context = startService(listOf(Triple("f1", "FREE", f1), Triple("f2", "FREE", f2), Triple("p", "PAID", p)))
        val rpc = context.getBean(SolanaRpc::class.java)

        f1.mode = FakeRpcMode.DOWN
        f2.mode = FakeRpcMode.DOWN
        assertEquals(3_003L, rpc.getSlot())
        f1.mode = FakeRpcMode.UP
        waitUntil("f1 is used again") { rpc.getSlot() == 3_001L }

        val probesBefore = f2.requestCount("getSlot")
        waitUntil("f2 is probed") { f2.requestCount("getSlot") >= probesBefore + 3 }
        context.close()
        val afterClose = f2.total()

        // A pool of its own, with the same probe interval, shows the time that passes.
        val ticker = server(1)
        ticker.mode = FakeRpcMode.DOWN
        val tickerPool =
            RpcProviderPool(
                listOf(PoolProvider("ticker", RpcProviderKind.FREE, SolanaRpcClient("ticker", ticker.url, Duration.ofMillis(500)))),
                Duration.ofMillis(100),
            )
        toClose += tickerPool
        tickerPool.start()
        assertFailsWith<NoProviderAvailableException> { tickerPool.getSlot() }
        val tickerBefore = ticker.requestCount("getSlot")
        waitUntil("ticker gets 5 probes") { ticker.requestCount("getSlot") >= tickerBefore + 5 }

        assertEquals(afterClose, f2.total(), "no probe after the service stopped")
    }

    // ---------- No log line holds a URL; rule 9 levels ----------

    @Test
    fun `Q-033-25 technical - no log line holds a provider URL - provider down at WARN, up again at INFO, refusal at DEBUG, by name`() {
        val f1 = server(4_001)
        val f2 = server(4_002)
        val p = server(4_003)
        val urls = listOf(f1, f2, p).flatMap { listOf(it.url.toString(), "127.0.0.1:${it.port}", "localhost:${it.port}") }

        val oldOut = System.out
        val oldErr = System.err
        val captured = ByteArrayOutputStream()
        val tee = PrintStream(captured, true)
        System.setOut(PrintStream(TeeStream(oldOut, tee), true))
        System.setErr(PrintStream(TeeStream(oldErr, tee), true))
        val events = ListAppender<ILoggingEvent>()
        try {
            val context =
                startService(
                    listOf(Triple("qa-free-one", "FREE", f1), Triple("qa-free-two", "FREE", f2), Triple("qa-paid", "PAID", p)),
                    "--logging.level.dexagg=DEBUG",
                )
            val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
            events.context = loggerContext
            events.start()
            val root = loggerContext.getLogger(Logger.ROOT_LOGGER_NAME)
            root.addAppender(events)

            val rpc = context.getBean(SolanaRpc::class.java)
            f1.setRefusals(setOf("getProgramAccounts"))
            f2.setRefusals(setOf("getProgramAccounts"))
            rpc.getProgramAccounts(
                "11111111111111111111111111111111",
                listOf(AccountFilter.DataSize(8)),
                null,
                object : ScanConsumer {
                    override fun onAccount(
                        address: String,
                        account: dexagg.solana.rpc.Account,
                    ) = Unit

                    override fun onRestart() = Unit
                },
            )
            f2.mode = FakeRpcMode.DOWN
            repeat(2) { rpc.getSlot() }
            f2.mode = FakeRpcMode.UP
            waitUntil("an INFO line names qa-free-two") {
                events.list.toList().any { it.level == Level.INFO && it.formattedMessage.contains("qa-free-two") }
            }
            root.detachAppender(events)
            context.close()
        } finally {
            System.setOut(oldOut)
            System.setErr(oldErr)
        }

        val list = events.list.toList()
        assertTrue(list.any { it.level == Level.WARN && it.formattedMessage.contains("qa-free-two") }, "WARN when qa-free-two goes down")
        assertTrue(
            list.any { it.level == Level.DEBUG && it.formattedMessage.contains("qa-free-one") && it.formattedMessage.contains("getProgramAccounts") },
            "DEBUG refusal with name and method",
        )
        val eventText = list.map { it.formattedMessage + " " + (it.throwableProxy?.message ?: "") }
        val output = captured.toString(Charsets.UTF_8)
        assertTrue(output.contains("Started"), "the console output was captured")
        val lines = output.lines() + eventText
        val withUrl = lines.filter { line -> urls.any { line.contains(it) } }
        assertEquals(emptyList(), withUrl, "log lines that hold a provider URL")
    }

    private class TeeStream(
        private val first: java.io.OutputStream,
        private val second: java.io.OutputStream,
    ) : java.io.OutputStream() {
        override fun write(b: Int) {
            first.write(b)
            second.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            first.write(b, off, len)
            second.write(b, off, len)
        }

        override fun flush() {
            first.flush()
            second.flush()
        }
    }
}
