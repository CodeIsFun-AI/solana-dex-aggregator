package dexagg.solana.indexer.discovery

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.raydium.amm.RaydiumAmmAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmAdapter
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Integration tests of discovery (SOLANADEXA-65) with the fake RPC server and the in-memory [IndexStore]. */
class DiscoveryServiceIntegrationTest {
    private val amm = RaydiumAmmAdapter(Network.MAINNET)
    private val cpmm = RaydiumCpmmAdapter(Network.MAINNET)
    private val clmm = RaydiumClmmAdapter(Network.MAINNET)
    private val orca = OrcaWhirlpoolsAdapter(Network.MAINNET)
    private val dlmm = MeteoraDlmmAdapter(Network.MAINNET)
    private val adapters: List<DexAdapter> =
        listOf(
            amm,
            cpmm,
            clmm,
            orca,
            dlmm,
        )
    private val now = Instant.parse("2026-11-03T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var store: InMemoryIndexStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private val listened = CopyOnWriteArrayList<PoolKeys>()
    private val services = mutableListOf<DiscoveryService>()
    private val savers = mutableListOf<Saver>()

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        store = InMemoryIndexStore()
        registry = PoolRegistry()
    }

    @AfterEach
    fun tearDown() {
        services.forEach { it.stop() }
        savers.forEach { it.stop() }
        client.close()
        server.stop()
    }

    private fun service(
        rpc: SolanaRpc = client,
        interval: Duration = Duration.ofHours(6),
        retryDelay: Duration = Duration.ofMinutes(1),
    ): DiscoveryService {
        saver = Saver(registry, store, clock).also { savers.add(it) }
        return DiscoveryService(rpc, adapters, registry, store, saver, clock, interval, { listened.addAll(it) }, retryDelay)
            .also { services.add(it) }
    }

    private fun address(
        seed: Int,
        part: Int,
    ): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        java.util.Random(seed * 100L + part).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    /** A pool account of the DEX that the DEX filter accepts: right owner, size, and type tag; random keys in the slice. */
    private fun poolAccount(
        adapter: DexAdapter,
        seed: Int,
    ): FakeAccount {
        val d = adapter.discovery
        val data = ByteArray(d.dataSize)
        java.util.Random(seed.toLong()).nextBytes(data)
        d.typeTag?.copyInto(data)
        return FakeAccount(address(seed, 0).toBase58(), adapter.programId.toBase58(), 1, false, data)
    }

    private fun keysOf(
        adapter: DexAdapter,
        account: FakeAccount,
    ): PoolKeys {
        val d = adapter.discovery
        val slice = account.data.copyOfRange(d.sliceOffset, d.sliceOffset + d.sliceLength)
        return assertNotNull(adapter.decodeKeys(Pubkey.fromBase58(account.pubkey), slice))
    }

    /** Puts [perDex] pools of every DEX on the fake server. Pool seeds are `1000 * dexIndex + n`. */
    private fun putPools(perDex: Int): Map<DexAdapter, List<FakeAccount>> =
        adapters.withIndex().associate { (i, adapter) ->
            adapter to (1..perDex).map { n -> poolAccount(adapter, 1000 * (i + 1) + n).also { server.putAccount(it) } }
        }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.onSpinWait()
            Thread.sleep(5)
        }
    }

    /** An RPC that fails the scan of the given program, and passes every other call to the fake server. */
    private class FlakyRpc(
        private val inner: SolanaRpc,
    ) : SolanaRpc by inner {
        @Volatile
        var failProgram: String? = null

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

    @Test
    fun `F-11 AC 1 pools of all five DEXes are in the registry and in the saved data`() {
        val pools = putPools(3)
        // Noise: same program, wrong size; right size, wrong type tag. Neither is a pool.
        server.putAccount(FakeAccount(address(1, 9).toBase58(), cpmm.programId.toBase58(), 1, false, ByteArray(100)))
        server.putAccount(
            FakeAccount(address(2, 9).toBase58(), cpmm.programId.toBase58(), 1, false, ByteArray(cpmm.discovery.dataSize)),
        )

        val result = service().runRound()

        assertEquals(DiscoveryResult(15, 0, emptyList()), result)
        assertEquals(15, registry.size)
        for ((adapter, accounts) in pools) {
            accounts.forEach { account ->
                val expected = keysOf(adapter, account)
                assertEquals(expected, registry.get(expected.address)!!.keys(), adapter.dexName)
                assertEquals(adapter.dexName, expected.dex)
            }
        }
        assertEquals(adapters.map { it.dexName }.toSet(), mutableSetOf<String>().also { s -> registry.forEach { s.add(it.dex) } })
        assertTrue(saver.flush())
        val saved = mutableListOf<dexagg.solana.indexer.store.StoredPool>()
        store.loadPools { saved.add(it) }
        assertEquals(15, saved.size)
        assertTrue(saved.none { it.indexed })
        assertEquals(15, listened.size)
        assertEquals(registry.get(listened[0].address)!!.keys(), listened[0])
    }

    @Test
    fun `lookup by mint works for discovered pools`() {
        val pools = putPools(2)
        service().runRound()
        val keys = keysOf(amm, pools.getValue(amm)[0])
        assertTrue(registry.poolsOfMint(keys.mintA).any { it.address == keys.address })
        assertTrue(registry.poolsOfMint(keys.mintB).any { it.address == keys.address })
    }

    @Test
    fun `F-11 AC 11 discovery makes only getProgramAccounts calls, one for each DEX`() {
        putPools(2)
        service().runRound()
        assertEquals(mapOf("getProgramAccounts" to 5L), server.requestCounts())
    }

    @Test
    fun `last_discovery_at is saved when all scans are complete`() {
        putPools(1)
        assertNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        service().runRound()
        assertTrue(saver.flush())
        assertEquals(now.toString(), store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
    }

    @Test
    fun `F-11 AC 4 a new pool seen on the stream is in the registry, saved, and given to the check hook`() {
        putPools(1)
        val service = service()
        service.runRound()
        listened.clear()

        val data = ByteArray(752)
        data[0] = 6 // status SwapOnly: decodePool accepts it
        java.util
            .Random(7)
            .nextBytes(data.copyOfRange(336, 464))
            .also { }
        val random = ByteArray(128).also { java.util.Random(7).nextBytes(it) }
        random.copyInto(data, 336)
        val newAddress = address(77, 0)
        val account = Account(amm.programId.toBase58(), 1, false, data)

        assertTrue(service.addFromStream(newAddress.toBase58(), account))

        val found = assertNotNull(registry.get(newAddress))
        assertEquals(amm.dexName, found.dex)
        assertEquals(listOf(found.keys()), listened.toList())
        assertTrue(saver.flush())
        val saved = mutableListOf<dexagg.solana.indexer.store.StoredPool>()
        store.loadPools { saved.add(it) }
        assertTrue(saved.any { it.address == newAddress })
        // The same pool again is not new.
        assertFalse(service.addFromStream(newAddress.toBase58(), account))
        assertEquals(1, listened.size)
    }

    @Test
    fun `stream accounts that are not pools of a DEX are not added`() {
        val service = service()
        val data = ByteArray(752).also { it[0] = 6 }
        // Wrong owner.
        assertFalse(service.addFromStream(address(1, 0).toBase58(), Account(address(5, 5).toBase58(), 1, false, data)))
        // Right owner, wrong size.
        assertFalse(
            service.addFromStream(
                address(2, 0).toBase58(),
                Account(amm.programId.toBase58(), 1, false, ByteArray(10)),
            ),
        )
        // Right owner and size, status that cannot swap (0).
        assertFalse(
            service.addFromStream(
                address(3, 0).toBase58(),
                Account(amm.programId.toBase58(), 1, false, ByteArray(752)),
            ),
        )
        // Address that is not a key.
        assertFalse(service.addFromStream("not-a-key", Account(amm.programId.toBase58(), 1, false, data)))
        assertEquals(0, registry.size)
        assertTrue(listened.isEmpty())
    }

    @Test
    fun `F-11 AC 4 a new pool that the stream lost is in the registry after the next scan`() {
        putPools(2)
        val service = service()
        service.runRound()
        assertEquals(10, registry.size)

        val lost = poolAccount(clmm, 5555).also { server.putAccount(it) }
        val result = service.runRound()

        assertEquals(1, result.newPools)
        assertEquals(11, registry.size)
        assertTrue(registry.contains(Pubkey.fromBase58(lost.pubkey)))
        assertTrue(listened.any { it.address.toBase58() == lost.pubkey })
    }

    @Test
    fun `a pool seen in no scan is removed when all five scans worked`() {
        val pools = putPools(2)
        val service = service()
        service.runRound()
        val gone = pools.getValue(cpmm)[0]
        server.removeAccount(gone.pubkey)

        val result = service.runRound()

        assertEquals(DiscoveryResult(0, 1, emptyList()), result)
        assertEquals(9, registry.size)
        assertFalse(registry.contains(Pubkey.fromBase58(gone.pubkey)))
        assertTrue(saver.flush())
        val saved = mutableListOf<dexagg.solana.indexer.store.StoredPool>()
        store.loadPools { saved.add(it) }
        assertEquals(9, saved.size)
        assertTrue(saved.none { it.address.toBase58() == gone.pubkey })
    }

    @Test
    fun `a failed scan removes nothing, and the retry of that DEX finishes the round`() {
        val pools = putPools(2)
        val flaky = FlakyRpc(client)
        val service = service(flaky)
        service.runRound()
        assertTrue(saver.flush())
        val goneCpmm = pools.getValue(cpmm)[0]
        server.removeAccount(goneCpmm.pubkey)
        val lastBefore = store.getState(IndexStateKeys.LAST_DISCOVERY_AT)
        val orcaProgram = orca.programId.toBase58()
        flaky.failProgram = orcaProgram
        server.resetRequestCounts()

        val failed = service.runRound()

        assertEquals(listOf(orca.dexName), failed.failedDexes)
        assertEquals(0, failed.removedPools)
        assertEquals(10, registry.size)
        assertTrue(saver.flush())
        assertEquals(10, mutableListOf<Any>().also { l -> store.loadPools { l.add(it) } }.size)
        assertEquals(4L, server.requestCount("getProgramAccounts"))

        flaky.failProgram = null
        server.resetRequestCounts()
        val retried = service.retryFailed()

        assertEquals(DiscoveryResult(0, 1, emptyList()), retried)
        assertEquals(1L, server.requestCount("getProgramAccounts"))
        assertEquals(9, registry.size)
        assertFalse(registry.contains(Pubkey.fromBase58(goneCpmm.pubkey)))
        assertTrue(saver.flush())
        assertNotNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
        assertEquals(lastBefore, store.getState(IndexStateKeys.LAST_DISCOVERY_AT)) // fixed clock: same text
    }

    @Test
    fun `a scan that fails at the provider (HTTP 503) removes nothing and reports every DEX`() {
        val pools = putPools(2)
        val service = service()
        service.runRound()
        server.removeAccount(pools.getValue(amm)[0].pubkey)
        server.mode = FakeRpcMode.DOWN

        val result = service.runRound()

        assertEquals(adapters.map { it.dexName }, result.failedDexes)
        assertEquals(10, registry.size)
        assertEquals(0, result.removedPools)
        // Nothing to repeat is left after the retry works.
        server.mode = FakeRpcMode.UP
        assertEquals(DiscoveryResult(0, 1, emptyList()), service.retryFailed())
        assertEquals(9, registry.size)
    }

    @Test
    fun `retryFailed does nothing when no scan is to be repeated`() {
        putPools(1)
        val service = service()
        service.runRound()
        server.resetRequestCounts()
        assertEquals(DiscoveryResult(0, 0, emptyList()), service.retryFailed())
        assertEquals(0L, server.requestCount("getProgramAccounts"))
    }

    /** A scan that restarts (the provider pool changed the provider) forgets what it had seen. */
    @Test
    fun `a restarted scan forgets the pools it saw before the restart`() {
        fun sliceOf(seed: Int) = ByteArray(128).also { java.util.Random(seed.toLong()).nextBytes(it) }
        val poolA = address(1, 0)
        val poolB = address(2, 0)
        var attempt = 0
        val scripted =
            object : SolanaRpc by client {
                override fun getProgramAccounts(
                    programId: String,
                    filters: List<AccountFilter>,
                    dataSlice: DataSlice?,
                    consumer: ScanConsumer,
                ): Long {
                    if (programId != amm.programId.toBase58()) return 1
                    val owner = amm.programId.toBase58()
                    attempt++
                    if (attempt == 1) {
                        consumer.onAccount(poolA.toBase58(), Account(owner, 1, false, sliceOf(1)))
                        consumer.onAccount(poolB.toBase58(), Account(owner, 1, false, sliceOf(2)))
                    } else {
                        consumer.onAccount(poolA.toBase58(), Account(owner, 1, false, sliceOf(1)))
                        consumer.onRestart()
                        consumer.onAccount(poolA.toBase58(), Account(owner, 1, false, sliceOf(1)))
                    }
                    return 1
                }
            }
        val localSaver = Saver(registry, store, clock).also { savers.add(it) }
        val service = DiscoveryService(scripted, listOf(amm), registry, store, localSaver, clock, Duration.ofHours(6))
        service.runRound()
        assertEquals(2, registry.size)

        val second = service.runRound()

        // Pool B was not seen after the restart, so it is removed; pool A, seen again, stays.
        assertEquals(1, second.removedPools)
        assertTrue(registry.contains(poolA))
        assertFalse(registry.contains(poolB))
    }

    /** QA notice tech-lead-qa 025: a pool found while the store fails is saved by the next write, with no new pool. */
    @Test
    fun `QA 025 a pool found while the store fails is saved by the next write once the store works`() {
        putPools(2)
        val service = service()
        store.failWith = IndexStoreException("database down")

        val result = service.runRound()

        assertEquals(10, result.newPools)
        assertEquals(10, registry.size)
        assertFalse(saver.flush())
        store.failWith = null
        assertTrue(mutableListOf<Any>().also { l -> store.loadPools { l.add(it) } }.isEmpty())

        // The store works again. No new pool comes, and no other change: the next write saves what waits.
        assertTrue(saver.writeNow())
        val saved = mutableListOf<dexagg.solana.indexer.store.StoredPool>()
        store.loadPools { saved.add(it) }
        assertEquals(10, saved.size)
        assertEquals(now.toString(), store.getState(IndexStateKeys.LAST_DISCOVERY_AT))
    }

    @Test
    fun `start runs a round on its own thread, and a failed DEX is scanned again after the retry delay`() {
        putPools(2)
        val flaky = FlakyRpc(client)
        flaky.failProgram = amm.programId.toBase58()
        val service = service(flaky, retryDelay = Duration.ofMillis(20))

        service.start()
        waitFor("four DEXes in the registry") { registry.size == 8 }
        assertTrue(saver.flush())
        assertNull(store.getState(IndexStateKeys.LAST_DISCOVERY_AT))

        flaky.failProgram = null
        waitFor("the retry to finish the round") {
            saver.flush()
            store.getState(IndexStateKeys.LAST_DISCOVERY_AT) != null
        }
        service.stop()
    }

    @Test
    fun `start runs the next round after the discovery interval`() {
        putPools(1)
        val service = service(interval = Duration.ofMillis(30))
        service.start()
        waitFor("a first round") { registry.size == 5 }
        val extra = poolAccount(amm, 6666).also { server.putAccount(it) }
        waitFor("a later round") { registry.contains(Pubkey.fromBase58(extra.pubkey)) }
        service.stop()
    }

    @Test
    fun `stop ends the schedule`() {
        putPools(1)
        val service = service(interval = Duration.ofMillis(20))
        service.start()
        waitFor("a round") { server.requestCount("getProgramAccounts") >= 5 }
        service.stop()
        val after = server.requestCount("getProgramAccounts")
        // stop() waits for the thread, so no scan runs after it returns.
        assertEquals(after, server.requestCount("getProgramAccounts"))
    }
}
