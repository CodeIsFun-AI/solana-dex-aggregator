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
import java.util.concurrent.atomic.AtomicBoolean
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
        // The source pool gives X its price: 2,000 USD of the anchor token and a known spot price.
        val store = restartStore()
        seedRestart(store, source, anchor, x, BigInteger.valueOf(2_000_000_000L), null, indexed = false)
        seedRestart(store, indexed, x, anchor, BigInteger.valueOf(111L), BigInteger.valueOf(20_000_000_000L), indexed = true)

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream(), store = store)
        // The spot price of a source pool is not saved (7.10); a running source has it, so the restart test gives it.
        indexer.registry.add(PoolKeys(source.address, adapter.dexName, anchor, x, source.vaultA, source.vaultB))
        indexer.registry.setAmounts(source.address, BigInteger.valueOf(2_000_000_000L), null, now)
        indexer.registry.setSpotPrice(source.address, PriceFraction(BigInteger.ONE, BigInteger.ONE))

        indexer.start()
        waitFor("the X vault amount from the catch-up") {
            indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(222L)
        }
        assertTrue(indexer.priceRunner.pricedTokens().contains(x), "the price runner priced X before the catch-up")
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
        assertEquals(0, recording.calls.size, "a pool that left the set gets no more change reads")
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
    ): Indexer {
        val created =
            Indexer(
                store = store,
                rpc = recording,
                stream = stream,
                adapters = listOf<DexAdapter>(adapter),
                marketStore = marketStore,
                clock = clock,
                settings =
                    IndexerSettings(
                        anchorMints = anchors,
                        liquidityLimitUsd = liquidityLimitUsd,
                        fullReadTime = Duration.ofMinutes(20),
                        discoveryInterval = Duration.ofHours(6),
                        registrySweepTime = Duration.ofHours(24),
                        priceInterval = Duration.ofSeconds(60),
                        publishInterval = Duration.ofSeconds(1),
                        readConcurrency = 6,
                    ),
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
    ) {
        store.failWrites = false
        store.savePools(
            listOf(StoredPool(pool.address, adapter.dexName, mintA, mintB, pool.vaultA, pool.vaultB, amountA, amountB, now, indexed)),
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
}
