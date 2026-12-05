package dexagg.solana.indexer.indexed

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.token.MetaplexMetadata
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.price.IndexedSetListener
import dexagg.solana.indexer.price.PriceRunner
import dexagg.solana.indexer.read.CLOCK_SYSVAR_ADDRESS
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.AccountFilter
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.ProgramSubscription
import dexagg.solana.rpc.RpcProviderKind
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.solana.rpc.StreamEvent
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
    @Volatile
    var now: Instant = start

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(by: Duration) {
        now = now.plus(by)
    }
}

/** An RPC that records every `getMultipleAccounts` call, with the time it was sent. */
private class RecordingRpc(
    private val inner: SolanaRpc,
    private val clock: MovableClock,
) : SolanaRpc by inner {
    class Call(
        val addresses: List<String>,
        val at: Instant,
        val slice: DataSlice?,
    )

    val calls = CopyOnWriteArrayList<Call>()

    /** Called before every call with its number (from 1) and its addresses; the tests may change the fake slot. */
    @Volatile
    var beforeCall: ((Int, List<String>) -> Unit)? = null

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        val index = calls.size + 1
        beforeCall?.invoke(index, addresses)
        calls.add(Call(addresses, clock.instant(), dataSlice))
        return inner.getMultipleAccounts(addresses, dataSlice)
    }
}

/**
 * Integration tests of the indexed pools (SOLANADEXA-69): the fake RPC server (HTTP and stream), a fake DEX adapter,
 * the [Saver] with the in-memory `IndexStore`, and a moved clock.
 */
class IndexedPoolsIntegrationTest {
    private val now = Instant.parse("2026-11-17T10:00:00Z")
    private val clock = MovableClock(now)
    private val genesisSlot = 1_000L
    private val epoch = 7L
    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var recording: RecordingRpc
    private lateinit var store: InMemoryIndexStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private lateinit var tokenData: TokenData
    private lateinit var queue: ReadQueue
    private lateinit var adapter: FakeDexAdapter
    private lateinit var indexedPools: IndexedPools
    private lateinit var priceRunner: PriceRunner

    /** The listener the price runner tells; set to the part once it exists. */
    private var indexedSetListener: IndexedSetListener = IndexedSetListener.NONE
    private var stream: StreamPool? = null
    private var next = 1L

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        server.slot = genesisSlot
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        recording = RecordingRpc(client, clock)
        store = InMemoryIndexStore()
        registry = PoolRegistry()
        saver = Saver(registry, store, clock)
        tokenData = TokenData(saver, clock)
        adapter = FakeDexAdapter()
        putClock()
    }

    @AfterEach
    fun tearDown() {
        stream?.close()
        if (::indexedPools.isInitialized) indexedPools.stop()
        if (::queue.isInitialized) queue.stop()
        if (::saver.isInitialized) saver.stop()
        if (::client.isInitialized) client.close()
        if (::server.isInitialized) server.stop()
    }

    private fun newIndexedPools(
        fullReadTime: Duration = Duration.ofMinutes(20),
        liveSessions: LiveSessionSource = LiveSessionSource.NONE,
        anchors: Set<Pubkey> = emptySet(),
        liquidityLimitUsd: BigDecimal = BigDecimal("10000"),
    ): IndexedPools {
        queue = ReadQueue(recording, clock)
        queue.start()
        priceRunner =
            PriceRunner(
                registry,
                saver,
                clock,
                anchors,
                liquidityLimitUsd,
                Duration.ofSeconds(60),
                tokenData,
                IndexedSetListener { joined, left -> indexedSetListener.onChange(joined, left) },
            )
        indexedPools =
            IndexedPools(
                registry,
                queue,
                tokenData,
                saver,
                clock,
                listOf<DexAdapter>(adapter),
                fullReadTime,
                Duration.ofHours(1),
                liveSessions,
                priceRunner,
            )
        indexedSetListener = indexedPools
        return indexedPools
    }

    // ---- Tests ----

    @Test
    fun `SOLANADEXA-11 AC 5 a stream change rebuilds the pool with the new data and a new read time`() {
        newIndexedPools()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        assertEquals(
            now,
            adapter.builds
                .last()
                .context.dataTime,
            "the read time of the first build",
        )
        assertBuildContext(adapter.builds.last())

        startStream()
        server.setSlotTicks(20)
        waitFor("the stream is live") { stream!!.status(clock.instant()).isNotEmpty() }

        clock.advance(Duration.ofSeconds(5))
        server.slot = 2_000
        putPoolAccount(fixture, marker = 2)

        waitFor("the changed pool is rebuilt") { builtMarker(fixture.address) == 2L }
        val rebuilt = adapter.builds.last()
        assertEquals(clock.instant(), rebuilt.context.dataTime, "the new read time (5.4)")
        assertBuildContext(rebuilt)
        assertFalse(viewOf(fixture.address).changeWaits, "the mark is cleared after the build")
    }

    @Test
    fun `SOLANADEXA-11 AC 9 a change that every stream lost is found by the full read within one full-read-time`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        val fixture = addPool(marker = 1)
        indexedPools.start()
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        // The stream is in DROP mode: it sends slot messages, never the changed pool account.
        startStream(drop = true)
        server.setSlotTicks(20)
        waitFor("the stream is live") { stream!!.status(clock.instant()).isNotEmpty() }
        server.slot = 2_000
        clock.advance(Duration.ofSeconds(5))
        putPoolAccount(fixture, marker = 2)
        assertEquals(1L, builtMarker(fixture.address), "the stream lost the change")

        clock.advance(Duration.ofSeconds(60))
        indexedPools.tick()
        waitFor("the full read finds the lost change") { builtMarker(fixture.address) == 2L }
    }

    @Test
    fun `a lagging answer whose context slot is below the change slot is read again`() {
        newIndexedPools()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()
        recording.calls.clear()

        // The first answer is at slot 400 (below the change slot 1,500), the second at slot 1,600.
        val number = AtomicInteger()
        recording.beforeCall = { _, _ ->
            server.slot = if (number.incrementAndGet() == 1) 400L else 1_600L
        }
        indexedPools.onAccountChanged(fixture.address, 1_500, changedAccount(fixture, marker = 2), clock.instant())

        waitFor("the pool is built from the second answer") { builtMarker(fixture.address) == 2L }
        assertEquals(2, recording.calls.size, "the lagging read is done again")
    }

    @Test
    fun `a change with a slot not above the held pool account slot is ignored, after a change that waits and after a full read`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }

        // After a read: the pool account slot held is the answer's context slot.
        val heldByRead = server.slot
        waitForQuiet()
        recording.calls.clear()
        indexedPools.onAccountChanged(fixture.address, heldByRead, changedAccount(fixture, marker = 2), clock.instant())
        indexedPools.onAccountChanged(fixture.address, heldByRead - 1, changedAccount(fixture, marker = 2), clock.instant())
        assertEquals(0, recording.calls.size, "no read for an old change")
        assertFalse(viewOf(fixture.address).changeWaits, "no mark for an old change")

        // A change that waits: the answer stays behind the change slot, so it is read four times and then waits.
        server.slot = 400
        indexedPools.onAccountChanged(fixture.address, 1_500, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("four lagging answers") { recording.calls.size == 4 }
        waitFor("the change waits") { viewOf(fixture.address).changeWaits }
        val callsAfterWaiting = recording.calls.size
        indexedPools.onAccountChanged(fixture.address, 1_500, changedAccount(fixture, marker = 3), clock.instant())
        indexedPools.onAccountChanged(fixture.address, 1_499, changedAccount(fixture, marker = 3), clock.instant())
        assertEquals(callsAfterWaiting, recording.calls.size, "no read for a change that is not newer")
        assertTrue(viewOf(fixture.address).changeWaits, "the waiting change keeps its mark")

        // After a full read.
        server.slot = 2_000
        putPoolAccount(fixture, marker = 5)
        clock.advance(Duration.ofSeconds(60))
        indexedPools.tick()
        waitFor("the full read builds the pool") { builtMarker(fixture.address) == 5L }
        waitFor("the full read clears the waiting mark") { !viewOf(fixture.address).changeWaits }
        val callsAfterFullRead = recording.calls.size
        indexedPools.onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 6), clock.instant())
        indexedPools.onAccountChanged(fixture.address, 1_999, changedAccount(fixture, marker = 6), clock.instant())
        assertEquals(callsAfterFullRead, recording.calls.size, "no read for a change at or below the full read's slot")
    }

    @Test
    fun `the full read sends full calls in groups spread evenly over the full-read-time`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(100))
        val fixtures = (1..150).map { addPool(marker = it.toLong()) }
        indexedPools.start()
        for (fixture in fixtures) join(fixture)
        waitFor("all 150 pools are built by the catch-ups") { fixtures.all { builtMarker(it.address) != null } }
        waitForQuiet()
        adapter.builds.clear()
        recording.calls.clear()

        clock.advance(Duration.ofSeconds(100))
        indexedPools.tick()
        waitFor("the first group is built") { adapter.builds.size >= 99 }
        val poolAddresses = fixtures.map { it.address.toBase58() }.toSet()
        val firstGroup =
            recording.calls
                .flatMap { it.addresses }
                .filter { it in poolAddresses }
                .toSet()
        assertEquals(99, firstGroup.size, "the first group holds 99 pools")
        val lastGroup = poolAddresses - firstGroup
        assertEquals(51, lastGroup.size)
        assertTrue(
            recording.calls.none { call -> call.addresses.any { it in lastGroup } },
            "the second group waits for its even time",
        )

        clock.advance(Duration.ofSeconds(50))
        indexedPools.tick()
        waitFor("all 150 pools are built by the full read") { adapter.builds.size >= 150 }
        waitFor("the second group is read") { recording.calls.any { call -> call.addresses.any { it in lastGroup } } }
        waitForQuiet()

        // Every full-read call holds 100 addresses (99 and the Clock sysvar), except the pool-account call of the last
        // group and the last live-account call of each group.
        assertTrue(recording.calls.all { CLOCK_SYSVAR_ADDRESS in it.addresses }, "every call holds the Clock sysvar")
        val short = recording.calls.filter { it.addresses.size != 100 }
        assertEquals(
            listOf(7, 52),
            short.map { it.addresses.size }.sorted(),
            "only the last group's pool-account call and its last live-account call hold fewer than 100",
        )
        assertTrue(
            short.any { it.addresses.size == 52 && it.addresses.count { address -> address in lastGroup } == 51 },
            "the short pool-account call is the last group's",
        )
        assertTrue(
            short.any { it.addresses.size == 7 && it.addresses.none { address -> address in poolAddresses } },
            "the short live-account call is the last one of the last group",
        )
        assertTrue(recording.calls.all { it.at >= now.plusSeconds(100) })
    }

    @Test
    fun `a pool that cannot swap is a build failure, is not in the view as built, and warns once`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            indexedPools.start()
            val fixture = addPool(marker = 1, status = 1)
            join(fixture)
            waitFor("the failed build") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals("the pool cannot swap", failed.reason)

            // A second refresh with the same failure gives no second warning line.
            clock.advance(Duration.ofSeconds(60))
            indexedPools.tick()
            waitFor("a second build attempt") { adapter.builds.count { it.address == fixture.address } >= 2 }
            val warnings = appender.list.filter { it.level == Level.WARN && it.formattedMessage.contains(fixture.address.toBase58()) }
            assertEquals(1, warnings.size, "one WARN line per pool until the failure changes")

            // A change that works brings the pool back.
            server.slot = 3_000
            putPoolAccount(fixture, marker = 2, status = 0)
            indexedPools.onAccountChanged(fixture.address, 3_000, changedAccount(fixture, marker = 2), clock.instant())
            waitFor("the pool is built again") { builtMarker(fixture.address) == 2L }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `the second refresh passes the live accounts of the first read as lastAccounts`() {
        newIndexedPools()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }

        val seen = adapter.lastAccountsSeen.getValue(fixture.address)
        assertTrue(seen.first().isEmpty(), "the first read has no last accounts")

        server.slot = 4_000
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 4_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change build") { builtMarker(fixture.address) == 2L }

        val second = adapter.lastAccountsSeen.getValue(fixture.address)[1]
        assertEquals(fixture.live.toSet(), second.keys, "the second refresh gets the first read's live accounts")
        assertTrue(second.values.all { it != null }, "the live accounts of the first read are the ones read")
    }

    @Test
    fun `every build context holds the epoch, the chain time, and the slot of the Clock sysvar of one answer`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        val fixture = addPool(marker = 1)
        indexedPools.start()
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        assertBuildContext(adapter.builds.last(), "catch-up")

        clock.advance(Duration.ofSeconds(60))
        indexedPools.tick()
        waitFor("the full read build") { adapter.builds.count { it.address == fixture.address } >= 2 }
        assertBuildContext(adapter.builds.last(), "full read")

        server.slot = 5_000
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 5_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change build") { builtMarker(fixture.address) == 2L }
        assertBuildContext(adapter.builds.last(), "change")
    }

    @Test
    fun `a catch-up runs when every live session started after the pool was read`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newIndexedPools(liveSessions = LiveSessionSource { sessions })
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        // A session that started before the read confirms the pool: no catch-up.
        sessions = listOf(LiveSessionSource.Session("older", now.minusSeconds(30)))
        recording.calls.clear()
        indexedPools.tick()
        waitForQuiet()
        assertEquals(0, recording.calls.size, "no catch-up while a session is older than the read")

        // Every live session started after the read: the pool needs a catch-up.
        sessions =
            listOf(
                LiveSessionSource.Session("new-a", now.plusSeconds(1)),
                LiveSessionSource.Session("new-b", now.plusSeconds(2)),
            )
        val buildsBefore = adapter.builds.count { it.address == fixture.address }
        indexedPools.tick()
        waitFor("the catch-up build") { adapter.builds.count { it.address == fixture.address } > buildsBefore }
    }

    @Test
    fun `a pool that leaves the indexed set is forgotten with its live accounts`() {
        newIndexedPools()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        indexedPools.onChange(emptyList(), listOf(fixture.address))
        assertFalse(indexedPools.isIndexed(fixture.address), "the pool leaves the indexed set")
        assertTrue(indexedPools.view().none { it.address == fixture.address }, "the view holds no entry for it")

        recording.calls.clear()
        indexedPools.onAccountChanged(fixture.address, 9_000, changedAccount(fixture, marker = 2), clock.instant())
        waitForQuiet()
        assertEquals(0, recording.calls.size, "a change of a pool that left gives no read")
    }

    @Test
    fun `the full read skips a pool whose pool account answer is older than the one held`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }

        // A change brings the held pool account slot to 5,000.
        server.slot = 5_000
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 5_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change build") { builtMarker(fixture.address) == 2L }
        waitForQuiet()

        // The full read answers at slot 4,000, below the held slot: the pool is skipped this round.
        server.slot = 4_000
        putPoolAccount(fixture, marker = 3)
        clock.advance(Duration.ofSeconds(60))
        val buildsBefore = adapter.builds.size
        indexedPools.tick()
        waitForQuiet()
        assertEquals(buildsBefore, adapter.builds.size, "the older answer does not build the pool")
        assertEquals(2L, builtMarker(fixture.address))
    }

    @Test
    fun `the read time is the earliest received time of the answers used`() {
        newIndexedPools()
        val fixture = addPool(marker = 1)
        val number = AtomicInteger()
        recording.beforeCall = { _, _ ->
            // The live-account answer comes one second after the pool-account answer.
            if (number.incrementAndGet() == 2) clock.advance(Duration.ofSeconds(1))
        }
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        assertEquals(
            now,
            adapter.builds
                .last()
                .context.dataTime,
            "the earliest of the answers used (5.4)",
        )
    }

    @Test
    fun `a symbol of a token of an indexed pool is saved by the saver, and the indexed pools write nothing themselves`() {
        newIndexedPools()
        val mintA = mint(6, metaplexSymbol = "IDX")
        val mintB = mint(6)
        val fixture = addPool(mintA = mintA, mintB = mintB)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitFor("the symbol is read") { tokenData.get(mintA)?.symbol == "IDX" }
        assertEquals("", tokenData.get(mintB)?.symbol, "a token with no metadata keeps an empty symbol")

        assertTrue(store.loadTokens().isEmpty(), "the indexed pools write nothing to the IndexStore themselves")
        assertTrue(saver.flush())
        val saved = store.loadTokens().associateBy { it.mint }
        assertEquals("IDX", saved[mintA]?.symbol, "the symbol is in the store after the saver's flush")
        assertEquals("", saved[mintB]?.symbol)
    }

    @Test
    fun `the change read time is the earliest of the stream message and the RPC answers`() {
        newIndexedPools()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        clock.advance(Duration.ofSeconds(5))
        val streamReceivedAt = clock.instant()
        clock.advance(Duration.ofSeconds(2))
        server.slot = 6_000
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 6_000, changedAccount(fixture, marker = 2), streamReceivedAt)

        waitFor("the change build") { builtMarker(fixture.address) == 2L }
        assertEquals(
            streamReceivedAt,
            adapter.builds
                .last()
                .context.dataTime,
            "the earliest received time: the stream message, not only the RPC answer (5.4)",
        )
    }

    @Test
    fun `a catch-up whose pool account is missing is a build failure with one WARN and does not repeat`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newIndexedPools(liveSessions = LiveSessionSource { sessions })
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        // The pool leaves the chain; a session that started after the read makes a catch-up due.
        server.removeAccount(fixture.address.toBase58())
        sessions = listOf(LiveSessionSource.Session("new", now.plusSeconds(1)))
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            clock.advance(Duration.ofSeconds(10))
            indexedPools.tick()
            waitFor("the catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals("the pool account or the Clock sysvar is missing", failed.reason)
            assertEquals(clock.instant(), failed.readTime, "the answer's received time (5.4)")
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN for the missing account")

            // The next ticks start no catch-up while the same session is live.
            val calls = recording.calls.size
            clock.advance(Duration.ofSeconds(5))
            indexedPools.tick()
            waitForQuiet()
            assertEquals(calls, recording.calls.size, "no new catch-up while the same session is live")
            assertEquals(1, warnings(appender, fixture.address).size, "no second WARN")
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `a pool account that does not decode in a full read is a build failure with one WARN`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        // The pool account no longer decodes (wrong tag): the full read must not keep the old pool as built.
        putAccount(fixture.address, ByteArray(FakeDexAdapter.POOL_ACCOUNT_SIZE))
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            clock.advance(Duration.ofSeconds(60))
            indexedPools.tick()
            waitFor("the full read failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals("the pool account does not decode", failed.reason)
            assertEquals(clock.instant(), failed.readTime, "the answer's received time (5.4)")
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN for the decode failure")
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `a liveAccounts failure in the first catch-up is a build failure with the answer's read time and one WARN`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newIndexedPools(liveSessions = LiveSessionSource { sessions })
        indexedPools.start()
        val fixture = addPool(marker = 1)
        adapter.failingLiveAccounts.add(fixture.address)
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            join(fixture)
            waitFor("the catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertTrue(
                failed.reason.contains("the live accounts cannot be listed"),
                "the reason names the live-account list: ${failed.reason}",
            )
            assertEquals(now, failed.readTime, "the pool-account answer's received time (5.4)")
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN for the failure")

            // The failing refresh sends no live-account read.
            val liveAddresses = fixture.live.map { it.toBase58() }.toSet()
            assertTrue(
                recording.calls.none { call -> call.addresses.any { it in liveAddresses } },
                "no live-account read after the failure",
            )

            // The read time ends the catch-up: no new read on the next tick, and no second WARN.
            val calls = recording.calls.size
            clock.advance(Duration.ofSeconds(5))
            indexedPools.tick()
            waitForQuiet()
            assertEquals(calls, recording.calls.size, "no new catch-up on the next tick")
            assertEquals(1, warnings(appender, fixture.address).size, "no second WARN")
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `a liveAccounts failure in a catch-up of a pool with data is a build failure and does not repeat`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newIndexedPools(liveSessions = LiveSessionSource { sessions })
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        sessions = listOf(LiveSessionSource.Session("new", now.plusSeconds(1)))
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            recording.calls.clear()
            clock.advance(Duration.ofSeconds(10))
            indexedPools.tick()
            waitFor("the catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals(clock.instant(), failed.readTime, "the new answer's received time (5.4)")
            assertNull(builtMarker(fixture.address), "the pool is not published as built")
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN for the failure")

            // The failing refresh sends no live-account read.
            val liveAddresses = fixture.live.map { it.toBase58() }.toSet()
            assertTrue(
                recording.calls.none { call -> call.addresses.any { it in liveAddresses } },
                "no live-account read after the failure",
            )

            // The read time ends the catch-up: no new one on every tick of this session.
            val calls = recording.calls.size
            clock.advance(Duration.ofSeconds(5))
            indexedPools.tick()
            waitForQuiet()
            assertEquals(calls, recording.calls.size, "no new catch-up while the same session is live")
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN until the failure changes")
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `a liveAccounts failure in a full read is a build failure and the next full read gives no second WARN`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            recording.calls.clear()
            clock.advance(Duration.ofSeconds(60))
            indexedPools.tick()
            waitFor("the full read failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals(clock.instant(), failed.readTime, "the pool-account answer's received time (5.4)")
            assertNull(builtMarker(fixture.address), "the pool is not published as built")
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN for the failure")

            // The failing refresh sends no live-account read.
            val liveAddresses = fixture.live.map { it.toBase58() }.toSet()
            assertTrue(
                recording.calls.none { call -> call.addresses.any { it in liveAddresses } },
                "no live-account read after the failure",
            )

            // The next full read reads the pool again and gives no second WARN.
            recording.calls.clear()
            clock.advance(Duration.ofSeconds(60))
            indexedPools.tick()
            waitFor("the next full read reads the pool") {
                recording.calls.any { call -> fixture.address.toBase58() in call.addresses }
            }
            waitForQuiet()
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN until the failure changes")
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `after a liveAccounts failure in a catch-up the next call gets an empty lastAccounts and a build works`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newIndexedPools(fullReadTime = Duration.ofSeconds(60), liveSessions = LiveSessionSource { sessions })
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        sessions = listOf(LiveSessionSource.Session("new", now.plusSeconds(1)))
        clock.advance(Duration.ofSeconds(10))
        indexedPools.tick()
        waitFor("the catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitForQuiet()

        // The adapter works again: the next full read builds the pool, and its liveAccounts call gets no last accounts.
        adapter.failingLiveAccounts.remove(fixture.address)
        clock.advance(Duration.ofSeconds(60))
        indexedPools.tick()
        waitFor("the full read builds the pool") { builtMarker(fixture.address) == 1L }
        val last = adapter.lastAccountsSeen.getValue(fixture.address).last()
        assertTrue(last.isEmpty(), "the failure leaves no live accounts for the next refresh (ADR-016)")
        assertIs<IndexedPoolData.Built>(viewOf(fixture.address).data, "the view gives the built pool again")
    }

    @Test
    fun `after a liveAccounts failure in a full read the next call gets an empty lastAccounts and a build works`() {
        newIndexedPools(fullReadTime = Duration.ofSeconds(60))
        indexedPools.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        clock.advance(Duration.ofSeconds(60))
        indexedPools.tick()
        waitFor("the full read failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitForQuiet()

        // The adapter works again: the next full read builds the pool, and its liveAccounts call gets no last accounts.
        adapter.failingLiveAccounts.remove(fixture.address)
        clock.advance(Duration.ofSeconds(60))
        indexedPools.tick()
        waitFor("the full read builds the pool") { builtMarker(fixture.address) == 1L }
        val last = adapter.lastAccountsSeen.getValue(fixture.address).last()
        assertTrue(last.isEmpty(), "the failure leaves no live accounts for the next refresh (ADR-016)")
        assertIs<IndexedPoolData.Built>(viewOf(fixture.address).data, "the view gives the built pool again")
    }

    @Test
    fun `after a liveAccounts failure in a change the next call gets an empty lastAccounts and a build works`() {
        newIndexedPools()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        recording.calls.clear()
        server.slot = 5_000
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 5_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitForQuiet()

        // The failing change sends no live-account read (7.6 "Live-account list fails").
        val liveAddresses = fixture.live.map { it.toBase58() }.toSet()
        assertTrue(
            recording.calls.none { call -> call.addresses.any { it in liveAddresses } },
            "no live-account read after the failure",
        )

        // The adapter works again: a higher change builds the pool, and its liveAccounts call gets no last accounts.
        adapter.failingLiveAccounts.remove(fixture.address)
        server.slot = 6_000
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 6_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change builds the pool") { builtMarker(fixture.address) == 2L }
        val last = adapter.lastAccountsSeen.getValue(fixture.address).last()
        assertTrue(last.isEmpty(), "the failure leaves no live accounts for the next refresh (ADR-016)")
    }

    // ---- Registry data (SOLANADEXA-105) ----

    @Test
    fun `after a change, a catch-up, and a full read the registry holds the priced vault amounts and the read time`() {
        val mintA = mint(6)
        val mintB = mint(6)
        newIndexedPools(fullReadTime = Duration.ofSeconds(60), anchors = setOf(mintA))
        val fixture = addPool(mintA = mintA, mintB = mintB)
        putVaultAmount(fixture.vaultA, 500)
        putVaultAmount(fixture.vaultB, 700)
        indexedPools.start()
        join(fixture)
        waitFor("the catch-up reads the amounts") { registry.get(fixture.address)?.amountA == BigInteger.valueOf(500) }
        // A refresh puts its results one after the other (7.6): wait for its end before checking that amount B is absent.
        waitForQuiet()

        val afterCatchUp = assertNotNull(registry.get(fixture.address))
        assertEquals(BigInteger.valueOf(500), afterCatchUp.amountA, "the amount of the priced vault")
        assertNull(afterCatchUp.amountB, "the amount of the vault of a token with no price is not put")
        assertEquals(now, afterCatchUp.amountsReadAt, "the read time of the catch-up (5.4)")

        // A change reads the live accounts again and puts the new amount.
        clock.advance(Duration.ofSeconds(5))
        server.slot = 2_000
        putVaultAmount(fixture.vaultA, 600)
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change puts the new amount") { registry.get(fixture.address)?.amountA == BigInteger.valueOf(600) }
        // A refresh puts its results one after the other (7.6): wait for its end before checking that amount B is absent.
        waitForQuiet()
        assertEquals(clock.instant(), registry.get(fixture.address)?.amountsReadAt, "the read time of the change")
        assertNull(registry.get(fixture.address)?.amountB, "the unpriced vault stays without an amount")

        // The full read puts the amount of its own refresh.
        clock.advance(Duration.ofSeconds(60))
        server.slot = 3_000
        putVaultAmount(fixture.vaultA, 800)
        putPoolAccount(fixture, marker = 3)
        indexedPools.tick()
        waitFor("the full read puts the new amount") { registry.get(fixture.address)?.amountA == BigInteger.valueOf(800) }
        assertEquals(clock.instant(), registry.get(fixture.address)?.amountsReadAt, "the read time of the full read")
    }

    @Test
    fun `a price source's spot price follows its last refresh and a pool with no spot price gets none`() {
        val mintA = mint(6)
        val mintB = mint(6)
        newIndexedPools(anchors = setOf(mintA, mintB))
        val concentrated = addPool(mintA = mintA, mintB = mintB)
        val constant = addPool(mintA = mintA, mintB = mintB)
        val notSource = addPool(mintA = mintA, mintB = mintB)
        registry.setSpotPrice(concentrated.address, PriceFraction(BigInteger.ONE, BigInteger.ONE))
        registry.setSpotPrice(constant.address, PriceFraction(BigInteger.ONE, BigInteger.ONE))
        adapter.spotPriceOf = { address, amounts ->
            when (address) {
                // A concentrated pool gives its price from the pool account, not from the vault amounts.
                concentrated.address -> PriceFraction(BigInteger.valueOf(99), BigInteger.ONE)

                // A constant-product pool gives reserve B / reserve A.
                constant.address -> PriceFraction(amounts.second, amounts.first)

                else -> PriceFraction(BigInteger.valueOf(123), BigInteger.ONE)
            }
        }
        putVaultAmount(concentrated.vaultA, 10)
        putVaultAmount(concentrated.vaultB, 20)
        putVaultAmount(constant.vaultA, 1_000)
        putVaultAmount(constant.vaultB, 5)
        putVaultAmount(notSource.vaultA, 30)
        putVaultAmount(notSource.vaultB, 40)

        listOf(concentrated, constant, notSource).forEach { join(it) }
        waitFor("the three catch-ups end") {
            listOf(concentrated, constant, notSource).all { builtMarker(it.address) != null }
        }
        waitForQuiet()
        assertEquals(
            PriceFraction(BigInteger.valueOf(99), BigInteger.ONE),
            registry.get(concentrated.address)?.spotPrice,
            "the concentrated source's price follows the refresh",
        )
        assertEquals(
            PriceFraction(BigInteger.valueOf(5), BigInteger.valueOf(1_000)),
            registry.get(constant.address)?.spotPrice,
            "the constant-product source's price follows both vault amounts of the refresh",
        )
        assertNull(registry.get(notSource.address)?.spotPrice, "a pool that is not a price source gets no price")

        // The next refresh moves the constant-product price, and a null result keeps the old one.
        clock.advance(Duration.ofSeconds(10))
        server.slot = 2_000
        putVaultAmount(constant.vaultA, 2_000)
        putPoolAccount(constant, marker = 2)
        indexedPools.onAccountChanged(constant.address, 2_000, changedAccount(constant, marker = 2), clock.instant())
        waitFor("the change puts the new amount") { registry.get(constant.address)?.amountA == BigInteger.valueOf(2_000) }
        // A refresh puts its results one after the other (7.6): wait for its end before checking the spot price.
        waitForQuiet()
        assertEquals(
            PriceFraction(BigInteger.valueOf(5), BigInteger.valueOf(2_000)),
            registry.get(constant.address)?.spotPrice,
            "the price follows the amounts of the last refresh",
        )

        val kept = assertNotNull(registry.get(constant.address)?.spotPrice)
        adapter.spotPriceOf = { _, _ -> null }
        clock.advance(Duration.ofSeconds(10))
        server.slot = 3_000
        putPoolAccount(constant, marker = 3)
        indexedPools.onAccountChanged(constant.address, 3_000, changedAccount(constant, marker = 3), clock.instant())
        waitFor("the change with no spot price") { registry.get(constant.address)?.amountsReadAt == clock.instant() }
        // A check that the old price is kept waits for the end of the refresh: its writes come one after the other (7.6).
        waitForQuiet()
        assertEquals(kept, registry.get(constant.address)?.spotPrice, "a null result keeps the old spot price")
    }

    @Test
    fun `a price source's spot price uses the vault amounts of this refresh also for a token with no price`() {
        val mintA = mint(6)
        val mintB = mint(6)
        newIndexedPools(anchors = setOf(mintA))
        val source = addPool(mintA = mintA, mintB = mintB)
        registry.setSpotPrice(source.address, PriceFraction(BigInteger.ONE, BigInteger.ONE))
        // An old registry amount for the unpriced token, as an earlier balance read may have left.
        registry.setAmounts(source.address, null, BigInteger.valueOf(5), now.minusSeconds(60))
        adapter.spotPriceOf = { _, amounts -> PriceFraction(amounts.second, amounts.first) }
        putVaultAmount(source.vaultA, 1_000)
        putVaultAmount(source.vaultB, 50)

        join(source)
        waitFor("the catch-up puts the spot price") {
            registry.get(source.address)?.spotPrice ==
                PriceFraction(BigInteger.valueOf(50), BigInteger.valueOf(1_000))
        }
        assertEquals(
            BigInteger.valueOf(5),
            registry.get(source.address)?.amountB,
            "the amount of the unpriced vault is still not put by this refresh",
        )
    }

    @Test
    fun `a refresh whose build fails still puts its amounts`() {
        val mintA = mint(6)
        val mintB = mint(6)
        newIndexedPools(anchors = setOf(mintA))
        val fixture = addPool(mintA = mintA, mintB = mintB, status = 1)
        putVaultAmount(fixture.vaultA, 777)
        join(fixture)
        waitFor("the failed build") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitFor("the amounts of the failed refresh") { registry.get(fixture.address)?.amountA == BigInteger.valueOf(777) }
        assertEquals(now, registry.get(fixture.address)?.amountsReadAt, "the read time of the failed refresh")
    }

    @Test
    fun `the indexed pools note the changed amounts to the saver and write nothing to the store themselves`() {
        val mintA = mint(6)
        val mintB = mint(6)
        newIndexedPools(anchors = setOf(mintA))
        val fixture = addPool(mintA = mintA, mintB = mintB)
        putVaultAmount(fixture.vaultA, 111)
        assertTrue(saver.flush(), "the pool is saved before the refresh")
        assertNull(storedPools()[fixture.address]?.amountA, "the pool is saved without an amount")

        join(fixture)
        waitFor("the catch-up puts the amount") { registry.get(fixture.address)?.amountA == BigInteger.valueOf(111) }
        waitForQuiet()

        assertNull(storedPools()[fixture.address]?.amountA, "the indexed pools write nothing to the store themselves")
        assertTrue(saver.flush(), "the note is written")
        assertEquals(BigInteger.valueOf(111), storedPools()[fixture.address]?.amountA, "the store holds the new amount")
        assertEquals(now, storedPools()[fixture.address]?.amountsReadAt, "the store holds the read time")
    }

    @Test
    fun `SOLANADEXA-11 AC 4 an indexed pool whose priced vault amount falls below the limit leaves the set at the next price round`() {
        val mintA = mint(6)
        val mintB = mint(6)
        newIndexedPools(anchors = setOf(mintA), liquidityLimitUsd = BigDecimal("100"))
        val fixture = addPool(mintA = mintA, mintB = mintB)
        // The balance reader's read made the pool above the limit first (7.5); it is not in the indexed set yet.
        registry.setIndexed(fixture.address, false)
        tokenData.put(mintA, dexagg.solana.dex.keys.ProgramIds.SPL_TOKEN, 6)
        registry.setAmounts(fixture.address, BigInteger.valueOf(200_000_000), null, now)
        putVaultAmount(fixture.vaultA, 200_000_000)
        priceRunner.runOnce()
        assertTrue(indexedPools.isIndexed(fixture.address), "the pool joins the indexed set")
        waitFor("the catch-up of the new indexed pool") { builtMarker(fixture.address) != null }
        waitForQuiet()

        // The priced vault amount falls below the limit; only the indexed pools part gets the change (7.3).
        clock.advance(Duration.ofSeconds(5))
        server.slot = 2_000
        putVaultAmount(fixture.vaultA, 50_000_000)
        putPoolAccount(fixture, marker = 2)
        indexedPools.onAccountChanged(fixture.address, 2_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change puts the lower amount") { registry.get(fixture.address)?.amountA == BigInteger.valueOf(50_000_000) }
        waitForQuiet()

        // The next price round uses the registry amount and makes no read; the pool leaves the set.
        recording.calls.clear()
        priceRunner.runOnce()
        assertTrue(recording.calls.isEmpty(), "the price round makes no read")
        assertFalse(registry.get(fixture.address)?.indexed ?: true, "the pool is no longer indexed")
        assertFalse(indexedPools.isIndexed(fixture.address), "the pool leaves the indexed set")
    }

    // ---- Fixtures ----

    private class Fixture(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
        val live: List<Pubkey>,
    )

    private fun addPool(
        mintA: Pubkey = mint(6),
        mintB: Pubkey = mint(6),
        marker: Long = 1,
        status: Int = 0,
    ): Fixture {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        // As the real adapters do, the live accounts hold both vaults.
        val live = listOf(vaultA, vaultB)
        val fixture = Fixture(address, mintA, mintB, vaultA, vaultB, live)
        putPoolAccount(fixture, marker, status)
        live.forEach { putAccount(it, ByteArray(16)) }
        registry.add(PoolKeys(address, adapter.dexName, mintA, mintB, vaultA, vaultB))
        saver.noteNewPools(listOf(address))
        registry.setIndexed(address, true)
        return fixture
    }

    private fun join(fixture: Fixture) {
        indexedPools.onChange(listOf(fixture.address), emptyList())
    }

    private fun putPoolAccount(
        fixture: Fixture,
        marker: Long,
        status: Int = 0,
    ) {
        val data =
            FakeDexAdapter.poolAccountData(
                fixture.mintA,
                fixture.mintB,
                fixture.vaultA,
                fixture.vaultB,
                marker,
                fixture.live,
                status,
            )
        server.putAccount(FakeAccount(fixture.address.toBase58(), adapter.programId.toBase58(), 1, false, data))
    }

    private fun changedAccount(
        fixture: Fixture,
        marker: Long,
        status: Int = 0,
    ): Account =
        Account(
            adapter.programId.toBase58(),
            1,
            false,
            FakeDexAdapter.poolAccountData(
                fixture.mintA,
                fixture.mintB,
                fixture.vaultA,
                fixture.vaultB,
                marker,
                fixture.live,
                status,
            ),
        )

    private fun putAccount(
        address: Pubkey,
        data: ByteArray,
        owner: Pubkey = adapter.programId,
    ) {
        server.putAccount(FakeAccount(address.toBase58(), owner.toBase58(), 1, false, data))
    }

    /** Puts a token account whose amount (the `u64` at bytes 64 to 71) is [amount] (7.5). */
    private fun putVaultAmount(
        vault: Pubkey,
        amount: Long,
    ) {
        val data = ByteArray(72)
        putU64(data, 64, amount)
        putAccount(vault, data)
    }

    /** The pools the store holds now, by address. */
    private fun storedPools(): Map<Pubkey, StoredPool> {
        val pools = ArrayList<StoredPool>()
        store.loadPools { pools.add(it) }
        return pools.associateBy { it.address }
    }

    private fun putClock() {
        val data = ByteArray(40)
        putU64(data, 0, genesisSlot)
        putU64(data, 16, epoch)
        putU64(data, 32, now.epochSecond)
        server.putAccount(FakeAccount(CLOCK_SYSVAR_ADDRESS, CLOCK_SYSVAR_ADDRESS, 1, false, data))
    }

    private fun key(): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        Random(next++).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    private fun mint(
        decimals: Int,
        metaplexSymbol: String? = null,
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
        if (metaplexSymbol != null) {
            val metadata = MetaplexMetadata.metadataAddress(mint)
            server.putAccount(
                FakeAccount(
                    metadata.toBase58(),
                    dexagg.solana.dex.keys.ProgramIds.METAPLEX_TOKEN_METADATA
                        .toBase58(),
                    1,
                    false,
                    metadataData(mint, metaplexSymbol),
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

    private fun startStream(drop: Boolean = false): StreamPool {
        if (drop) server.streamMode = dexagg.testsupport.fakerpc.StreamMode.DROP
        val pool =
            StreamPool(
                listOf(StreamProvider("fake", RpcProviderKind.FREE, server.wsUrl)),
                listOf(
                    ProgramSubscription(
                        adapter.programId.toBase58(),
                        listOf(AccountFilter.DataSize(FakeDexAdapter.POOL_ACCOUNT_SIZE.toLong())),
                    ),
                ),
                { event ->
                    if (event is StreamEvent.AccountChanged) {
                        indexedPools.onAccountChanged(Pubkey.fromBase58(event.address), event.slot, event.account, event.receivedAt)
                    }
                },
                clock,
                Duration.ofSeconds(1),
                Duration.ofSeconds(30),
            ).also { it.start() }
        stream = pool
        return pool
    }

    // ---- Reading the result ----

    private fun viewOf(address: Pubkey): IndexedPoolView = indexedPools.view().first { it.address == address }

    /** The `WARN` lines of [appender] that name [address]. */
    private fun warnings(
        appender: ListAppender<ILoggingEvent>,
        address: Pubkey,
    ): List<ILoggingEvent> = appender.list.filter { it.level == Level.WARN && it.formattedMessage.contains(address.toBase58()) }

    private fun builtMarker(address: Pubkey): Long? {
        val data = viewOf(address).data
        if (data !is IndexedPoolData.Built) return null
        val pool = data.pool
        val result = pool.quote(pool.tokenA, BigInteger.ONE)
        return (result as? QuoteResult.Filled)?.amountOut?.toLong()
    }

    private fun assertBuildContext(
        build: FakeBuild,
        mode: String = "the first build",
    ) {
        assertEquals(epoch, build.context.epoch, "the epoch of $mode")
        assertEquals(now, build.context.chainTime, "the chain time of $mode")
        assertEquals(genesisSlot, build.context.slot, "the slot of $mode")
        assertNotNull(build.context.slot, "the slot of $mode is never null")
    }

    /** Waits until no read of the indexed pools waits for its answer: a quiet moment for the call log. */
    private fun waitForQuiet() {
        waitFor("no read of the indexed pools is in flight") { !indexedPools.hasPendingReads() }
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.onSpinWait()
            Thread.sleep(2)
        }
    }
}
