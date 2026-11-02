package dexagg.solana.rpc

import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** SOLANADEXA-32: the statistics collector as the observer of real clients, against the fake RPC server. */
class RpcStatisticsIntegrationTest {
    private val closeables = mutableListOf<AutoCloseable>()
    private val providers =
        listOf(
            RpcProviderInfo("free-1", RpcProviderKind.FREE),
            RpcProviderInfo("free-2", RpcProviderKind.FREE),
            RpcProviderInfo("paid", RpcProviderKind.PAID),
        )
    private val statistics = RpcStatisticsCollector(providers, Clock.fixed(Instant.parse("2026-10-27T10:00:00Z"), ZoneOffset.UTC))

    @AfterTest
    fun tearDown() = closeables.reversed().forEach { it.close() }

    private fun server(slot: Long) = FakeRpcServer.start(Snapshot(slot = slot, epoch = 5, accounts = emptyList())).also { closeables += it }

    private fun client(
        name: String,
        server: FakeRpcServer,
    ) = SolanaRpcClient(name, server.url, Duration.ofSeconds(3), statistics).also { closeables += it }

    private fun stats(name: String) = statistics.snapshot().providers.single { it.name == name }

    @Test
    fun `SOLANADEXA-16 AC 3 - a provider in mode DOWN raises the error count`() {
        val server = server(slot = 1_000)
        val rpc = client("free-1", server)
        rpc.getSlot()
        server.mode = FakeRpcMode.DOWN
        assertFailsWith<RpcException> { rpc.getSlot() }
        assertFailsWith<RpcException> { rpc.getEpochInfo() }

        val stats = stats("free-1")
        assertEquals(3, stats.requests)
        assertEquals(2, stats.errors)
        assertEquals(BigDecimal("0.0"), stats.dataDelaySeconds)
    }

    @Test
    fun `SOLANADEXA-16 AC 2 and AC 7 - getEpochInfo gives the data delay slot`() {
        val newest = client("free-1", server(slot = 1_000))
        val older = client("free-2", server(slot = 995))
        newest.getEpochInfo()
        older.getEpochInfo()

        assertEquals(BigDecimal("0.0"), stats("free-1").dataDelaySeconds)
        assertEquals(BigDecimal("2.0"), stats("free-2").dataDelaySeconds)
        val paid = stats("paid")
        assertNull(paid.dataDelaySeconds)
        assertEquals(0, paid.requests)
    }

    @Test
    fun `getMultipleAccounts with more than 100 addresses, refused before sending, counts no request and no error`() {
        val rpc = client("free-1", server(slot = 1_000))
        assertFailsWith<IllegalArgumentException> { rpc.getMultipleAccounts((0 until 101).map { address(50, it) }) }

        val stats = stats("free-1")
        assertEquals(0, stats.requests)
        assertEquals(0, stats.errors)
        assertNull(stats.dataDelaySeconds)
    }
}
