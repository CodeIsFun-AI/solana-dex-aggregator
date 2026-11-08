package dexagg.app.qa081

// QA acceptance tests for SOLANADEXA-81 (architecture.md 3.1, 4.1, 4.2 rules 4 and 6, 4.4 mode HANG).
// The service starts the way the owner runs it (DexAggApplication, throwaway PostgreSQL, fake RPC servers as
// providers) and QA takes the SolanaRpc bean that every other part uses. Each call can only end at the client's
// own time limit, because the fake provider in mode HANG gives no answer at all. The spec
// `acceptance-tests/tests/scan-timeout/solanadexa-81-scan-timeout.spec.ts` copies this file into a clean clone of
// the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.app.DexAggApplication
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.NoProviderAvailableException
import dexagg.solana.rpc.RpcErrorKind
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Qa081ScanTimeoutIntegrationTest {
    companion object {
        private val postgres: PostgreSQLContainer by lazy { PostgreSQLContainer("postgres:18").also { it.start() } }

        private const val PROGRAM = "11111111111111111111111111111111"

        private object NO_ACCOUNTS : ScanConsumer {
            override fun onAccount(
                address: String,
                account: Account,
            ) = Unit

            override fun onRestart() = Unit
        }
    }

    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    private fun server(slot: Long): FakeRpcServer =
        FakeRpcServer.start(Snapshot(slot = slot, epoch = 1)).also { toClose += AutoCloseable { it.stop() } }

    /** Starts the service from the settings: request-timeout 500 ms, scan-timeout 2 s, one held provider. */
    private fun startService(provider: FakeRpcServer): ConfigurableApplicationContext {
        val args =
            arrayOf(
                "--dexagg.rpc.providers[0].name=free-1",
                "--dexagg.rpc.providers[0].kind=FREE",
                "--dexagg.rpc.providers[0].url=${provider.url}",
                "--dexagg.rpc.request-timeout=500ms",
                "--dexagg.rpc.scan-timeout=2s",
                "--dexagg.rpc.probe-interval=5m",
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
            )
        val context = SpringApplicationBuilder(DexAggApplication::class.java).run(*args)
        toClose += AutoCloseable { context.close() }
        return context
    }

    @Test
    fun `Q-081-1 SOLANADEXA-11 AC 1 - a scan in the service ends at dexagg rpc scan-timeout, not at request-timeout`() {
        // A failing call marks the provider down (4.2 rule 4), so this scenario gets its own context.
        val provider = server(5_001)
        provider.mode = FakeRpcMode.HANG
        val context = startService(provider)
        val rpc = context.getBean(SolanaRpc::class.java)

        val began = System.nanoTime()
        val error =
            assertFailsWith<NoProviderAvailableException> {
                rpc.getProgramAccounts(PROGRAM, emptyList(), null, NO_ACCOUNTS)
            }
        val took = Duration.ofNanos(System.nanoTime() - began)

        assertEquals(RpcErrorKind.TIMEOUT, error.errors.single().kind)
        // A scan held to request-timeout (500 ms) is far below 2 s and fails this bound.
        assertTrue(took >= Duration.ofSeconds(2), "the scan gave up after $took; scan-timeout is 2 s")
        assertTrue(took < Duration.ofSeconds(4), "the scan gave up after $took")
    }

    @Test
    fun `Q-081-2 SOLANADEXA-11 AC 1 - another call in the service ends at dexagg rpc request-timeout, not at scan-timeout`() {
        // A failing call marks the provider down (4.2 rule 4), so this scenario gets its own context.
        val provider = server(5_002)
        provider.mode = FakeRpcMode.HANG
        val context = startService(provider)
        val rpc = context.getBean(SolanaRpc::class.java)

        val began = System.nanoTime()
        val error = assertFailsWith<NoProviderAvailableException> { rpc.getSlot() }
        val took = Duration.ofNanos(System.nanoTime() - began)

        assertEquals(RpcErrorKind.TIMEOUT, error.errors.single().kind)
        // A call held to scan-timeout (2 s) cannot pass this bound.
        assertTrue(took < Duration.ofSeconds(2), "getSlot gave up after $took, not at request-timeout (500 ms)")
        assertTrue(took >= Duration.ofMillis(400), "getSlot gave up after $took; request-timeout is 500 ms")
    }
}
