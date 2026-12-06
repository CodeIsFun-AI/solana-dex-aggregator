package dexagg.solana.indexer.qa071

// QA acceptance tests for SOLANADEXA-71: the indexer's start, restart, and stream routing (architecture.md 7.8, 7.3,
// 7.5, 7.6, 7.10; ADR-024). The indexer has no HTTP API of its own (the app wires it in), so QA keeps these tests in
// acceptance-tests/ and the spec `solanadexa-71-indexer-start-restart.spec.ts` copies this file into a clean clone of
// the commit under test and runs it with Gradle.
//
// The tests use the product's outside contracts: Indexer.start()/stop(), the stream events the app gives to the
// indexer, the fake RPC server (HTTP and stream), the saved data of the IndexStore, and the published MarketStore
// snapshots. No mainnet. Every test name starts with its scenario ID.

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.core.market.MarketStore
import dexagg.core.market.Pool
import dexagg.core.market.TokenId
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.token.MetaplexMetadata
import dexagg.solana.indexer.Indexer
import dexagg.solana.indexer.IndexerSettings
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
import dexagg.solana.rpc.LiveStreamSession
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dexagg.solana.dex.keys.Network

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

/** An RPC that records every `getMultipleAccounts` call, in order, with its addresses, slice, and time. */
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
 * An RPC whose first [failures] scan calls fail, and that counts scan and first-pass calls (7.8 step 2). It records how
 * many scan calls had gone out when the first `getMultipleAccounts` call went out, so a test can prove that the first
 * pass starts only after the scan that worked.
 */
private class FailingScansRpc(
    private val inner: SolanaRpc,
    failures: Int,
) : SolanaRpc by inner {
    val scanCalls = AtomicInteger()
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
 * An RPC that gives one vault a different amount to the catch-up's live-account read than to every other read of the
 * same vault. So the test can tell the catch-up's amount from the "New price" read (7.5) that the restart step-3 price
 * run also sends, and the "New price" read can never make the test pass.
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
            clock && a in set && b in set -> setAmount(vaultA, catchUpAmount)
            a in set -> {
                setAmount(vaultA, savedAmount)
                Thread.sleep(NEW_PRICE_DELAY_MILLIS)
            }
            clock && pool.toBase58() in set -> Thread.sleep(CATCH_UP_DELAY_MILLIS)
        }
        return inner.getMultipleAccounts(addresses, dataSlice)
    }

    private companion object {
        const val NEW_PRICE_DELAY_MILLIS = 100L
        const val CATCH_UP_DELAY_MILLIS = 500L
    }
}

/** A store in memory whose writes can be made to fail, and that records the order of the writes that worked. */
private class RecordingStore(
    private val delegate: InMemoryIndexStore = InMemoryIndexStore(),
) : IndexStore by delegate {
    @Volatile var failWrites = false

    val order = CopyOnWriteArrayList<String>()

    private fun checkWrites() {
        if (failWrites) throw IndexStoreException("the QA store cannot write now")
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

    fun storedTokens(): Map<Pubkey, StoredToken> = delegate.loadTokens().associateBy { it.mint }

    fun state(key: String): String? = delegate.getState(key)
}

/** A stream that records its start and returns no live session. */
private class FakeStream(
    private val onStart: () -> Unit = {},
) : PoolChangeStream {
    val started = AtomicBoolean(false)

    override fun start() {
        if (started.compareAndSet(false, true)) onStart()
    }

    override fun status(now: Instant): List<LiveStreamSession> = emptyList()

    override fun close() {}
}

class Qa071IndexerTest {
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

    // ---- Q-071-25: the publisher reads the token data the other parts fill (7.7 "Token data") ----

    @Test
    fun `Q-071-25 the first snapshot after the first indexing holds every indexed pool, and the publisher logs no missing token`() {
        val anchor = mint(6)
        val firstToken = mint(9, "AAA")
        val secondToken = mint(9, "BBB")
        val first = newPool(anchor, firstToken)
        val second = newPool(anchor, secondToken)
        for (pool in listOf(first, second)) {
            putVaultAmount(pool.vaultA, 20_000_000_000L)
            putVaultAmount(pool.vaultB, 10)
            putPoolAccount(pool, marker = 1)
        }

        val publisherLogs = capture(Publisher::class.java)
        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream())
        indexer.start()

        waitFor("the first snapshot with both pools") {
            marketStore.current().pools.map { it.id.address }.toSet() ==
                setOf(first.address.toBase58(), second.address.toBase58())
        }
        val snapshot = marketStore.current()
        assertEquals(2, snapshot.pools.size, "every indexed pool built at step 5 is in the first snapshot")
        assertTrue(snapshot.pools.all { it.dataTime != null }, "the pools were built at step 5")
        assertNotNull(snapshot.token(TokenId("solana", firstToken.toBase58())))
        assertNotNull(snapshot.token(TokenId("solana", secondToken.toBase58())))
        assertTrue(
            publisherLogs.list.none { it.level == Level.WARN },
            "the publisher logs no missing token: ${publisherLogs.list.map { it.formattedMessage }}",
        )
    }

    // ---- Q-071-16: the first discovery scan pools get no liquidity check; a later pool gets one ----

    @Test
    fun `Q-071-16 on the very first start the first scan pools get no liquidity check while a later pool gets one`() {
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

        val vaultCalls = recording.calls.filter { pool.vaultA.toBase58() in it.addresses }
        assertEquals(1, vaultCalls.count { !it.hasClock }, "the first scan pool got no liquidity check")
        assertFalse(indexer.balanceReader.isCheckDue(pool.address))

        val laterMint = mint(6)
        val later = newPool(anchor, laterMint)
        assertTrue(indexer.discovery.addFromStream(later.address.toBase58(), changedAccount(later, marker = 2)))
        waitFor("the new pool waits for its liquidity check") { indexer.balanceReader.isCheckDue(later.address) }
    }

    // ---- Q-071-13: stream routing (7.3) ----

    @Test
    fun `Q-071-13 a stream change of an indexed pool makes one change read and no check, another pool one check, an unknown address is added`() {
        val anchor = mint(6)
        val indexedToken = mint(9)
        val plainToken = mint(9)
        val indexed = newPool(anchor, indexedToken)
        val plain = newPool(anchor, plainToken)
        for (pool in listOf(indexed, plain)) {
            putVaultAmount(pool.vaultA, if (pool === indexed) 20_000_000_000L else 10L)
            putVaultAmount(pool.vaultB, 10L)
            putPoolAccount(pool, marker = 1)
        }
        val store = restartStore()
        seedRestart(store, indexed, anchor, indexedToken, BigInteger.valueOf(20_000_000_000L), BigInteger.TEN, indexed = true)
        seedRestart(store, plain, anchor, plainToken, BigInteger.TEN, BigInteger.TEN, indexed = false)

        val indexer = newIndexer(anchors = listOf(anchor), stream = newStreamTo(), store = store)
        startWithStream(indexer)
        waitFor("the indexed pool is built") { built(indexed.address) }
        recording.calls.clear()

        // A change of the indexed pool: one change read (priority 1, with the Clock sysvar) and no liquidity check.
        server.slot = 2_000
        putPoolAccount(indexed, marker = 2)
        waitFor("the indexed pool is rebuilt") { builtMarker(indexed.address) == 2L }
        assertTrue(
            recording.calls.any { indexed.vaultA.toBase58() in it.addresses && it.hasClock },
            "the indexed pool gets its change read",
        )
        assertEquals(0, indexer.balanceReader.sendChecks(), "an indexed pool never gets a liquidity check")
        val indexedUntil = System.nanoTime() + Duration.ofSeconds(1).toNanos()
        while (System.nanoTime() < indexedUntil) {
            assertFalse(indexer.balanceReader.isCheckDue(indexed.address), "no check waits for the indexed pool")
            Thread.sleep(10)
        }

        // A change of a non-indexed registry pool: one liquidity check (a read without the Clock sysvar).
        recording.calls.clear()
        server.slot = 3_000
        putPoolAccount(plain, marker = 2)
        waitFor("the plain pool waits for a check") { indexer.balanceReader.isCheckDue(plain.address) }
        assertEquals(1, indexer.balanceReader.sendChecks())
        waitFor("the liquidity check is sent") {
            recording.calls.any { plain.vaultA.toBase58() in it.addresses && !it.hasClock }
        }
        assertFalse(
            recording.calls.any { plain.vaultA.toBase58() in it.addresses && it.hasClock },
            "a non-indexed pool gets no change read",
        )

        // An unknown address that decodePool accepts reaches the registry from the stream.
        val unknown = newPool(anchor, mint(6))
        putPoolAccount(unknown, marker = 3)
        waitFor("the unknown pool is in the registry") { indexer.registry.contains(unknown.address) }
        waitFor("the unknown pool waits for a check") { indexer.balanceReader.isCheckDue(unknown.address) }
    }

    // ---- Q-071-14: the read time of a change is the stream message's received time (5.4) ----

    @Test
    fun `Q-071-14 the read time of a pool built from a stream change is the stream received time when it is earlier`() {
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
        assertTrue(recording.calls.any { it.at == now }, "the RPC answer came later than the stream message")
    }

    // ---- Q-071-15: a pool joining the set gets a catch-up, a pool leaving gets no change read ----

    @Test
    fun `Q-071-15 a pool that joins the indexed set gets a catch-up and a pool that leaves gets no more change reads`() {
        val anchor = mint(6)
        val token = mint(9)
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 10)
        putPoolAccount(pool, marker = 1)

        val indexer = newIndexer(anchors = listOf(anchor), stream = FakeStream())
        indexer.start()
        waitFor("the first indexing ended") { marketStore.current().pools.isNotEmpty() }
        waitFor("the pool is built by its catch-up") { built(pool.address) }

        // It leaves the indexed set at the next price round; a change of it then adds no change read.
        indexer.registry.setAmounts(pool.address, BigInteger.ONE, BigInteger.ONE, now)
        indexer.registry.setSpotPrice(pool.address, null)
        indexer.priceRunner.runOnce()
        assertFalse(indexer.registry.get(pool.address)!!.indexed, "the pool left the set")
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
        // A change read goes out only after the read queue's fill wait (up to 200 ms): watch longer than that.
        val until = System.nanoTime() + Duration.ofSeconds(1).toNanos()
        while (System.nanoTime() < until) {
            assertTrue(
                recording.calls.none { it.hasClock && pool.vaultA.toBase58() in it.addresses },
                "a pool that left the set gets no more change reads: ${recording.calls}",
            )
            Thread.sleep(10)
        }
    }

    // ---- Q-071-17: the price runner reaches the indexed pools in the indexer's own wiring (R1-2 of 105) ----

    @Test
    fun `Q-071-17 an anchor vault amount of a stream change reaches the registry through the indexer wiring`() {
        // Mint A is an anchor mint other than wrapped SOL; only the price runner plus this link knows it has a price.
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
        assertEquals(receivedAt, indexer.registry.get(indexed.address)!!.amountsReadAt, "the read time of the refresh")
    }

    // ---- Q-071-18: a restart prices token X from the saved source spot price, and the catch-up amount wins ----

    @Test
    fun `Q-071-18 a restart prices token X from saved data and the catch-up amount replaces the saved amount`() {
        val anchor = mint(6)
        val x = mint(9)
        val source = newPool(anchor, x)
        val indexed = newPool(x, anchor)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 0)
        putPoolAccount(source, marker = 1)
        putVaultAmount(indexed.vaultA, 222L)
        putVaultAmount(indexed.vaultB, 20_000_000_000L)
        putPoolAccount(indexed, marker = 1)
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
        waitFor("the saved X amount is loaded") {
            indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(111L)
        }
        waitFor("the X vault amount from the catch-up") {
            indexer.registry.get(indexed.address)?.amountA == BigInteger.valueOf(222L) && built(indexed.address)
        }
        assertTrue(indexer.priceRunner.pricedTokens().contains(x), "the price runner priced X before the catch-up")
    }

    // ---- Q-071-19: a restart keeps a saved indexed pool whose value comes only from wrapped SOL (R1-1) ----

    @Test
    fun `Q-071-19 a restart keeps a saved indexed pool whose value comes only from wrapped SOL`() {
        val anchor = mint(6)
        val sol = Pubkey.fromBase58("So11111111111111111111111111111111111111112")
        putMintAccount(sol, 9)
        val token = mint(9, "TOK")
        val source = newPool(anchor, sol)
        val indexed = newPool(sol, token)
        putVaultAmount(source.vaultA, 2_000_000_000L)
        putVaultAmount(source.vaultB, 1_000_000_000L)
        putPoolAccount(source, marker = 1)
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

        waitFor("the price run at restart") { indexer.priceRunner.lastRunAt != null }
        assertTrue(indexer.registry.get(indexed.address)!!.indexed, "the pool stays indexed after step 3")
        waitFor("the first snapshot after the restart") { marketStore.current().pools.isNotEmpty() }
        val snapshot = marketStore.current()
        assertNotNull(
            snapshot.pools.find { it.id.address == indexed.address.toBase58() },
            "the saved pool is in the snapshot after step 3",
        )
        assertNotNull(snapshot.token(TokenId("solana", sol.toBase58())), "the tokens of the pool are found")
        assertNotNull(snapshot.token(TokenId("solana", token.toBase58())), "the tokens of the pool are found")

        waitFor("the catch-up builds the pool") { built(indexed.address) }
        assertNotNull(
            marketStore.current().pools.find { it.id.address == indexed.address.toBase58() },
            "the pool is in the snapshot after its catch-up too",
        )
        assertTrue(indexer.saver.flush())
        assertTrue(store.storedPool(indexed.address)!!.indexed, "indexed = false is never saved for it")
    }

    // ---- Q-071-5: a restart uses a new full-read-time (SOLANADEXA-11 AC 3) ----

    @Test
    fun `Q-071-5 a restart with a new full read time reads the indexed pool again in that time`() {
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

        // The new full read time is 2 s; the default 20 min would not read the pool again in this test.
        clock.advance(Duration.ofSeconds(2))
        indexer.indexedPools.tick()
        waitFor("the full read of the pool") {
            recording.calls.any { pool.address.toBase58() in it.addresses }
        }
    }

    // ---- Q-071-21 and Q-071-22: the saver writes a changed spot price with no amount change (ADR-024) ----

    @Test
    fun `Q-071-21 a stream change of a price source saves its new spot price even though no amount changed`() {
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
    fun `Q-071-22 a refresh of an indexed pool saves a changed spot price even though no amount changed`() {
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
        assertTrue(indexer.saver.flush())
        assertEquals(changed, store.storedPool(pool.address)?.spotPrice, "the spot price is saved")
        assertEquals(BigInteger.valueOf(20_000_000_000L), store.storedPool(pool.address)?.amountA, "the amount did not change")
    }

    // ---- Q-071-23 and Q-071-24: the very first start with a failed scan (7.8 step 2) ----

    @Test
    fun `Q-071-23 the first start waits for a failed DEX scan and the pools of that scan get no liquidity check`() {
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

        // The first pass starts only after the scan that worked: while no second scan went out, the first pass has
        // neither ended nor sent a getMultipleAccounts read.
        while (flaky.scanCalls.get() < 2) {
            assertFalse(indexer.balanceReader.isFirstPassEnded, "the first pass starts only after the scan worked")
            assertEquals(-1, flaky.scanCallsAtFirstRead.get(), "the first pass starts only after the scan worked")
            Thread.sleep(2)
        }
        waitFor("the first pass read") { flaky.scanCallsAtFirstRead.get() >= 0 }
        assertTrue(flaky.scanCallsAtFirstRead.get() >= 2, "the first pass starts only after the scan worked")

        waitFor("the first indexing ended") { marketStore.current().pools.isNotEmpty() }
        waitFor("the mark is saved") { store.state(IndexStateKeys.FIRST_INDEXING_ENDED_AT) != null }
        assertTrue(flaky.scanCalls.get() >= 2, "the failed DEX was scanned again")

        // The pool of that scan gets no liquidity check. The balance reader sends due checks only every 5 s after
        // start(), so watch the due state past one send (7.5).
        assertFalse(indexer.balanceReader.isCheckDue(pool.address), "the first scan pool got no liquidity check")
        val until = System.nanoTime() + Duration.ofSeconds(6).toNanos()
        while (System.nanoTime() < until) {
            assertFalse(indexer.balanceReader.isCheckDue(pool.address), "the first scan pool got no liquidity check")
            Thread.sleep(10)
        }
    }

    @Test
    fun `Q-071-24 stop during the wait of the first start ends it at once and notes no mark`() {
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

    // ---- Q-071-26: the first snapshot after a restart (7.8 steps 1 and 2) ----

    @Test
    fun `Q-071-26 a restart publishes the saved pools at once with saved symbols, and a missing token pool only after its catch-up`() {
        val anchor = mint(6)
        val tokenA = mint(9, "A1")
        val tokenB = mint(9)
        val saved = newPool(anchor, tokenA)
        val missing = newPool(anchor, tokenB)
        for (pool in listOf(saved, missing)) {
            putPoolAccount(pool, marker = 1)
            putVaultAmount(pool.vaultA, 20_000_000_000L)
            putVaultAmount(pool.vaultB, 10)
        }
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
        assertEquals("A1", first.token(TokenId("solana", tokenA.toBase58()))?.symbol, "the saved symbol")
        assertNull(
            first.pools.find { it.id.address == missing.address.toBase58() },
            "a saved pool whose token is not saved is left out of the first snapshot",
        )

        waitFor("the missing pool is published after its catch-up") {
            marketStore.current().pools.any { it.id.address == missing.address.toBase58() }
        }
    }

    // ---- Q-071-11 and Q-071-12: a store that fails ----

    @Test
    fun `Q-071-11 with the store failing at step 5 the mark waits and a later flush writes it after every earlier change`() {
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
    fun `Q-071-12 stop with a failing store ends without waiting and the saver logs the failed write at ERROR`() {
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

    private var indexerRef: Indexer? = null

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
                        priceInterval = Duration.ofSeconds(60),
                        publishInterval = Duration.ofSeconds(1),
                        readConcurrency = 6,
                    ),
                network = Network.MAINNET,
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

    private fun restartStore(): RecordingStore = RecordingStore().also { it.setState(IndexStateKeys.LAST_DISCOVERY_AT, now.toString()) }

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
                    dexagg.solana.dex.keys.ProgramIds.METAPLEX_TOKEN_METADATA.toBase58(),
                    1,
                    false,
                    metadataData(mint, symbol),
                ),
            )
        }
        return mint
    }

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
                dexagg.solana.dex.keys.ProgramIds.SPL_TOKEN.toBase58(),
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
}
