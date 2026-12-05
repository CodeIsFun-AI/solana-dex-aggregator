package dexagg.solana.indexer

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.token.MetaplexMetadata
import dexagg.solana.indexer.indexed.FakeDexAdapter
import dexagg.solana.indexer.indexed.IndexedPoolData
import dexagg.solana.indexer.publish.Publisher
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.IndexStoreException
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.PoolChangeStream
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.ScanConsumer
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.solana.rpc.StreamEvent
import dexagg.solana.rpc.StreamListener
import dexagg.solana.rpc.StreamPool
import dexagg.solana.rpc.StreamProvider
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A clock the test moves by hand (technical standards 8). */
private class MovableClock(
    start: Instant,
) : Clock() {
    @Volatile var now: Instant = start

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(by: Duration) {
        now = now.plus(by)
    }
}

/** An RPC that records every `getMultipleAccounts` call, in order. */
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
 * An RPC whose first [failures] scan calls fail, and that counts scan and first-pass calls (architecture.md 7.8
 * step 2, R1-2 of SOLANADEXA-71).
 */
private class FailingScansRpc(
    private val inner: SolanaRpc,
    failures: Int,
) : SolanaRpc by inner {
    val scanCalls = AtomicInteger()

    /**
     * The number of scan calls that had been made when the first `getMultipleAccounts` call went out, or -1 while no
     * such call went out. The balance first pass reads with `getMultipleAccounts`, so this tells whether the first
     * pass started before the scan that worked (R2-1 of SOLANADEXA-71).
     */
    val scanCallsAtFirstRead = AtomicInteger(-1)
    private val failuresLeft = AtomicInteger(failures)

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        scanCallsAtFirstRead.compareAndSet(-1, scanCalls.get())
        return inner.getMultipleAccounts(addresses, dataSlice)
    }

    override fun getProgramAccounts(
        programId: String,
        filters: List<AccountFilter>,
        dataSlice: DataSlice?,
        consumer: ScanConsumer,
    ): Long {
        scanCalls.incrementAndGet()
        if (failuresLeft.getAndDecrement() > 0) throw IllegalStateException("the fake scan failed")
        return inner.getProgramAccounts(programId, filters, dataSlice, consumer)
    }
}

/**
 * A fake server whose X vault gives the catch-up's live-account read a different amount than every other read of the
 * same vault. So a test can tell the catch-up's amount from the "New price" read of the same X vault (7.5), which must
 * not make it pass (R2-2 of SOLANADEXA-71).
 *
 * The catch-up's pool-account read is held back, so the "New price" read (queued at restart step 3) ends first: after
 * it, only the catch-up can write the catch-up amount.
 */
private class CatchUpAmountRpc(
    private val inner: SolanaRpc,
    private val pool: Pubkey,
    private val vaultA: Pubkey,
    private val vaultB: Pubkey,
    private val savedAmount: Long,
    private val catchUpAmount: Long,
    private val setAmount: (Pubkey, Long) -> Unit,
) : SolanaRpc by inner {
    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        val set = addresses.toSet()
        val a = vaultA.toBase58()
        val b = vaultB.toBase58()
        val clock = RecordingRpc.CLOCK in set
        when {
            // The catch-up's live-account read is priority 2 (the Clock sysvar), with both vaults: only it gives the
            // catch-up amount.
            clock && a in set && b in set -> {
                setAmount(vaultA, catchUpAmount)
            }

            // Every other read of the X vault ("New price" priority 3, sweep priority 5, no Clock) keeps the saved
            // amount, so it can never make this test pass.
            a in set -> {
                setAmount(vaultA, savedAmount)
                Thread.sleep(NEW_PRICE_DELAY_MILLIS)
            }

            // The catch-up's pool-account read: let the "New price" read go first.
            clock && pool.toBase58() in set -> {
                Thread.sleep(CATCH_UP_DELAY_MILLIS)
            }
        }
        return inner.getMultipleAccounts(addresses, dataSlice)
    }

    private companion object {
        const val NEW_PRICE_DELAY_MILLIS = 100L
        const val CATCH_UP_DELAY_MILLIS = 500L
    }
}

/**
 * An RPC that holds every `getMultipleAccounts` call which names [address] until the test lets it go (SOLANADEXA-110).
 * So a test can look at the price runs before the balance reader's read sets the pool's spot price.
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

/** A store in memory whose writes can be made to fail, and that records the order of the writes that worked. */
private class RecordingStore(
    private val delegate: InMemoryIndexStore = InMemoryIndexStore(),
) : IndexStore by delegate {
    @Volatile var failWrites = false

    /** The store operations that worked, in order: `savePools`, `setIndexed`, `saveAmounts`, `saveTokens`, `setState:KEY`. */
    val order = CopyOnWriteArrayList<String>()

    private fun checkWrites() {
        if (failWrites) throw IndexStoreException("the test store cannot write now")
    }

    override fun savePools(pools: Collection<StoredPool>) {
        checkWrites()
        delegate.savePools(pools)
        order.add("savePools")
    }

    override fun removePools(addresses: Collection<Pubkey>) {
        checkWrites()
        delegate.removePools(addresses)
        order.add("removePools")
    }

    override fun saveAmounts(updates: Collection<AmountUpdate>) {
        checkWrites()
        delegate.saveAmounts(updates)
        order.add("saveAmounts")
    }

    override fun setIndexed(
        addresses: Collection<Pubkey>,
        indexed: Boolean,
    ) {
        checkWrites()
        delegate.setIndexed(addresses, indexed)
        order.add("setIndexed")
    }

    override fun saveTokens(tokens: Collection<StoredToken>) {
        checkWrites()
        delegate.saveTokens(tokens)
        order.add("saveTokens")
    }

    override fun setState(
        key: String,
        value: String,
    ) {
        checkWrites()
        delegate.setState(key, value)
        order.add("setState:$key")
    }

    fun storedPool(address: Pubkey): StoredPool? {
        var found: StoredPool? = null
        delegate.loadPools { if (it.address == address) found = it }
        return found
    }

    fun storedTokens(): Map<Pubkey, StoredToken> {
        val all = ArrayList<StoredToken>()
        delegate.loadTokens().forEach { all.add(it) }
        return all.associateBy { it.mint }
    }

    fun state(key: String): String? = delegate.getState(key)
}

/**
 * Tests of the [Indexer]: the start and restart order (7.8), the stream routing (7.3), the registry amounts of
 * indexed pools (7.6), and the published snapshots (7.7). Fake RPC server (HTTP and stream), a fake DEX adapter, an
 * in-memory IndexStore, and a moved clock. No mainnet.
 */
class IndexerIntegrationTest {
    private val now = Instant.parse("2026-11-20T10:00:00Z")
    private val clock = MovableClock(now)
    private val slot = 1_000L
    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var adapter: FakeDexAdapter
    private lateinit var marketStore: MarketStore
    private var next = 1L
    private var indexer: Indexer? = null
    private var stream: StreamPool? = null
    private val loggers = ArrayList<() -> Unit>()

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        server.slot = slot
        server.setSlotTicks(20)
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        recording = RecordingRpc(client, clock)
        adapter = FakeDexAdapter()
        marketStore = MarketStore()
        putClock()
    }

    @AfterEach
    fun tearDown() {
        indexer?.stop()
        stream?.close()
        loggers.forEach { it() }
        client.close()
        server.stop()
    }

    // ---- The very first start ----

    @Test
    fun `SOLANADEXA-11 AC 11 and PD-10 the first start publishes only after the first indexing, with every built pool`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 1)

        val publisherLogs = capture(Publisher::class.java)
        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream())
        indexer.start()

        waitFor("the first snapshot") { marketStore.current().pools.isNotEmpty() }
        val pools = marketStore.current().pools
        assertEquals(1, pools.size)
        assertEquals(pool.address.toBase58(), pools.single().id.address)
        assertNotNull(pools.single().dataTime, "the pool was built at step 5")
        assertTrue(
            publisherLogs.list.none { it.level == Level.WARN },
            "the publisher logs no missing token: ${publisherLogs.list.map { it.formattedMessage }}",
        )
        // The first snapshot came only after the first indexing ended.
        assertTrue(
            indexer.indexedPools
                .view()
                .single()
                .data is IndexedPoolData.Built,
        )
    }

    @Test
    fun `SOLANADEXA-11 AC 3 a restart with a new liquidity limit uses the new value`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 1)
        val store = restartStore()
        seedRestart(store, pool, anchor, token, amountA = BigInteger.valueOf(20_000_000_000L), amountB = null, indexed = true)

        // The new limit is above the pool's 20,000 USD, so the price run at restart step 3 removes it from the set.
        val indexer = newIndexer(anchors = listOf(anchor), liquidityLimitUsd = BigDecimal("1000000"), stream = FakeStream(), store = store)
        indexer.start()

        waitFor("the price run at restart") { indexer.priceRunner.lastRunAt != null }
        assertFalse(indexer.registry.get(pool.address)!!.indexed, "the new limit applies at the restart")
    }

    // ---- Start order and the first discovery scan ----

    @Test
    fun `on the very first start the stream starts first, and the first scan pools get no liquidity check while a later pool gets one`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 1)

        val streamStartedAfterCalls = ArrayList<Int>()
        val fakeStream = FakeStream { streamStartedAfterCalls.add(recording.calls.size) }
        val indexer = newIndexer(anchors = listOf(anchor), stream = fakeStream)
        indexer.start()
        waitFor("the first indexing ended") { marketStore.current().pools.isNotEmpty() }
        assertEquals(listOf(0), streamStartedAfterCalls, "the stream starts before the first scan call")

        // The first-pass read of the anchor vault is one call without the Clock sysvar; a liquidity check would be another.
        val vaultCalls = recording.calls.filter { pool.vaultA.toBase58() in it.addresses }
        assertEquals(1, vaultCalls.count { !it.hasClock }, "the first scan pool got no liquidity check")
        assertFalse(indexer.balanceReader.isCheckDue(pool.address))

        // A pool found after the first pass gets a liquidity check.
        val laterMint = mint(6)
        val later = newPool(anchor, laterMint)
        val laterAccount = changedAccount(later, marker = 2)
        assertTrue(indexer.discovery.addFromStream(later.address.toBase58(), laterAccount))
        waitFor("the new pool waits for its liquidity check") { indexer.balanceReader.isCheckDue(later.address) }
    }

    @Test
    fun `a restart computes prices before the stream starts, and the catch-up reads start after it`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 10)
        putPoolAccount(pool, marker = 1)
        val store = restartStore()
        seedRestart(store, pool, anchor, token, amountA = BigInteger.valueOf(20_000_000_000L), amountB = BigInteger.TEN, indexed = true)

        var runnerAtStreamStart: Instant? = null
        val fakeStream =
            FakeStream {
                runnerAtStreamStart = indexerRef?.priceRunner?.lastRunAt
            }
        val indexer = newIndexer(anchors = listOf(anchor), stream = fakeStream, store = store)
        indexer.start()
        waitFor("the restart catch-up") { built(pool.address) }
        assertNotNull(runnerAtStreamStart, "the price run ended before the stream started")
        val uncheckedReads = recording.calls.count { pool.vaultA.toBase58() in it.addresses && !it.hasClock }
        assertEquals(0, uncheckedReads, "the catch-up is not a liquidity check")
    }

    // ---- Stream routing ----

    @Test
    fun `SOLANADEXA-11 AC 5 an indexed pool goes to its change read only, another pool to one check, a new address into the registry`() {
        val anchor = mint(6)
        val tokenA = mint(9)
        val tokenB = mint(9)
        val indexed = newPool(anchor, tokenA)
        val plain = newPool(anchor, tokenB)
        putVaultAmount(indexed.vaultA, 20_000_000_000L)
        putVaultAmount(indexed.vaultB, 10)
        putPoolAccount(indexed, marker = 1)
        putVaultAmount(plain.vaultA, 10)
        putVaultAmount(plain.vaultB, 10)
        putPoolAccount(plain, marker = 1)
        val store = restartStore()
        seedRestart(store, indexed, anchor, tokenA, BigInteger.valueOf(20_000_000_000L), BigInteger.TEN, indexed = true)
        seedRestart(store, plain, anchor, tokenB, BigInteger.TEN, BigInteger.TEN, indexed = false)

        val indexer = newIndexer(anchors = listOf(anchor), stream = newStreamTo(), store = store)
        startWithStream(indexer)
        waitFor("the indexed pool is built") { built(indexed.address) }
        recording.calls.clear()

        // Change of the indexed pool: a change read (a call with the Clock sysvar) and no liquidity check.
        server.slot = 2_000
        putPoolAccount(indexed, marker = 2)
        waitFor("the indexed pool is rebuilt") { builtMarker(indexed.address) == 2L }
        assertTrue(recording.calls.any { indexed.vaultA.toBase58() in it.addresses && it.hasClock }, "the change read")
        assertEquals(0, indexer.balanceReader.sendChecks(), "an indexed pool never gets a liquidity check")

        // Change of a non-indexed registry pool: one liquidity check and no change read.
        recording.calls.clear()
        server.slot = 3_000
        putPoolAccount(plain, marker = 2)
        waitFor("the plain pool waits for a check") { indexer.balanceReader.isCheckDue(plain.address) }
        assertEquals(1, indexer.balanceReader.sendChecks())
        waitFor("the liquidity check is sent") {
            recording.calls.any { plain.vaultA.toBase58() in it.addresses && !it.hasClock }
        }

        // An unknown address that decodePool accepts is added to the registry.
        val unknownMint = mint(6)
        val unknown = newPool(anchor, unknownMint)
        val unknownAccount = changedAccount(unknown, marker = 3)
        indexer.onStreamEvent(
            StreamEvent.AccountChanged(
                "fake",
                adapter.programId.toBase58(),
                unknown.address.toBase58(),
                4_000,
                unknownAccount,
                clock.instant(),
            ),
        )
        assertTrue(indexer.registry.contains(unknown.address), "the unknown pool is in the registry")
        waitFor("the new pool waits for a check") { indexer.balanceReader.isCheckDue(unknown.address) }
    }

    @Test
    fun `the read time of a change is the stream message received time when it is earlier than the RPC answers`() {
        val anchor = mint(6)
        val token = mint(9)
        val indexed = newPool(anchor, token)
        putVaultAmount(indexed.vaultA, 20_000_000_000L)
        putVaultAmount(indexed.vaultB, 10)
        putPoolAccount(indexed, marker = 1)
        val store = restartStore()
        seedRestart(store, indexed, anchor, token, BigInteger.valueOf(20_000_000_000L), BigInteger.TEN, indexed = true)

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        indexer.start()
        waitFor("the catch-up") { built(indexed.address) }

        val receivedAt = now.minusSeconds(4)
        val amountA = 4_444L
        putVaultAmount(indexed.vaultA, amountA)
        server.slot = 5_000
        indexer.onStreamEvent(
            StreamEvent.AccountChanged(
                "fake",
                adapter.programId.toBase58(),
                indexed.address.toBase58(),
                5_000,
                changedAccount(indexed, marker = 2),
                receivedAt,
            ),
        )
        waitFor("the amount of the change read") {
            indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(amountA)
        }
        assertEquals(receivedAt, indexer.registry.get(indexed.address)!!.amountsReadAt, "5.4: the stream received time")
        assertTrue(
            recording.calls.any { it.at == now },
            "the RPC answer came later than the stream message",
        )
    }

    // ---- Registry amounts and the price runner link ----

    @Test
    fun `R1-2 of SOLANADEXA-105 the price runner reaches the indexed pools - an anchor vault amount reaches the registry`() {
        val anchor = mint(6) // an anchor mint other than wrapped SOL
        val token = mint(9)
        val indexed = newPool(anchor, token)
        putVaultAmount(indexed.vaultA, 20_000_000_000L)
        putVaultAmount(indexed.vaultB, 10)
        putPoolAccount(indexed, marker = 1)
        val store = restartStore()
        seedRestart(store, indexed, anchor, token, BigInteger.valueOf(20_000_000_000L), BigInteger.TEN, indexed = true)

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        indexer.start()
        waitFor("the catch-up") { built(indexed.address) }

        val amountA = 7_777L
        putVaultAmount(indexed.vaultA, amountA)
        server.slot = 6_000
        val receivedAt = now.minusSeconds(1)
        indexer.onStreamEvent(
            StreamEvent.AccountChanged(
                "fake",
                adapter.programId.toBase58(),
                indexed.address.toBase58(),
                6_000,
                changedAccount(indexed, marker = 2),
                receivedAt,
            ),
        )
        waitFor("the anchor vault amount of the change read") {
            indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(amountA)
        }
        assertEquals(receivedAt, indexer.registry.get(indexed.address)!!.amountsReadAt)
    }

    @Test
    fun `a restart prices token X before the catch-up, so the catch-up amount of its vault reaches the registry`() {
        val anchor = mint(6)
        val x = mint(9)
        val y = mint(9)
        val source = newPool(anchor, x)
        val indexed = newPool(x, anchor)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 0)
        putPoolAccount(source, marker = 1)
        putVaultAmount(indexed.vaultA, 222L)
        putVaultAmount(indexed.vaultB, 20_000_000_000L)
        putPoolAccount(indexed, marker = 1)
        // The source pool's spot price comes from the saved data (ADR-024): the test sets nothing in the registry.
        val store = restartStore()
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

        // Only the catch-up's live-account read gives the X vault the 222; every other read gives the saved 111.
        val guard =
            CatchUpAmountRpc(
                inner = recording,
                pool = indexed.address,
                vaultA = indexed.vaultA,
                vaultB = indexed.vaultB,
                savedAmount = 111L,
                catchUpAmount = 222L,
                setAmount = { vault, amount -> putVaultAmount(vault, amount) },
            )
        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store, rpc = guard)
        indexer.start()
        waitFor("the saved spot price is loaded") {
            indexer.registry.get(source.address)?.spotPrice == PriceFraction(BigInteger.ONE, BigInteger.ONE)
        }
        // The saved amount is loaded first, so the 222 can only come from the catch-up.
        waitFor("the saved X amount is loaded") {
            indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(111L)
        }
        waitFor("the X vault amount from the catch-up") {
            indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(222L) && built(indexed.address)
        }
        assertTrue(indexer.priceRunner.pricedTokens().contains(x), "the price runner priced X before the catch-up")
    }

    // ---- ADR-025: no "New price" reads for the tokens priced at restart step 3 ----

    @Test
    fun `SOLANADEXA-110 a restart step 3 starts no new price read for the token it priced from saved data`() {
        val anchor = mint(6)
        val x = mint(9)
        val source = newPool(anchor, x)
        val indexed = newPool(x, anchor)
        // A second pool whose token Y has no price. The step-3 run names its pool account as a source candidate (7.5),
        // at priority 3 and with no data slice, after the "New price" read was queued. Holding that read shows that the
        // queue has sent the priority-3 work that step 3 queued before it.
        val y = mint(9)
        val candidate = newPool(anchor, y)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 0)
        putPoolAccount(source, marker = 1)
        putVaultAmount(indexed.vaultA, 222L)
        putVaultAmount(indexed.vaultB, 20_000_000_000L)
        putPoolAccount(indexed, marker = 1)
        putVaultAmount(candidate.vaultA, 2_000_000_000L)
        putVaultAmount(candidate.vaultB, 5L)
        putPoolAccount(candidate, marker = 2)
        val store = restartStore()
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
        seedRestart(
            store,
            candidate,
            anchor,
            y,
            BigInteger.valueOf(2_000_000_000L),
            BigInteger.valueOf(5L),
            indexed = false,
            spotPrice = null,
        )

        val fence = HeldReadRpc(recording, candidate.address)
        val indexer =
            newIndexer(
                anchors = listOf(anchor),
                stream = FakeStream(),
                store = store,
                rpc = fence,
                priceInterval = Duration.ofMillis(PRICE_INTERVAL_MILLIS),
                // One worker sends one call at a time, in priority order, so the calls go out in the order they queued.
                readConcurrency = 1,
            )
        indexer.start()
        waitFor("the restart step-3 run") { indexer.priceRunner.runCount >= 1 }
        assertTrue(indexer.priceRunner.pricedTokens().contains(x), "the step-3 run priced X from the saved data")
        // The candidate's call holds no data slice, so it goes in a later call than the "New price" read (slice 64..72),
        // which step 3 queued first. When the candidate's call arrives, every priority-3 read of step 3 has gone out.
        assertTrue(fence.arrived.await(30, TimeUnit.SECONDS), "the step-3 source candidate was not read")
        // Two later price runs pass. The step-3 run named X as priced before, so none of them reads the X vaults.
        waitFor("two price runs after step 3") { indexer.priceRunner.runCount >= 3 }

        // A "New price" read holds only the X vaults, without the Clock sysvar (7.5). The catch-up holds the Clock
        // sysvar, and the sweep (priority 5) reads the other vaults of the same pools in the same call.
        val xVaults = setOf(source.vaultB.toBase58(), indexed.vaultA.toBase58())
        val xOnlyReads = recording.calls.filter { !it.hasClock && it.slice != null && it.addresses.all { a -> a in xVaults } }
        assertTrue(xOnlyReads.isEmpty(), "a New price read of an X vault went out after restart step 3: ${xOnlyReads.map { it.addresses }}")

        // The catch-up reads the X vault with the Clock sysvar, so the test tells it apart from a "New price" read.
        fence.release.countDown()
        waitFor("the X vault amount from the catch-up") { indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(222L) }
    }

    @Test
    fun `SOLANADEXA-110 after a crash the source candidate is read, and a token priced later gets its new price read`() {
        val anchor = mint(6)
        val y = mint(9)
        val source = newPool(anchor, y)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 5L)
        putPoolAccount(source, marker = 1)
        adapter.spotPriceOf = { _, _ -> PriceFraction(BigInteger.ONE, BigInteger.ONE) }
        // The crash saved no spot price for Y's only source pool (7.10): Y has no price after step 3.
        val store = restartStore()
        seedRestart(store, source, anchor, y, BigInteger.valueOf(2_000_000_000L), null, indexed = false, spotPrice = null)

        // The source candidate's pool-account read waits, so the test can see the runs before its spot price is set.
        // The stream start also waits: the price schedule starts only after it (7.8 restart step 4), so while the gate
        // is shut, the step-3 run is the only run that can name the source candidate. So the arriving read proves the
        // step-3 run named it, not a later price run.
        val streamGate = CountDownLatch(1)
        val guard = HeldReadRpc(recording, source.address)
        val indexer =
            newIndexer(
                anchors = listOf(anchor),
                stream = FakeStream { streamGate.await(30, TimeUnit.SECONDS) },
                store = store,
                rpc = guard,
                priceInterval = Duration.ofMillis(PRICE_INTERVAL_MILLIS),
            )
        indexer.start()
        assertTrue(guard.arrived.await(30, TimeUnit.SECONDS), "the step-3 run's source candidate was not read")
        assertEquals(1L, indexer.priceRunner.runCount, "only the step-3 run can have named the source candidate")

        // Let the price schedule start. Y stays unpriced while the source's spot price is not read.
        streamGate.countDown()
        waitFor("two price runs after step 3") { indexer.priceRunner.runCount >= 3 }
        assertFalse(indexer.priceRunner.pricedTokens().contains(y), "Y has no price after restart step 3")

        // The read sets the source's spot price; a later price round prices Y, and its vaults get the "New price" read.
        guard.release.countDown()
        waitFor("Y has a price") { indexer.priceRunner.pricedTokens().contains(y) }
        waitFor("the New price read of the Y vault") {
            recording.calls.any { !it.hasClock && it.slice != null && it.addresses == listOf(source.vaultB.toBase58()) }
        }
    }

    @Test
    fun `R1-1 of SOLANADEXA-71 a restart keeps a saved indexed pool whose value comes only from wrapped SOL`() {
        val anchor = mint(6)
        val sol = Pubkey.fromBase58("So11111111111111111111111111111111111111112")
        putMintAccount(sol, 9)
        val token = mint(9, "TOK")
        val source = newPool(anchor, sol)
        val indexed = newPool(sol, token)
        // The source pool is anchor/SOL; its saved spot price makes one SOL worth 100 USD.
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 1_000_000_000L)
        putPoolAccount(source, marker = 1)
        // The indexed pool holds 1,000 SOL (100,000 USD) and a token with no price.
        putVaultAmount(indexed.vaultA, 1_000_000_000_000L)
        putVaultAmount(indexed.vaultB, 0)
        putPoolAccount(indexed, marker = 1)

        val store = restartStore()
        seedRestart(
            store,
            source,
            anchor,
            sol,
            BigInteger.valueOf(2_000_000_000L),
            BigInteger.valueOf(1_000_000_000L),
            indexed = false,
            spotPrice = PriceFraction(BigInteger.TEN, BigInteger.ONE),
        )
        seedRestart(store, indexed, sol, token, BigInteger.valueOf(1_000_000_000_000L), null, indexed = true)

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        indexer.start()

        // Step 3 prices SOL from the saved spot price, so the pool stays in the indexed set.
        waitFor("the first snapshot after the restart") { marketStore.current().pools.isNotEmpty() }
        assertTrue(indexer.registry.get(indexed.address)!!.indexed, "the pool stays indexed after step 3")
        val snapshot = marketStore.current()
        assertNotNull(
            snapshot.pools.find { it.id.address == indexed.address.toBase58() },
            "the saved pool is in the snapshot",
        )
        assertNotNull(
            snapshot.token(dexagg.core.market.TokenId("solana", sol.toBase58())),
            "the tokens of the pool are found",
        )
        assertNotNull(
            snapshot.token(dexagg.core.market.TokenId("solana", token.toBase58())),
            "the tokens of the pool are found",
        )

        // It gets its catch-up, and the store still says it is indexed.
        waitFor("the catch-up builds the pool") { built(indexed.address) }
        assertNotNull(
            marketStore.current().pools.find { it.id.address == indexed.address.toBase58() },
            "the pool is in the snapshot after its catch-up too",
        )
        assertTrue(indexer.saver.flush())
        assertTrue(store.storedPool(indexed.address)!!.indexed, "indexed = false is never saved for it")
    }

    @Test
    fun `SOLANADEXA-11 AC 3 a restart with a new full read time reads the indexed pool again in that time`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 10)
        putPoolAccount(pool, marker = 1)
        val store = restartStore()
        seedRestart(store, pool, anchor, token, BigInteger.valueOf(20_000_000_000L), BigInteger.TEN, indexed = true)

        val indexer =
            newIndexer(
                anchors = listOf(anchor),
                stream = FakeStream(),
                store = store,
                fullReadTime = Duration.ofSeconds(2),
            )
        indexer.start()
        waitFor("the catch-up") { built(pool.address) }
        recording.calls.clear()

        // The new full read time is 2 s: after 2 s the pool account is read again (the default 20 min would not).
        clock.advance(Duration.ofSeconds(2))
        indexer.indexedPools.tick()
        waitFor("the full read of the pool") {
            recording.calls.any { pool.address.toBase58() in it.addresses }
        }
    }

    // ---- The very first start with a failed discovery scan (7.8 step 2, R1-2) ----

    @Test
    fun `R1-2 of SOLANADEXA-71 the first start waits for a failed DEX scan and the first scan pools get no check`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 1)

        val store = RecordingStore()
        val flaky = FailingScansRpc(recording, failures = 1)
        val indexer =
            newIndexer(
                anchors = listOf(anchor),
                stream = FakeStream(),
                store = store,
                rpc = flaky,
                discoveryRetryDelay = Duration.ofMillis(500),
            )
        indexer.start()

        waitFor("the first scan failed") { flaky.scanCalls.get() >= 1 }
        assertNull(store.state(IndexStateKeys.FIRST_INDEXING_ENDED_AT), "the mark waits for the retry")

        // Step 3 starts only after the scan that worked (7.8 step 2): while no second scan went out, the first pass
        // has neither ended nor sent a getMultipleAccounts read (R2-1 of SOLANADEXA-71). A first pass that starts
        // before the retry fails here, not only in the snapshot wait below.
        while (flaky.scanCalls.get() < 2) {
            assertFalse(indexer.balanceReader.isFirstPassEnded, "the first pass starts only after the scan worked")
            assertEquals(-1, flaky.scanCallsAtFirstRead.get(), "the first pass starts only after the scan worked")
            Thread.sleep(2)
        }
        waitFor("the first pass read") { flaky.scanCallsAtFirstRead.get() >= 0 }
        assertTrue(flaky.scanCallsAtFirstRead.get() >= 2, "the first pass starts only after the scan worked")

        // The retry finds the pool; the first indexing ends.
        waitFor("the first indexing ended") { marketStore.current().pools.isNotEmpty() }
        waitFor("the mark is saved") { store.state(IndexStateKeys.FIRST_INDEXING_ENDED_AT) != null }
        assertTrue(flaky.scanCalls.get() >= 2, "the failed DEX was scanned again")

        // The pool of that DEX gets no liquidity check (7.3 step 4). The balance reader sends due checks only 5 s
        // after start() (7.5), so the due state is watched past one send: a check becomes due and is removed again
        // there when the rule is broken.
        assertFalse(indexer.balanceReader.isCheckDue(pool.address), "the first scan pool got no liquidity check")
        val until = System.nanoTime() + Duration.ofSeconds(6).toNanos()
        while (System.nanoTime() < until) {
            assertFalse(indexer.balanceReader.isCheckDue(pool.address), "the first scan pool got no liquidity check")
            Thread.sleep(10)
        }
    }

    @Test
    fun `R1-2 of SOLANADEXA-71 stop during the wait of the first start ends it at once and notes no mark`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putPoolAccount(pool, marker = 1)
        val store = RecordingStore()
        val always = FailingScansRpc(recording, failures = Int.MAX_VALUE)
        val indexer =
            newIndexer(
                anchors = listOf(anchor),
                stream = FakeStream(),
                store = store,
                rpc = always,
                discoveryRetryDelay = Duration.ofSeconds(30),
            )
        indexer.start()
        waitFor("the first scan failed") { always.scanCalls.get() >= 1 }

        val started = System.nanoTime()
        indexer.stop()
        val took = Duration.ofNanos(System.nanoTime() - started)
        assertTrue(took < Duration.ofSeconds(5), "stop ends the wait at once: $took")
        assertNull(store.state(IndexStateKeys.FIRST_INDEXING_ENDED_AT), "no mark is noted")
    }

    // ---- Saved spot prices (7.10, ADR-024) ----

    @Test
    fun `ADR-024 a stream change of a price source saves its new spot price with no amount change`() {
        val anchor = mint(6)
        val token = mint(9)
        val source = newPool(anchor, token)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 1_000_000_000L)
        putPoolAccount(source, marker = 1)
        val store = restartStore()
        seedRestart(
            store,
            source,
            anchor,
            token,
            BigInteger.valueOf(2_000_000_000L),
            BigInteger.valueOf(1_000_000_000L),
            indexed = false,
            spotPrice = PriceFraction(BigInteger.ONE, BigInteger.ONE),
        )

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        indexer.start()
        waitFor("the restart loaded the pool") { indexer.registry.get(source.address) != null }
        val changed = PriceFraction(BigInteger.ONE, BigInteger.TWO)
        adapter.spotPriceOf = { _, _ -> changed }
        server.slot = 2_000
        indexer.onStreamEvent(
            StreamEvent.AccountChanged(
                "fake",
                adapter.programId.toBase58(),
                source.address.toBase58(),
                2_000,
                changedAccount(source, marker = 2),
                clock.instant(),
            ),
        )
        waitFor("the new spot price") { indexer.registry.get(source.address)?.spotPrice == changed }
        assertTrue(indexer.saver.flush())
        assertEquals(changed, store.storedPool(source.address)?.spotPrice, "the spot price is saved")
        assertEquals(BigInteger.valueOf(2_000_000_000L), store.storedPool(source.address)?.amountA, "the amount did not change")
    }

    @Test
    fun `ADR-024 a refresh of an indexed pool saves a changed spot price also when no amount changed`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 10)
        putPoolAccount(pool, marker = 1)
        val store = restartStore()
        seedRestart(
            store,
            pool,
            anchor,
            token,
            BigInteger.valueOf(20_000_000_000L),
            BigInteger.TEN,
            indexed = true,
            spotPrice = PriceFraction(BigInteger.ONE, BigInteger.ONE),
        )
        val changed = PriceFraction(BigInteger.valueOf(3), BigInteger.ONE)
        adapter.spotPriceOf = { _, _ -> changed }

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        indexer.start()
        waitFor("the catch-up refresh") { built(pool.address) }
        waitFor("the changed spot price") { indexer.registry.get(pool.address)?.spotPrice == changed }
        // A refresh puts its registry data and then notes the saver (7.6); wait for the end of the refresh, so that the
        // note is there before the flush (technical-standards.md 8).
        waitFor("the end of the refresh") { !indexer.indexedPools.hasPendingReads() }
        assertTrue(indexer.saver.flush())
        assertEquals(changed, store.storedPool(pool.address)?.spotPrice, "the spot price is saved")
        assertEquals(BigInteger.valueOf(20_000_000_000L), store.storedPool(pool.address)?.amountA, "the amount did not change")
    }

    @Test
    fun `a pool that joins the indexed set gets a catch-up and a pool that leaves gets no more change reads`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 10)
        putPoolAccount(pool, marker = 1)

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream())
        indexer.start()
        waitFor("the first indexing ended") { marketStore.current().pools.isNotEmpty() }
        // The pool joined at a price round and got a catch-up.
        waitFor("the pool is built by its catch-up") { built(pool.address) }

        // It leaves the set at the next price round; a change of it then adds no read.
        indexer.registry.setAmounts(pool.address, BigInteger.ONE, BigInteger.ONE, now)
        indexer.registry.setSpotPrice(pool.address, null)
        indexer.priceRunner.runOnce()
        assertFalse(indexer.registry.get(pool.address)!!.indexed)
        recording.calls.clear()
        indexer.onStreamEvent(
            StreamEvent.AccountChanged(
                "fake",
                adapter.programId.toBase58(),
                pool.address.toBase58(),
                9_000,
                changedAccount(pool, marker = 2),
                clock.instant(),
            ),
        )
        // A change read goes out only after the read queue's fill wait (up to 200 ms): look at the log for a longer
        // time, so that the test fails when a change read of the pool that left is added. A liquidity check of the pool
        // is allowed: only an indexed pool has change reads, and those hold the Clock sysvar.
        val until = System.nanoTime() + Duration.ofSeconds(1).toNanos()
        while (System.nanoTime() < until) {
            assertTrue(
                recording.calls.none { it.hasClock && pool.vaultA.toBase58() in it.addresses },
                "a pool that left the set gets no more change reads: ${recording.calls}",
            )
            Thread.sleep(10)
        }
    }

    // ---- The first snapshot after a restart ----

    @Test
    fun `a restart publishes the saved pools at once, and a saved pool with a missing token only after its catch-up`() {
        val anchor = mint(6)
        val tokenA = mint(9, "A1")
        val tokenB = mint(9)
        val saved = newPool(anchor, tokenA)
        val missing = newPool(anchor, tokenB)
        putPoolAccount(saved, marker = 1)
        putPoolAccount(missing, marker = 1)
        putVaultAmount(saved.vaultA, 20_000_000_000L)
        putVaultAmount(saved.vaultB, 10)
        putVaultAmount(missing.vaultA, 20_000_000_000L)
        putVaultAmount(missing.vaultB, 10)
        val store = restartStore()
        seedRestart(store, saved, anchor, tokenA, BigInteger.valueOf(20_000_000_000L), BigInteger.TEN, indexed = true)
        seedRestart(store, missing, anchor, tokenB, BigInteger.valueOf(20_000_000_000L), BigInteger.TEN, indexed = true, saveTokenB = false)

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        indexer.start()

        waitFor("the first snapshot") { marketStore.current().pools.isNotEmpty() }
        val first = marketStore.current()
        val savedPool = first.pools.find { it.id.address == saved.address.toBase58() }
        assertNotNull(savedPool, "a saved indexed pool is in the first snapshot")
        assertNull(savedPool.dataTime, "a saved pool has no data time")
        assertEquals("A1", first.token(dexagg.core.market.TokenId("solana", tokenA.toBase58()))?.symbol)
        assertNull(
            first.pools.find { it.id.address == missing.address.toBase58() },
            "a saved pool whose token is not saved is left out",
        )

        // After its catch-up read the mints, the missing pool is published.
        waitFor("the missing pool is published after its catch-up") {
            marketStore.current().pools.any { it.id.address == missing.address.toBase58() }
        }
    }

    // ---- Saved data failures ----

    @Test
    fun `with the store failing at step 5 the end mark waits, and a later flush writes it after every earlier change`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 1)

        val store = RecordingStore()
        store.failWrites = true
        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        val logs = capture(Indexer::class.java)
        indexer.start()

        waitFor("the first indexing ended") { logs.list.any { it.formattedMessage.startsWith("The first indexing ended") } }
        assertNull(store.state(IndexStateKeys.FIRST_INDEXING_ENDED_AT), "the mark is not in the store while writes fail")

        store.failWrites = false
        assertTrue(indexer.saver.flush())
        assertEquals(now.toString(), store.state(IndexStateKeys.FIRST_INDEXING_ENDED_AT))
        val markAt = store.order.indexOf("setState:${IndexStateKeys.FIRST_INDEXING_ENDED_AT}")
        assertTrue(markAt >= 0)
        val earlier = listOf("savePools", "setIndexed", "saveAmounts", "saveTokens")
        assertTrue(
            earlier.all { store.order.indexOf(it) in 0 until markAt },
            "every earlier change is written before the mark: ${store.order}",
        )
        assertNotNull(store.storedPool(pool.address))
        assertTrue(store.storedTokens().containsKey(token))
    }

    @Test
    fun `stop with a failing store ends without waiting, and the saver logs the failed write at ERROR`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 1)

        val store = RecordingStore()
        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        val saverLogs = capture(dexagg.solana.indexer.store.Saver::class.java)
        indexer.start()
        waitFor("the first snapshot") { marketStore.current().pools.isNotEmpty() }

        indexer.saver.noteToken(StoredToken(mint(6), anchor, 6, "LATE", now))
        store.failWrites = true
        val started = System.nanoTime()
        indexer.stop()
        val took = Duration.ofNanos(System.nanoTime() - started)
        assertTrue(took < Duration.ofSeconds(10), "stop ended without waiting for the store: $took")
        assertTrue(
            saverLogs.list.any { it.level == Level.ERROR && it.formattedMessage.contains("could not be written") },
            "the saver logs the failed write: ${saverLogs.list.map { it.formattedMessage }}",
        )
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

    /** A stream that records its start and returns no live session. */
    private class FakeStream(
        private val onStart: () -> Unit = {},
    ) : PoolChangeStream {
        val started = AtomicBoolean(false)

        override fun start() {
            if (started.compareAndSet(false, true)) onStart()
        }

        override fun status(now: Instant) = emptyList<dexagg.solana.rpc.LiveStreamSession>()

        override fun close() {}
    }

    /** A real stream pool that sends every event to the indexer (which exists before the stream starts). */
    private fun newStreamTo(): StreamPool {
        val pool =
            StreamPool(
                listOf(StreamProvider("fake", RpcProviderKind.FREE, server.wsUrl)),
                listOf(
                    ProgramSubscription(
                        adapter.programId.toBase58(),
                        listOf(AccountFilter.DataSize(FakeDexAdapter.POOL_ACCOUNT_SIZE.toLong())),
                    ),
                ),
                StreamListener { event -> indexerRef!!.onStreamEvent(event) },
                clock,
                Duration.ofSeconds(1),
                Duration.ofSeconds(30),
            )
        stream = pool
        return pool
    }

    private var indexerRef: Indexer? = null

    private fun startWithStream(indexer: Indexer) {
        indexerRef = indexer
        indexer.start()
        waitFor("the stream is live") { stream!!.status(clock.instant()).isNotEmpty() }
    }

    private fun newIndexer(
        anchors: List<Pubkey>,
        stream: PoolChangeStream,
        store: IndexStore = RecordingStore(),
        liquidityLimitUsd: BigDecimal = BigDecimal("10000"),
        rpc: SolanaRpc = recording,
        fullReadTime: Duration = Duration.ofMinutes(20),
        discoveryRetryDelay: Duration = Duration.ofMinutes(1),
        priceInterval: Duration = Duration.ofSeconds(60),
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
                        anchorMints = anchors,
                        liquidityLimitUsd = liquidityLimitUsd,
                        fullReadTime = fullReadTime,
                        discoveryInterval = Duration.ofHours(6),
                        registrySweepTime = Duration.ofHours(24),
                        priceInterval = priceInterval,
                        publishInterval = Duration.ofSeconds(1),
                        readConcurrency = readConcurrency,
                    ),
                discoveryRetryDelay = discoveryRetryDelay,
            )
        indexerRef = created
        indexer = created
        return created
    }

    private fun newPool(
        mintA: Pubkey,
        mintB: Pubkey,
    ): Fixture {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        return Fixture(address, mintA, mintB, vaultA, vaultB)
    }

    private fun putPoolAccount(
        pool: Fixture,
        marker: Long,
        status: Int = 0,
    ) {
        server.putAccount(
            FakeAccount(
                pool.address.toBase58(),
                adapter.programId.toBase58(),
                1,
                false,
                FakeDexAdapter.poolAccountData(pool.mintA, pool.mintB, pool.vaultA, pool.vaultB, marker, pool.live, status),
            ),
        )
    }

    private fun changedAccount(
        pool: Fixture,
        marker: Long,
        status: Int = 0,
    ): Account =
        Account(
            adapter.programId.toBase58(),
            1,
            false,
            FakeDexAdapter.poolAccountData(pool.mintA, pool.mintB, pool.vaultA, pool.vaultB, marker, pool.live, status),
        )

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

    /** A saved pool and its saved tokens in [store]; [saveTokenB] `false` leaves the second token out. */
    private fun seedRestart(
        store: RecordingStore,
        pool: Fixture,
        mintA: Pubkey,
        mintB: Pubkey,
        amountA: BigInteger?,
        amountB: BigInteger?,
        indexed: Boolean,
        saveTokenB: Boolean = true,
        spotPrice: PriceFraction? = null,
    ) {
        store.failWrites = false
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
            listOf(StoredToken(mintA, dexagg.solana.dex.keys.ProgramIds.SPL_TOKEN, decimalsOf(mintA), symbolOf(mintA), now)),
        )
        if (saveTokenB) {
            store.saveTokens(
                listOf(StoredToken(mintB, dexagg.solana.dex.keys.ProgramIds.SPL_TOKEN, decimalsOf(mintB), symbolOf(mintB), now)),
            )
        }
        store.setState(IndexStateKeys.FIRST_INDEXING_ENDED_AT, now.toString())
        store.setState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString())
    }

    /** A fresh store for a restart test, with the last discovery time saved so no scan starts at once. */
    private fun restartStore(): RecordingStore =
        RecordingStore().also {
            it.setState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString())
        }

    private val mintDecimals = HashMap<Pubkey, Int>()
    private val mintSymbols = HashMap<Pubkey, String>()

    private fun decimalsOf(mint: Pubkey): Int = mintDecimals[mint] ?: 9

    private fun symbolOf(mint: Pubkey): String = mintSymbols[mint] ?: ""

    private fun mint(
        decimals: Int,
        symbol: String? = null,
    ): Pubkey {
        val mint = key()
        putMintAccount(mint, decimals)
        if (symbol != null) {
            mintSymbols[mint] = symbol
            val metadata = MetaplexMetadata.metadataAddress(mint)
            server.putAccount(
                FakeAccount(
                    metadata.toBase58(),
                    dexagg.solana.dex.keys.ProgramIds.METAPLEX_TOKEN_METADATA
                        .toBase58(),
                    1,
                    false,
                    metadataData(mint, symbol),
                ),
            )
        }
        return mint
    }

    /** A mint account of the fake server, with [decimals]; its token data is used by [seedRestart]. */
    private fun putMintAccount(
        mint: Pubkey,
        decimals: Int,
    ) {
        val data = ByteArray(82)
        data[44] = decimals.toByte()
        data[45] = 1
        server.putAccount(
            FakeAccount(
                mint.toBase58(),
                dexagg.solana.dex.keys.ProgramIds.SPL_TOKEN
                    .toBase58(),
                1,
                false,
                data,
            ),
        )
        mintDecimals[mint] = decimals
    }

    private fun metadataData(
        mint: Pubkey,
        symbol: String,
    ): ByteArray {
        val name = "Name".toByteArray(Charsets.UTF_8)
        val symbolBytes = symbol.toByteArray(Charsets.UTF_8)
        val data = ByteArray(1 + 32 + 32 + 4 + name.size + 4 + symbolBytes.size)
        data[0] = 4
        mint.toBytes().copyInto(data, 1 + 32)
        var at = 1 + 32 + 32
        putU32(data, at, name.size)
        at += 4
        name.copyInto(data, at)
        at += name.size
        putU32(data, at, symbolBytes.size)
        at += 4
        symbolBytes.copyInto(data, at)
        return data
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun putU32(
        data: ByteArray,
        offset: Int,
        value: Int,
    ) {
        for (i in 0 until 4) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun key(): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        Random(next++).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    private fun built(address: Pubkey): Boolean =
        indexer
            ?.indexedPools
            ?.view()
            ?.firstOrNull { it.address == address }
            ?.data is IndexedPoolData.Built

    private fun builtMarker(address: Pubkey): Long? {
        val data =
            indexer
                ?.indexedPools
                ?.view()
                ?.firstOrNull { it.address == address }
                ?.data
        if (data !is IndexedPoolData.Built) return null
        val pool: Pool = data.pool
        val result = pool.quote(pool.tokenA, BigInteger.ONE)
        return (result as? dexagg.core.market.QuoteResult.Filled)?.amountOut?.toLong()
    }

    private fun capture(loggerClass: Class<*>): ListAppender<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(loggerClass) as Logger
        val oldLevel = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        loggers.add {
            logger.detachAppender(appender)
            logger.level = oldLevel
        }
        return appender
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

    private companion object {
        /** A short price interval, so several price rounds pass inside a test (SOLANADEXA-110). */
        const val PRICE_INTERVAL_MILLIS = 100L
    }
}
