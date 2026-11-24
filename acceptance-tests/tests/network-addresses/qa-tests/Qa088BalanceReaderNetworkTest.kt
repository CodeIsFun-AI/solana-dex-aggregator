package dexagg.solana.indexer.qa088

// QA acceptance tests for SOLANADEXA-88: the balance reader takes its vault authorities from the network it is
// given (architecture.md 7.5, 13.2). The reader has no HTTP API, so QA drives its public contract and watches the
// RPC calls it sends to the fake RPC server. Every test name starts with its scenario ID.

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.ProgramIds
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapters
import dexagg.solana.indexer.balance.BalanceReader
import dexagg.solana.indexer.balance.FirstPassListener
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

class Qa088BalanceReaderNetworkTest {
    private val clock: Clock = FixedClock(Instant.parse("2026-11-25T10:00:00Z"))

    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
    }

    @AfterEach
    fun tearDown() {
        client.close()
        server.stop()
    }

    /**
     * Runs the first pass of a reader for [network] and returns the owners of its `getTokenAccountsByOwner` calls.
     */
    private fun scanOwners(network: Network): Set<String> {
        val data = ByteArray(82)
        data[44] = 9
        data[45] = 1
        server.putAccount(
            FakeAccount(BalanceReader.WRAPPED_SOL.toBase58(), ProgramIds.SPL_TOKEN.toBase58(), 1, false, data),
        )

        val recording = RecordingRpc(client)
        val registry = PoolRegistry()
        val saver = Saver(registry, InMemoryIndexStore(), clock)
        val tokenData = TokenData(saver, clock)
        val queue = ReadQueue(recording, clock)
        queue.start()
        val runner =
            PriceRunner(
                registry,
                saver,
                clock,
                emptySet(),
                BigDecimal("10000"),
                Duration.ofSeconds(60),
                tokenData,
            )
        val reader =
            BalanceReader(
                recording,
                registry,
                queue,
                runner,
                tokenData,
                saver,
                clock,
                DexAdapters.of(network),
                emptyList(),
                Duration.ofHours(24),
                Duration.ofSeconds(60),
                Duration.ofMillis(100),
                FirstPassListener.NONE,
                network,
            )
        try {
            reader.runFirstPass()
        } finally {
            reader.stop()
            runner.stop()
            queue.stop()
            saver.stop()
        }
        return recording.owners.toSet()
    }

    @Test
    fun `Q-088-14 13_2 the balance reader of mainnet scans the mainnet vault authorities`() {
        val mainnet = NetworkAddresses.of(Network.MAINNET)
        assertEquals(
            setOf(mainnet.raydiumAmmVaultAuthority.toBase58(), mainnet.raydiumCpmmVaultAuthority.toBase58()),
            scanOwners(Network.MAINNET),
            "13.2: a mainnet reader must ask the mainnet AMM v4 and CPMM vault authorities.",
        )
    }

    @Test
    fun `Q-088-15 13_2 the balance reader of devnet scans the devnet vault authorities`() {
        val devnet = NetworkAddresses.of(Network.DEVNET)
        assertEquals(
            setOf(devnet.raydiumAmmVaultAuthority.toBase58(), devnet.raydiumCpmmVaultAuthority.toBase58()),
            scanOwners(Network.DEVNET),
            "13.2: a devnet reader must ask the devnet AMM v4 and CPMM vault authorities, not the mainnet ones.",
        )
    }

    /** A reader that records the owners of its token-account calls and forwards everything else. */
    private class RecordingRpc(
        private val inner: SolanaRpc,
    ) : SolanaRpc by inner {
        val owners = CopyOnWriteArrayList<String>()

        override fun getTokenAccountsByOwner(
            owner: String,
            mint: String,
            dataSlice: DataSlice?,
            consumer: ScanConsumer,
        ): Long {
            owners.add(owner)
            return inner.getTokenAccountsByOwner(owner, mint, dataSlice, consumer)
        }

        override fun getMultipleAccounts(
            addresses: List<String>,
            dataSlice: DataSlice?,
        ): MultipleAccountsResult = inner.getMultipleAccounts(addresses, dataSlice)
    }

    private class FixedClock(
        private val time: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = time
    }
}