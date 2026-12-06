package dexagg.solana.indexer.qa110

// QA acceptance tests for SOLANADEXA-110: a restart sends no "New price" read for the tokens its step-3 price run
// priced (architecture.md 7.5 "New price", 7.8 restart step 3, 7.9; ADR-025). The indexer and the price runner have
// no HTTP API, so QA keeps these Kotlin tests in acceptance-tests/ and the spec
// `solanadexa-110-restart-price-reads.spec.ts` copies this file into a clean clone of the commit under test and runs it
// with Gradle. The clone is thrown away.
//
// The tests use the parts' outside contracts: Indexer.start()/stop(), the fake RPC server (HTTP), the saved data of
// the IndexStore, the published MarketStore snapshots, and the public PriceRunner (runOnce, runOnceAtRestartStep3,
// pricedTokens). No mainnet and no stream change of the pools that hold the tested tokens. Every test name starts with
// its scenario ID, Q-110-n.

import dexagg.core.market.MarketStore
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.indexer.Indexer
import dexagg.solana.indexer.IndexerSettings
import dexagg.solana.indexer.indexed.FakeDexAdapter
import dexagg.solana.indexer.price.MintDecimals
import dexagg.solana.indexer.price.PriceRoundSummary
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.LiveStreamSession
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.PoolChangeStream
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import dexagg.solana.dex.keys.Network

/** A clock the test moves by hand (technical-standards 8). */
private class MovableClock(
    start: Instant,
) : Clock() {
    @Volatile var now: Instant = start

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now
}

/** An RPC that records every `getMultipleAccounts` call, in order, with its addresses, slice, and whether it holds the Clock sysvar. */
private class RecordingRpc(
    private val inner: SolanaRpc,
    private val clock: Clock,
) : SolanaRpc by inner {
    class Call(
        val addresses: List<String>,
        val slice: DataSlice?,
        val at: Instant,
    ) {
        val hasClock: Boolean get() = CLOCK in addresses
    }

    val calls = CopyOnWriteArrayList<Call>()

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        calls.add(Call(addresses, dataSlice, clock.instant()))
        return inner.getMultipleAccounts(addresses, dataSlice)
    }

    companion object {
        const val CLOCK = "SysvarC1ock11111111111111111111111111111111"
    }
}

/**
 * An RPC that holds every `getMultipleAccounts` call that names [address] until the test lets it go. The test uses it
 * as a fence: when the held call arrives, every work item the read queue had queued before it has gone out.
 */
private class HeldReadRpc(
    private val inner: SolanaRpc,
    private val address: Pubkey,
) : SolanaRpc by inner {
    /** Opened when a call that names [address] waits. */
    val arrived = CountDownLatch(1)

    /** The test opens this to let the held call go. */
    val release = CountDownLatch(1)

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        if (address.toBase58() in addresses) {
            arrived.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        return inner.getMultipleAccounts(addresses, dataSlice)
    }
}

/** A stream that returns no live session and starts nothing. It can wait at start(), so the test controls restart step 4. */
private class FakeStream(
    private val onStart: () -> Unit = {},
) : PoolChangeStream {
    override fun start() = onStart()

    override fun status(now: Instant): List<LiveStreamSession> = emptyList()

    override fun close() {}
}

class Qa110RestartPriceReadsTest {
    private val now = Instant.parse("2026-11-24T10:00:00Z")
    private val clock = MovableClock(now)
    private val slot = 1_000L
    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var adapter: FakeDexAdapter
    private lateinit var marketStore: MarketStore
    private var next = 1L
    private var indexer: Indexer? = null
    private val savers = ArrayList<Saver>()

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        server.slot = slot
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        recording = RecordingRpc(client, clock)
        adapter = FakeDexAdapter()
        marketStore = MarketStore()
        putClock()
    }

    @AfterEach
    fun tearDown() {
        indexer?.stop()
        savers.forEach { it.close() }
        client.close()
        server.stop()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q-110-1: SOLANADEXA-11 AC 4 and AC 9, and the task's token-X criterion.
    // ---------------------------------------------------------------------------------------------------------------

    // Q-110-1: A restart with token X priced only through a saved source pool sends no priority-3 "New price" read of
    // an X vault, through at least two later price runs. The test makes no stream change of the pools that hold X.
    @Test
    fun `Q-110-1 a restart step 3 sends no new price read for the token it priced from saved data`() {
        val anchor = mint(6)
        val x = mint(9)
        val y = mint(9)
        val source = newPool(anchor, x)
        val indexed = newPool(x, anchor)
        // A second pool whose token Y has no price and no spot price. Its pool account is read as a source candidate
        // (7.5), so it is a fence: it is queued after any "New price" read of X would be.
        val candidate = newPool(anchor, y)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 0L)
        putPoolAccount(source, marker = 1)
        putVaultAmount(indexed.vaultA, 222L)
        putVaultAmount(indexed.vaultB, 20_000_000_000L)
        putPoolAccount(indexed, marker = 1)
        putVaultAmount(candidate.vaultA, 2_000_000_000L)
        putVaultAmount(candidate.vaultB, 5L)
        putPoolAccount(candidate, marker = 2)

        val store = InMemoryIndexStore()
        seedRestart(
            store,
            source,
            anchor,
            x,
            BigInteger.valueOf(2_000_000_000L),
            null,
            indexed = false,
            spotPrice = PriceFraction(BigInteger.ONE, BigInteger.ONE),
        )
        seedRestart(store, indexed, x, anchor, BigInteger.valueOf(111L), BigInteger.valueOf(20_000_000_000L), indexed = true)
        seedRestart(store, candidate, anchor, y, BigInteger.valueOf(2_000_000_000L), BigInteger.valueOf(5L), indexed = false, spotPrice = null)
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString())

        val fence = HeldReadRpc(recording, candidate.address)
        val indexer =
            newIndexer(
                anchor = anchor,
                store = store,
                rpc = fence,
                priceInterval = Duration.ofMillis(20),
                // One worker sends one call at a time, in the queue's priority order.
                readConcurrency = 1,
            )
        indexer.start()

        waitFor("the restart step-3 run") { indexer.priceRunner.runCount >= 1 }
        assertTrue(indexer.priceRunner.pricedTokens().contains(x), "the step-3 run must price X from the saved data")
        // The candidate's call holds no data slice, so the balance reader queued it after a "New price" read (slice
        // 64..72). When it arrives, every priority-3 read that step 3 started has gone out.
        assertTrue(fence.arrived.await(30, TimeUnit.SECONDS), "the step-3 run's source candidate was not read")
        // Two later price runs pass (a short price-interval). X counts as priced before after step 3, so none of them
        // reads its vaults.
        waitFor("two price runs after step 3") { indexer.priceRunner.runCount >= 3 }

        // A "New price" read holds only the X vaults, without the Clock sysvar (7.5). The catch-up holds the Clock
        // sysvar, and the sweep (priority 5) reads the other priced vaults of the same pools in the same call.
        val xVaults = setOf(source.vaultB.toBase58(), indexed.vaultA.toBase58())
        val xOnlyReads = recording.calls.filter { !it.hasClock && it.slice != null && it.addresses.all { a -> a in xVaults } }
        assertTrue(
            xOnlyReads.isEmpty(),
            "a New price read of an X vault went out after restart step 3: ${xOnlyReads.map { it.addresses }}",
        )
        // The catch-up reads an X vault with the Clock sysvar, so the test tells it apart from a "New price" read.
        assertTrue(
            recording.calls.any { it.hasClock && it.addresses.any { a -> a in xVaults } },
            "the catch-up must read an X vault with the Clock sysvar, or the test cannot tell the reads apart",
        )
        fence.release.countDown()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q-110-2: the task's crash criterion (7.8; ADR-025).
    // ---------------------------------------------------------------------------------------------------------------

    // Q-110-2: After a crash Y has no price and its source pool's account is read by the step-3 run. When a later
    // price round gives Y its price, the Y vaults get the "New price" read (priority 3).
    @Test
    fun `Q-110-2 after a crash the step-3 source candidate is read, and a token priced later gets its new price read`() {
        val anchor = mint(6)
        val y = mint(9)
        val source = newPool(anchor, y)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 5L)
        putPoolAccount(source, marker = 1)
        adapter.spotPriceOf = { _, _ -> PriceFraction(BigInteger.ONE, BigInteger.ONE) }

        // The crash saved no spot price for Y's only source pool (7.10): Y has no price after step 3.
        val store = InMemoryIndexStore()
        seedRestart(store, source, anchor, y, BigInteger.valueOf(2_000_000_000L), null, indexed = false, spotPrice = null)
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString())

        // The stream start waits, and the price schedule starts only after it (7.8 restart step 4). While the gate is
        // shut, the step-3 run is the only run that can name the source candidate.
        val streamGate = CountDownLatch(1)
        val guard = HeldReadRpc(recording, source.address)
        val indexer =
            newIndexer(
                anchor = anchor,
                store = store,
                rpc = guard,
                priceInterval = Duration.ofMillis(20),
                stream = FakeStream { streamGate.await(30, TimeUnit.SECONDS) },
            )
        indexer.start()

        assertTrue(guard.arrived.await(30, TimeUnit.SECONDS), "the step-3 run's source candidate was not read")
        assertEquals(1L, indexer.priceRunner.runCount, "only the step-3 run can have named the source candidate")

        // Let the price schedule start. Y stays unpriced while the source's spot price is not read.
        streamGate.countDown()
        waitFor("two price runs after step 3") { indexer.priceRunner.runCount >= 3 }
        assertFalse(indexer.priceRunner.pricedTokens().contains(y), "Y must have no price after restart step 3")

        // The held read sets the source's spot price; a later price round prices Y, so its vaults get the read (7.5).
        guard.release.countDown()
        waitFor("Y has a price") { indexer.priceRunner.pricedTokens().contains(y) }
        waitFor("the New price read of the Y vault") {
            recording.calls.any { !it.hasClock && it.slice != null && it.addresses == listOf(source.vaultB.toBase58()) }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q-110-3: the task's PriceRunner unit criterion.
    // ---------------------------------------------------------------------------------------------------------------

    // Q-110-3: The step-3 run of a restart names no newly priced token, but names its source candidates and the missing
    // decimals. The next run names as newly priced only the tokens that had no price after the step-3 run.
    @Test
    fun `Q-110-3 the step-3 run names no newly priced token, but its source candidates and missing decimals`() {
        val anchor = key()
        val x = key()
        val y = key()
        val t = key()
        val z = key()
        val registry = PoolRegistry()
        // X is priced from the saved source spot price.
        val sourceX = storedPool(anchor, x, BigInteger.valueOf(2_000_000_000L), null, PriceFraction(BigInteger.ONE, BigInteger.ONE))
        // Y has a source pool with no spot price: the step-3 run names that pool as a source candidate.
        val sourceY = storedPool(anchor, y, BigInteger.valueOf(2_000_000_000L), BigInteger.valueOf(5L), null)
        // T needs a price but its decimals are unknown: the step-3 run names T as missing decimals.
        val sourceT = storedPool(anchor, t, BigInteger.valueOf(2_000_000_000L), BigInteger.valueOf(5L), PriceFraction(BigInteger.ONE, BigInteger.ONE))
        // Z has a source pool with no spot price at step 3, and gets one after it: only Z is newly priced at the next run.
        val sourceZ = storedPool(anchor, z, BigInteger.valueOf(2_000_000_000L), BigInteger.valueOf(5L), null)
        for (pool in listOf(sourceX, sourceY, sourceT, sourceZ)) registry.restore(pool)
        val decimals = mapOf(anchor to 6, x to 9, y to 9, z to 9) // t is not there on purpose

        val saver = Saver(registry, InMemoryIndexStore(), Clock.fixed(now, ZoneOffset.UTC))
        savers.add(saver)
        val summaries = CopyOnWriteArrayList<PriceRoundSummary>()
        val runner =
            PriceRunner(
                registry = registry,
                saver = saver,
                clock = Clock.fixed(now, ZoneOffset.UTC),
                anchorMints = setOf(anchor),
                liquidityLimitUsd = BigDecimal("10000"),
                priceInterval = Duration.ofMinutes(1),
                decimals = MintDecimals { decimals[it] },
            )
        runner.setRoundListener { summaries.add(it) }

        runner.runOnceAtRestartStep3()
        val step3 = summaries.last()
        assertTrue(step3.newlyPriced.isEmpty(), "the step-3 run names no newly priced token: ${step3.newlyPriced}")
        assertTrue(step3.pricedTokens.contains(anchor) && step3.pricedTokens.contains(x), "the step-3 run prices X")
        assertFalse(step3.pricedTokens.contains(y), "Y has no price after step 3")
        assertEquals(
            setOf(sourceY.address, sourceZ.address),
            step3.sourceCandidates.toSet(),
            "the step-3 run names the pools whose spot price it needs",
        )
        assertEquals(setOf(t), step3.missingDecimals, "the step-3 run names the token whose decimals are missing")

        // The next run prices Z only: X was priced at step 3, T still has no decimals, and Y's source has no spot price.
        registry.setSpotPrice(sourceZ.address, PriceFraction(BigInteger.ONE, BigInteger.ONE))
        runner.runOnce()
        val next = summaries.last()
        assertEquals(setOf(z), next.newlyPriced.toSet(), "only Z is newly priced at the run after step 3")
        assertFalse(next.newlyPriced.contains(x), "X was priced at step 3, so it is not named again")
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q-110-4: the task's "the first pass still reads each newly priced token's vaults" criterion.
    // ---------------------------------------------------------------------------------------------------------------

    // Q-110-4: An ordinary price run (the first pass of the very first start) still names the token it prices as newly
    // priced, so the balance reader reads its vaults.
    @Test
    fun `Q-110-4 an ordinary price run still names the token it prices as newly priced`() {
        val anchor = key()
        val x = key()
        val registry = PoolRegistry()
        registry.restore(storedPool(anchor, x, BigInteger.valueOf(2_000_000_000L), null, PriceFraction(BigInteger.ONE, BigInteger.ONE)))
        val saver = Saver(registry, InMemoryIndexStore(), Clock.fixed(now, ZoneOffset.UTC))
        savers.add(saver)
        val summaries = CopyOnWriteArrayList<PriceRoundSummary>()
        val runner =
            PriceRunner(
                registry = registry,
                saver = saver,
                clock = Clock.fixed(now, ZoneOffset.UTC),
                anchorMints = setOf(anchor),
                liquidityLimitUsd = BigDecimal("10000"),
                priceInterval = Duration.ofMinutes(1),
                decimals = MintDecimals { if (it == anchor) 6 else 9 },
            )
        runner.setRoundListener { summaries.add(it) }

        runner.runOnce()
        assertTrue(summaries.last().newlyPriced.contains(x), "an ordinary run names X as newly priced")
        runner.runOnce()
        assertTrue(summaries.last().newlyPriced.isEmpty(), "a token priced before is not named again")
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q-110-5: "nothing else changes": the prices and the indexed set after step 3 are as for an ordinary run.
    // ---------------------------------------------------------------------------------------------------------------

    // Q-110-5: SOLANADEXA-11 AC 3 and SOLANADEXA-12 AC 8 do not change: the step-3 run gives the same prices (the same
    // priced tokens) and the same indexed set as the ordinary price run it replaces.
    @Test
    fun `Q-110-5 the step-3 run gives the same priced tokens and indexed set as an ordinary run`() {
        val anchor = key()
        val x = key()
        val source = storedPool(anchor, x, BigInteger.valueOf(2_000_000_000L), null, PriceFraction(BigInteger.ONE, BigInteger.ONE))
        // The indexed pool holds X and a lot of the anchor, so its value comes only through the price of X.
        val indexed = storedPool(x, anchor, BigInteger.valueOf(111L), BigInteger.valueOf(20_000_000_000L), null, indexed = false)

        fun runner(): Pair<PriceRunner, PoolRegistry> {
            val registry = PoolRegistry()
            registry.restore(source)
            registry.restore(indexed)
            val saver = Saver(registry, InMemoryIndexStore(), Clock.fixed(now, ZoneOffset.UTC))
            savers.add(saver)
            val runner =
                PriceRunner(
                    registry = registry,
                    saver = saver,
                    clock = Clock.fixed(now, ZoneOffset.UTC),
                    anchorMints = setOf(anchor),
                    liquidityLimitUsd = BigDecimal("10000"),
                    priceInterval = Duration.ofMinutes(1),
                    decimals = MintDecimals { if (it == anchor) 6 else 9 },
                )
            return runner to registry
        }

        val (step3Runner, step3Registry) = runner()
        val (ordinaryRunner, ordinaryRegistry) = runner()
        val step3 = step3Runner.runOnceAtRestartStep3()
        val ordinary = ordinaryRunner.runOnce()

        assertEquals(ordinary.joined.toSet(), step3.joined.toSet(), "the same pools join the indexed set")
        assertEquals(ordinary.left.toSet(), step3.left.toSet(), "the same pools leave the indexed set")
        assertEquals(ordinary.indexedCount, step3.indexedCount, "the indexed set has the same size")
        assertEquals(ordinary.missingDecimals, step3.missingDecimals, "the same decimals are missing")
        assertEquals(ordinaryRunner.pricedTokens(), step3Runner.pricedTokens(), "the same tokens have a price")
        assertTrue(step3.joined.contains(indexed.address), "the test's indexed pool must join, or the check proves nothing")
        assertEquals(
            ordinaryRegistry.get(indexed.address)!!.indexed,
            step3Registry.get(indexed.address)!!.indexed,
            "the indexed flag of the pool is the same",
        )
        assertTrue(step3Registry.get(indexed.address)!!.indexed, "the pool is indexed after the step-3 run")
    }

    // ---- Helpers ----

    private class Fixture(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
    ) {
        val live: List<Pubkey> get() = listOf(vaultA, vaultB)
    }

    private fun newIndexer(
        anchor: Pubkey,
        store: InMemoryIndexStore,
        rpc: SolanaRpc,
        priceInterval: Duration = Duration.ofSeconds(60),
        stream: PoolChangeStream = FakeStream(),
        readConcurrency: Int = 6,
    ): Indexer {
        val created =
            Indexer(
                store = store,
                rpc = rpc,
                stream = stream,
                adapters = listOf<DexAdapter>(adapter),
                marketStore = marketStore,
                clock = clock,
                settings =
                    IndexerSettings(
                        anchorMints = listOf(anchor),
                        liquidityLimitUsd = BigDecimal("10000"),
                        fullReadTime = Duration.ofHours(1),
                        discoveryInterval = Duration.ofHours(6),
                        registrySweepTime = Duration.ofHours(24),
                        priceInterval = priceInterval,
                        publishInterval = Duration.ofSeconds(1),
                        readConcurrency = readConcurrency,
                    ),
                network = Network.MAINNET,
            )
        indexer = created
        return created
    }

    private fun newPool(
        mintA: Pubkey,
        mintB: Pubkey,
    ): Fixture {
        val address = key()
        return Fixture(address, mintA, mintB, key(), key())
    }

    private fun storedPool(
        mintA: Pubkey,
        mintB: Pubkey,
        amountA: BigInteger?,
        amountB: BigInteger?,
        spotPrice: PriceFraction?,
        indexed: Boolean = false,
    ): StoredPool =
        StoredPool(
            key(),
            adapter.dexName,
            mintA,
            mintB,
            key(),
            key(),
            amountA,
            amountB,
            null,
            indexed,
            spotPrice,
        )

    /** A saved pool and its saved tokens in [store]; [spotPrice] is the saved price source spot price (ADR-024). */
    private fun seedRestart(
        store: InMemoryIndexStore,
        pool: Fixture,
        mintA: Pubkey,
        mintB: Pubkey,
        amountA: BigInteger?,
        amountB: BigInteger?,
        indexed: Boolean,
        spotPrice: PriceFraction? = null,
    ) {
        store.savePools(
            listOf(
                StoredPool(
                    pool.address,
                    adapter.dexName,
                    mintA,
                    mintB,
                    pool.vaultA,
                    pool.vaultB,
                    amountA,
                    amountB,
                    now,
                    indexed,
                    spotPrice,
                ),
            ),
        )
        store.saveTokens(
            listOf(
                StoredToken(mintA, dexagg.solana.dex.keys.ProgramIds.SPL_TOKEN, decimalsOf(mintA), "", now),
                StoredToken(mintB, dexagg.solana.dex.keys.ProgramIds.SPL_TOKEN, decimalsOf(mintB), "", now),
            ),
        )
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, now.toString())
    }

    private fun putPoolAccount(
        pool: Fixture,
        marker: Long,
    ) {
        server.putAccount(
            FakeAccount(
                pool.address.toBase58(),
                adapter.programId.toBase58(),
                1,
                false,
                FakeDexAdapter.poolAccountData(pool.mintA, pool.mintB, pool.vaultA, pool.vaultB, marker, pool.live),
            ),
        )
    }

    private fun putVaultAmount(
        vault: Pubkey,
        amount: Long,
    ) {
        val data = ByteArray(72)
        putU64(data, 64, amount)
        server.putAccount(FakeAccount(vault.toBase58(), adapter.programId.toBase58(), 1, false, data))
    }

    private fun putClock() {
        val data = ByteArray(40)
        putU64(data, 0, slot)
        putU64(data, 16, 7)
        putU64(data, 32, now.epochSecond)
        server.putAccount(FakeAccount(RecordingRpc.CLOCK, RecordingRpc.CLOCK, 1, false, data))
    }

    private val mintDecimals = HashMap<Pubkey, Int>()

    private fun decimalsOf(mint: Pubkey): Int = mintDecimals[mint] ?: 9

    private fun mint(decimals: Int): Pubkey {
        val mint = key()
        mintDecimals[mint] = decimals
        return mint
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun key(): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        Random(next++).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.onSpinWait()
            Thread.sleep(2)
        }
    }
}
