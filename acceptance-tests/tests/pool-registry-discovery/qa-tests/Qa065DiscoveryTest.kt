package dexagg.solana.indexer.qa065

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
import dexagg.solana.indexer.discovery.DiscoveryService
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.IndexStoreException
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dexagg.solana.dex.keys.Network

/** QA acceptance tests of SOLANADEXA-65. Scenario IDs Q-065-n are the first word of each test name. */
class Qa065DiscoveryTest {
    private val adapters: List<DexAdapter> =
        listOf(RaydiumAmmAdapter(Network.MAINNET), RaydiumCpmmAdapter(Network.MAINNET), RaydiumClmmAdapter(Network.MAINNET), OrcaWhirlpoolsAdapter(Network.MAINNET), MeteoraDlmmAdapter(Network.MAINNET))
    private val now = Instant.parse("2026-11-03T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var store: InMemoryIndexStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private val listened = CopyOnWriteArrayList<PoolKeys>()
    private val services = mutableListOf<DiscoveryService>()

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        store = InMemoryIndexStore()
        registry = PoolRegistry()
        // Discovery only notes changes to the saver now (architecture.md 7.10, ADR-019); the tests flush before reading.
        saver = Saver(registry, store, clock, Duration.ofMillis(50))
    }

    @AfterEach
    fun tearDown() {
        services.forEach { it.stop() }
        saver.close()
        client.close()
        server.stop()
    }

    private fun service(
        rpc: SolanaRpc = client,
        interval: Duration = Duration.ofHours(6),
        retryDelay: Duration = Duration.ofMinutes(1),
    ) = DiscoveryService(rpc, adapters, registry, store, saver, clock, interval, { listened.addAll(it) }, retryDelay).also { services.add(it) }

    private fun key(seed: Long): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        java.util.Random(seed).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    private fun account(
        adapter: DexAdapter,
        seed: Long,
    ): FakeAccount {
        val d = adapter.discovery
        val data = ByteArray(d.dataSize)
        java.util.Random(seed).nextBytes(data)
        d.typeTag?.copyInto(data)
        return FakeAccount(key(seed * 7 + 1).toBase58(), adapter.programId.toBase58(), 1, false, data)
    }

    private fun keysOf(
        adapter: DexAdapter,
        acc: FakeAccount,
    ): PoolKeys {
        val d = adapter.discovery
        val slice = acc.data.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)
        return assertNotNull(adapter.decodeKeys(Pubkey.fromBase58(acc.pubkey), slice))
    }

    private fun putPools(perDex: Int): Map<DexAdapter, List<FakeAccount>> =
        adapters.withIndex().associate { (i, a) ->
            a to (1..perDex).map { n -> account(a, 10_000L * (i + 1) + n).also { server.putAccount(it) } }
        }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(5)
        }
    }

    private class FlakyRpc(
        private val inner: SolanaRpc,
    ) : SolanaRpc by inner {
        @Volatile var failProgram: String? = null

        override fun getProgramAccounts(
            programId: String,
            filters: List<AccountFilter>,
            dataSlice: DataSlice?,
            consumer: ScanConsumer,
        ): Long {
            if (programId == failProgram) throw IllegalStateException("scan broke")
            return inner.getProgramAccounts(programId, filters, dataSlice, consumer)
        }
    }

    private fun storedAddresses(): Set<Pubkey> {
        // A note only waits: flush writes it before the store is read (architecture.md 7.10, ADR-019).
        assertTrue(saver.flush(), "the waiting changes were not written to the store")
        val set = HashSet<Pubkey>()
        store.loadPools { set.add(it.address) }
        return set
    }

    @Test
    fun `Q-065-1 F-11 AC 1 pools of all five DEXes are in the registry and the saved data`() {
        val pools = putPools(4)
        val result = service().runRound()
        assertEquals(20, result.newPools)
        assertTrue(result.failedDexes.isEmpty())
        assertEquals(20, registry.size)
        for ((adapter, accounts) in pools) {
            for (acc in accounts) {
                val expected = keysOf(adapter, acc)
                val found = assertNotNull(registry.get(expected.address))
                assertEquals(expected.dex, found.dex)
                assertEquals(expected.mintA, found.mintA)
                assertEquals(expected.mintB, found.mintB)
                assertEquals(expected.vaultA, found.vaultA)
                assertEquals(expected.vaultB, found.vaultB)
                assertTrue(registry.poolsOfMint(expected.mintA).any { it.address == expected.address })
                assertTrue(registry.poolsOfMint(expected.mintB).any { it.address == expected.address })
            }
        }
        assertEquals(20, storedAddresses().size)
        assertEquals(adapters.map { it.dexName }.toSet(), mutableSetOf<String>().also { s -> registry.forEach { s.add(it.dex) } })
        assertEquals(20, listened.size)
    }

    @Test
    fun `Q-065-2 F-11 AC 4 a new pool on the fake server is in the registry after the stream event`() {
        putPools(1)
        val svc = service()
        svc.runRound()
        listened.clear()
        val adapter = adapters[2]
        val fresh = account(adapter, 777_001)
        server.putAccount(fresh)
        val acc = Account(fresh.owner, fresh.lamports, false, fresh.data)
        assertTrue(svc.addFromStream(fresh.pubkey, acc))
        val keys = keysOf(adapter, fresh)
        assertNotNull(registry.get(keys.address))
        assertTrue(storedAddresses().contains(keys.address))
        assertEquals(listOf(keys.address), listened.map { it.address })
        // The same event again changes nothing.
        assertFalse(svc.addFromStream(fresh.pubkey, acc))
        assertEquals(6, registry.size)
        assertEquals(1, listened.size)
    }

    @Test
    fun `Q-065-3 F-11 AC 4 a new pool that the stream lost is in the registry after the next scan`() {
        putPools(2)
        val svc = service()
        svc.runRound()
        listened.clear()
        val fresh = account(adapters[4], 777_002)
        server.putAccount(fresh)
        assertNull(registry.get(Pubkey.fromBase58(fresh.pubkey)))
        val result = svc.runRound()
        assertEquals(1, result.newPools)
        assertNotNull(registry.get(Pubkey.fromBase58(fresh.pubkey)))
        assertTrue(storedAddresses().contains(Pubkey.fromBase58(fresh.pubkey)))
        assertEquals(1, listened.size)
        assertEquals(11, registry.size)
    }

    @Test
    fun `Q-065-4 F-11 AC 11 discovery makes only getProgramAccounts calls, one per DEX per round`() {
        putPools(2)
        server.resetRequestCounts()
        val svc = service()
        svc.runRound()
        assertEquals(mapOf("getProgramAccounts" to 5L), server.requestCounts())
        svc.runRound()
        assertEquals(mapOf("getProgramAccounts" to 10L), server.requestCounts())
    }

    @Test
    fun `Q-065-5 Technical 1500000 entries stay under 500 MB`() {
        val reg = PoolRegistry()
        val dexNames = adapters.map { it.dexName }
        val mints = Array(300_000) { key(5_000_000L + it) }
        val rnd = java.util.Random(42)
        System.gc()
        val before = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val count = 1_500_000
        for (i in 0 until count) {
            val added =
                reg.add(
                    PoolKeys(
                        key(100_000_000L + i),
                        dexNames[i % 5],
                        mints[rnd.nextInt(mints.size)],
                        mints[rnd.nextInt(mints.size)],
                        key(300_000_000L + i),
                        key(600_000_000L + i),
                    ),
                )
            assertTrue(added)
        }
        System.gc()
        System.gc()
        val after = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val used = after - before
        assertEquals(count, reg.size)
        assertNotNull(reg.get(key(100_000_000L + 777)))
        println("QA065 registry heap bytes: $used, estimate: ${reg.estimatedBytes()}")
        assertTrue(used < 500L * 1024 * 1024, "registry used $used bytes")
        assertTrue(reg.estimatedBytes() < 500L * 1024 * 1024)
    }

    @Test
    fun `Q-065-6 Technical a failed scan removes nothing when the provider is down`() {
        putPools(3)
        val svc = service()
        svc.runRound()
        assertEquals(15, registry.size)
        server.mode = FakeRpcMode.DOWN
        val result = svc.runRound()
        assertEquals(0, result.removedPools)
        assertEquals(5, result.failedDexes.size)
        assertEquals(15, registry.size)
        assertEquals(15, storedAddresses().size)
    }

    @Test
    fun `Q-065-7 a pool seen in no scan is removed when all five scans worked`() {
        val pools = putPools(3)
        val svc = service()
        svc.runRound()
        val gone = pools.getValue(adapters[1])[0]
        server.removeAccount(gone.pubkey)
        val result = svc.runRound()
        assertEquals(1, result.removedPools)
        val address = Pubkey.fromBase58(gone.pubkey)
        assertNull(registry.get(address))
        assertFalse(storedAddresses().contains(address))
        assertEquals(14, registry.size)
        assertEquals(14, storedAddresses().size)
    }

    @Test
    fun `Q-065-8 a pool is not removed while one DEX scan failed, and the failed DEX is scanned again later`() {
        val pools = putPools(3)
        val flaky = FlakyRpc(client)
        val svc = service(rpc = flaky)
        svc.runRound()
        val gone = pools.getValue(adapters[0])[0]
        server.removeAccount(gone.pubkey)
        flaky.failProgram = adapters[3].programId.toBase58()
        server.resetRequestCounts()
        val result = svc.runRound()
        assertEquals(0, result.removedPools)
        assertEquals(listOf(adapters[3].dexName), result.failedDexes)
        assertNotNull(registry.get(Pubkey.fromBase58(gone.pubkey)))
        assertEquals(15, registry.size)
        // Retry: the DEX works again. Only that DEX is scanned, and now the removal runs.
        flaky.failProgram = null
        server.resetRequestCounts()
        val retry = svc.retryFailed()
        assertTrue(retry.failedDexes.isEmpty())
        assertEquals(1L, server.requestCount("getProgramAccounts"))
        assertEquals(1, retry.removedPools)
        assertNull(registry.get(Pubkey.fromBase58(gone.pubkey)))
        assertEquals(14, registry.size)
    }

    @Test
    fun `Q-065-9 last_discovery_at is saved after a complete round, and not after a failed one`() {
        putPools(1)
        val svc = service()
        assertNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        server.mode = FakeRpcMode.DOWN
        svc.runRound()
        assertNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        server.mode = FakeRpcMode.UP
        svc.retryFailed()
        assertTrue(saver.flush())
        assertEquals(now, Instant.parse(assertNotNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))))
    }

    @Test
    fun `Q-065-10 a pool seen in every one of 600 rounds is never removed`() {
        putPools(1)
        val svc = service()
        for (round in 1..600) {
            val r = svc.runRound()
            assertEquals(0, r.removedPools, "round $round")
            assertEquals(5, registry.size, "round $round")
        }
        assertEquals(5, storedAddresses().size)
    }

    @Test
    fun `Q-065-11 the registry gives lookups by address and by mint, also after a removal, and is safe for many threads`() {
        val reg = PoolRegistry()
        val shared = key(1)
        val pool = Executors.newFixedThreadPool(8)
        val total = 8 * 2_000
        val tasks =
            (0 until 8).map { t ->
                pool.submit {
                    for (i in 0 until 2_000) {
                        val n = 1_000L + t * 2_000 + i
                        reg.add(PoolKeys(key(n), "DEX", shared, key(n + 50_000), key(n + 100_000), key(n + 150_000)))
                        reg.poolsOfMint(shared)
                        reg.contains(key(n))
                    }
                }
            }
        tasks.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(total, reg.size)
        assertEquals(total, reg.poolsOfMint(shared).size)
        assertEquals(1, reg.poolsOfMint(key(1_000L + 50_000)).size)
        assertTrue(reg.remove(key(1_000)))
        assertNull(reg.get(key(1_000)))
        assertEquals(total - 1, reg.poolsOfMint(shared).size)
        assertTrue(reg.poolsOfMint(key(999_999_999)).isEmpty())
        assertFalse(reg.add(PoolKeys(key(1_001), "DEX", shared, key(2), key(3), key(4))))
        assertEquals(total - 1, reg.size)
    }

    @Test
    fun `Q-065-12 the new pool hook gets each new pool once, and no pool known before`() {
        putPools(2)
        val svc = service()
        svc.runRound()
        assertEquals(10, listened.size)
        assertEquals(10, listened.map { it.address }.toSet().size)
        listened.clear()
        svc.runRound()
        assertTrue(listened.isEmpty())
    }

    @Test
    fun `Q-065-13 the stream does not add an account that decodePool refuses`() {
        val svc = service()
        val data = ByteArray(752)
        val owner = RaydiumAmmAdapter(Network.MAINNET).programId.toBase58()
        assertFalse(svc.addFromStream(key(1).toBase58(), Account(key(2).toBase58(), 1, false, data)))
        assertFalse(svc.addFromStream(key(3).toBase58(), Account(owner, 1, false, ByteArray(10))))
        assertFalse(svc.addFromStream("not-a-key", Account(owner, 1, false, data)))
        assertEquals(0, registry.size)
        assertTrue(listened.isEmpty())
        assertTrue(storedAddresses().isEmpty())
    }

    @Test
    fun `Q-065-14 start runs rounds on its own, scans a failed DEX again after the retry delay, and runs every interval`() {
        putPools(2)
        val flaky = FlakyRpc(client)
        flaky.failProgram = adapters[1].programId.toBase58()
        val svc = service(rpc = flaky, interval = Duration.ofMillis(200), retryDelay = Duration.ofMillis(100))
        saver.start()
        svc.start()
        waitFor("8 pools from the four working DEXes") { registry.size == 8 }
        assertNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        flaky.failProgram = null
        waitFor("the failed DEX is scanned again") { registry.size == 10 }
        waitFor("last_discovery_at saved") { store.getState(IndexStateKeys.LAST_DISCOVERY_AT) != null }
        // A later round runs by itself.
        val fresh = account(adapters[0], 777_003)
        server.putAccount(fresh)
        waitFor("a later round adds the new pool") { registry.contains(Pubkey.fromBase58(fresh.pubkey)) }
        svc.stop()
        saver.stop()
    }

    @Test
    fun `Q-065-15 a save error does not stop discovery and the waiting pools are saved by a later write`() {
        putPools(2)
        val svc = service()
        svc.runRound()
        store.failWith = IndexStoreException("db down")
        assertFalse(saver.flush())
        // Discovery goes on while the store fails: a new pool is still found and waits to be saved.
        server.putAccount(account(adapters[0], 777_004))
        val result = svc.runRound()
        assertEquals(1, result.newPools)
        assertEquals(11, registry.size)
        // The store works again: the next write saves every waiting pool, with no new pool needed.
        store.failWith = null
        assertTrue(saver.flush())
        assertEquals(11, storedAddresses().size)
    }
}
