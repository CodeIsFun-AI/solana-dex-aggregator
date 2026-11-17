package dexagg.solana.indexer.indexed

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.core.market.QuoteResult
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import dexagg.solana.dex.pool.PoolDiscovery
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import dexagg.solana.dex.token.MetaplexMetadata
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.read.CLOCK_SYSVAR_ADDRESS
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.AmountUpdate
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.IndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.indexer.store.StoredPool
import dexagg.solana.indexer.store.StoredToken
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
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A clock the test moves by hand (technical standards 8). */
private class QaClock(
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
private class QaRecordingRpc(
    private val inner: SolanaRpc,
    private val clock: QaClock,
) : SolanaRpc by inner {
    class Call(
        val addresses: List<String>,
        val at: Instant,
    )

    val calls = CopyOnWriteArrayList<Call>()

    /** Called before every call with its number (from 1) and its addresses; a test may change the fake state. */
    @Volatile
    var beforeCall: ((Int, List<String>) -> Unit)? = null

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
        val number = calls.size + 1
        beforeCall?.invoke(number, addresses)
        calls.add(Call(addresses, clock.instant()))
        return inner.getMultipleAccounts(addresses, dataSlice)
    }
}

/** The fixed data of one fake pool: a status byte (0 = can swap), a marker, and the live accounts it names. */
private class QaPoolStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
    val status: Int,
    val marker: Long,
    val live: List<Pubkey>,
) : PoolStatic

/** One build of the fake adapter, with the context and the live accounts it got. */
private class QaBuild(
    val address: Pubkey,
    val context: BuildContext,
    val accounts: Map<Pubkey, SolanaAccount?>,
)

/**
 * A fake DEX adapter written for the QA tests only. It records every build and every `lastAccounts` it is given, so
 * the tests check the outside behaviour without trusting the Developer's test helpers.
 */
private class QaDexAdapter(
    override val dexName: String = "QA Fake DEX",
    override val programId: Pubkey = Pubkey.fromBytes(ByteArray(Pubkey.LENGTH) { 42 }),
) : DexAdapter {
    val builds = CopyOnWriteArrayList<QaBuild>()
    val lastAccountsSeen = ConcurrentHashMap<Pubkey, MutableList<Map<Pubkey, SolanaAccount?>>>()
    val failingLiveAccounts = ConcurrentHashMap.newKeySet<Pubkey>()

    override val discovery: PoolDiscovery = PoolDiscovery(POOL_ACCOUNT_SIZE, null, MINT_A, 64)

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        val data = account.data
        if (account.owner != programId || data.size < HEADER_SIZE) return null
        if (!data.copyOf(TAG_SIZE).contentEquals(TAG)) return null
        val mintA = Pubkey.fromBytes(data.copyOfRange(MINT_A, MINT_A + 32))
        val mintB = Pubkey.fromBytes(data.copyOfRange(MINT_B, MINT_B + 32))
        val vaultA = Pubkey.fromBytes(data.copyOfRange(VAULT_A, VAULT_A + 32))
        val vaultB = Pubkey.fromBytes(data.copyOfRange(VAULT_B, VAULT_B + 32))
        val status = data[STATUS].toInt()
        val marker = readU64(data, MARKER)
        val count = data[LIVE_COUNT].toInt()
        val live =
            (0 until count).map { index ->
                Pubkey.fromBytes(data.copyOfRange(LIVE_START + index * 32, LIVE_START + index * 32 + 32))
            }
        return QaPoolStatic(address, mintA, mintB, vaultA, vaultB, status, marker, live)
    }

    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> {
        if (static.address in failingLiveAccounts) throw IllegalStateException("the QA fake adapter cannot read them")
        lastAccountsSeen.computeIfAbsent(static.address) { CopyOnWriteArrayList() }.add(lastAccounts)
        return (static as QaPoolStatic).live
    }

    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        val fake = static as QaPoolStatic
        builds.add(QaBuild(fake.address, context, accounts))
        if (fake.status != 0) return BuildResult.Failed("the pool cannot swap")
        return BuildResult.Built(
            SolanaPool(
                address = fake.address,
                dex = dexName,
                mintA = fake.mintA,
                mintB = fake.mintB,
                mintDataA = context.mintDataA,
                mintDataB = context.mintDataB,
                dataTime = context.dataTime,
                epoch = context.epoch,
                math = MarkerMath(BigInteger.valueOf(fake.marker)),
            ),
        )
    }

    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? = null

    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? = null

    /** The swap gives the marker, whatever its input: the tests read the marker of the pool built last. */
    private class MarkerMath(
        private val out: BigInteger,
    ) : DexMath {
        override fun swap(
            netAmountIn: BigInteger,
            aToB: Boolean,
        ): DexMathResult = DexMathResult.Gross(out)
    }

    companion object {
        private const val TAG_SIZE = 8
        private const val MINT_A = 8
        private const val MINT_B = 40
        private const val VAULT_A = 72
        private const val VAULT_B = 104
        private const val STATUS = 136
        private const val MARKER = 137
        private const val LIVE_COUNT = 145
        private const val LIVE_START = 146
        private const val HEADER_SIZE = LIVE_START

        /** The size of a pool account with two live accounts. */
        const val POOL_ACCOUNT_SIZE = LIVE_START + 2 * 32

        /** The tag at the start of a QA fake pool account. */
        val TAG: ByteArray = "QAPOOL01".toByteArray(Charsets.US_ASCII)

        /** The account data of a pool that names [live] as its live accounts. */
        fun poolAccountData(
            mintA: Pubkey,
            mintB: Pubkey,
            vaultA: Pubkey,
            vaultB: Pubkey,
            marker: Long,
            live: List<Pubkey>,
            status: Int = 0,
        ): ByteArray {
            val data = ByteArray(LIVE_START + live.size * 32)
            TAG.copyInto(data, 0)
            mintA.toBytes().copyInto(data, MINT_A)
            mintB.toBytes().copyInto(data, MINT_B)
            vaultA.toBytes().copyInto(data, VAULT_A)
            vaultB.toBytes().copyInto(data, VAULT_B)
            data[STATUS] = status.toByte()
            for (i in 0 until 8) data[MARKER + i] = (marker ushr (8 * i)).toByte()
            data[LIVE_COUNT] = live.size.toByte()
            live.forEachIndexed { index, address -> address.toBytes().copyInto(data, LIVE_START + index * 32) }
            return data
        }

        private fun readU64(
            data: ByteArray,
            offset: Int,
        ): Long {
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
            return value
        }
    }
}

/** An [IndexStore] that counts its write calls, so a test proves that a part writes nothing itself. */
private class QaRecordingStore(
    private val inner: IndexStore,
) : IndexStore by inner {
    private val writes = AtomicInteger()

    val writeCalls: Int get() = writes.get()

    override fun savePools(pools: Collection<StoredPool>) {
        writes.incrementAndGet()
        inner.savePools(pools)
    }

    override fun removePools(addresses: Collection<Pubkey>) {
        writes.incrementAndGet()
        inner.removePools(addresses)
    }

    override fun saveAmounts(updates: Collection<AmountUpdate>) {
        writes.incrementAndGet()
        inner.saveAmounts(updates)
    }

    override fun setIndexed(
        addresses: Collection<Pubkey>,
        indexed: Boolean,
    ) {
        writes.incrementAndGet()
        inner.setIndexed(addresses, indexed)
    }

    override fun saveTokens(tokens: Collection<StoredToken>) {
        writes.incrementAndGet()
        inner.saveTokens(tokens)
    }

    override fun setState(
        key: String,
        value: String,
    ) {
        writes.incrementAndGet()
        inner.setState(key, value)
    }
}

/**
 * QA acceptance tests of SOLANADEXA-69 (the indexed pools part of architecture.md 7.6). They use the fake RPC server
 * (HTTP and stream), a fake DEX adapter written for these tests, the [Saver] with an in-memory `IndexStore`, and a
 * moved clock (technical standards 8). Each test names its scenario `Q-069-{n}` and the criterion it proves.
 */
class IndexedPoolsAcceptanceIntegrationTest {
    private val start = Instant.parse("2026-11-17T10:00:00Z")
    private val clock = QaClock(start)
    private val initialSlot = 1_000L
    private val epoch = 7L

    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var rpc: QaRecordingRpc
    private lateinit var innerStore: InMemoryIndexStore
    private lateinit var store: QaRecordingStore
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private lateinit var tokenData: TokenData
    private lateinit var queue: ReadQueue
    private lateinit var adapter: QaDexAdapter
    private lateinit var part: IndexedPools
    private var stream: StreamPool? = null
    private var nextKey = 1L

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        server.slot = initialSlot
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        rpc = QaRecordingRpc(client, clock)
        innerStore = InMemoryIndexStore()
        store = QaRecordingStore(innerStore)
        registry = PoolRegistry()
        saver = Saver(registry, store, clock)
        tokenData = TokenData(saver, clock)
        adapter = QaDexAdapter()
        putClock(ClockPoint(initialSlot, epoch, start))
    }

    @AfterEach
    fun tearDown() {
        stream?.close()
        if (::part.isInitialized) part.stop()
        if (::queue.isInitialized) queue.stop()
        if (::saver.isInitialized) saver.stop()
        if (::client.isInitialized) client.close()
        if (::server.isInitialized) server.stop()
    }

    // ---- Product acceptance criteria ----

    @Test
    fun `Q-069-1 SOLANADEXA-11 AC 5 a pool account sent on the stream gives a rebuilt pool with the new data and a new read time`() {
        newPart()
        part.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }

        startStream()
        server.setSlotTicks(20)
        waitFor("the stream is live") { stream!!.status(clock.instant()).isNotEmpty() }

        clock.advance(Duration.ofSeconds(5))
        server.slot = 2_000
        putPoolAccount(fixture, marker = 2)

        waitFor("the stream change rebuilds the pool") { builtMarker(fixture.address) == 2L }
        val data = assertIs<IndexedPoolData.Built>(viewOf(fixture.address).data)
        assertEquals(start.plusSeconds(5), data.readTime, "the new read time (5.4)")
        assertFalse(viewOf(fixture.address).changeWaits, "the mark is cleared after the build")
    }

    @Test
    fun `Q-069-2 SOLANADEXA-11 AC 9 with the stream in DROP mode a lost change is found within one full-read-time`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        part.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        startStream(drop = true)
        server.setSlotTicks(20)
        waitFor("the stream is live") { stream!!.status(clock.instant()).isNotEmpty() }
        server.slot = 2_000
        clock.advance(Duration.ofSeconds(5))
        putPoolAccount(fixture, marker = 2)
        assertEquals(1L, builtMarker(fixture.address), "the stream lost the change")

        clock.advance(Duration.ofSeconds(60))
        part.tick()
        waitFor("the full read finds the lost change") { builtMarker(fixture.address) == 2L }
    }

    // ---- Technical acceptance criteria ----

    @Test
    fun `Q-069-3 a lagging answer is read four times in all and then the pool keeps the change-waits mark`() {
        newPart()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()
        rpc.calls.clear()

        // Every answer stays at slot 400, below the change slot 1,500.
        server.slot = 400
        part.onAccountChanged(fixture.address, 1_500, changedAccount(fixture, marker = 2), clock.instant())

        waitFor("four reads") { rpc.calls.size == 4 }
        waitForQuiet()
        assertEquals(4, rpc.calls.size, "4 reads in all, no fifth")
        val view = viewOf(fixture.address)
        assertTrue(view.changeWaits, "the fourth lagging answer keeps the mark")
        assertEquals(1L, builtMarker(fixture.address), "the pool is not built from a lagging answer")
    }

    @Test
    fun `Q-069-4 a change at or below the held slot is ignored after a read after a waiting change and after a full read`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        part.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        // After a read: the held slot is the pool-account answer's context slot.
        val heldByRead = server.slot
        rpc.calls.clear()
        part.onAccountChanged(fixture.address, heldByRead, changedAccount(fixture, marker = 2), clock.instant())
        part.onAccountChanged(fixture.address, heldByRead - 1, changedAccount(fixture, marker = 2), clock.instant())
        waitForQuiet()
        assertEquals(0, rpc.calls.size, "no read for a change at or below the held slot")
        assertFalse(viewOf(fixture.address).changeWaits, "no mark for such a change")

        // After a change that waits: its slot is held too, while the pool waits for the full read.
        server.slot = 400
        part.onAccountChanged(fixture.address, 1_500, changedAccount(fixture, marker = 3), clock.instant())
        waitFor("four lagging reads") { rpc.calls.size == 4 }
        waitFor("the change waits") { viewOf(fixture.address).changeWaits }
        waitForQuiet()
        val callsAfterWaiting = rpc.calls.size
        part.onAccountChanged(fixture.address, 1_500, changedAccount(fixture, marker = 3), clock.instant())
        part.onAccountChanged(fixture.address, 1_499, changedAccount(fixture, marker = 3), clock.instant())
        waitForQuiet()
        assertEquals(callsAfterWaiting, rpc.calls.size, "no read for a change not newer than the waiting one")
        assertTrue(viewOf(fixture.address).changeWaits, "the waiting mark stays")

        // After a full read: the full read's slot is held too.
        server.slot = 5_000
        putPoolAccount(fixture, marker = 5)
        clock.advance(Duration.ofSeconds(60))
        part.tick()
        waitFor("the full read builds the pool") { builtMarker(fixture.address) == 5L }
        waitFor("the full read clears the mark") { !viewOf(fixture.address).changeWaits }
        val callsAfterFullRead = rpc.calls.size
        part.onAccountChanged(fixture.address, 5_000, changedAccount(fixture, marker = 6), clock.instant())
        part.onAccountChanged(fixture.address, 4_999, changedAccount(fixture, marker = 6), clock.instant())
        waitForQuiet()
        assertEquals(callsAfterFullRead, rpc.calls.size, "no read for a change at or below the full read's slot")
    }

    @Test
    fun `Q-069-5 the full read sends full calls and spreads its groups evenly over the full-read-time`() {
        newPart(fullReadTime = Duration.ofSeconds(100))
        val fixtures = (1..150).map { addPool(marker = it.toLong()) }
        part.start()
        fixtures.forEach { join(it) }
        waitFor("all 150 catch-up builds") { fixtures.all { builtMarker(it.address) != null } }
        waitForQuiet()
        rpc.calls.clear()
        adapter.builds.clear()

        clock.advance(Duration.ofSeconds(100))
        part.tick()
        waitFor("the first group is built") { adapter.builds.size >= 99 }
        val poolAddresses = fixtures.map { it.address.toBase58() }.toSet()
        val firstGroup =
            rpc.calls
                .flatMap { it.addresses }
                .filter { it in poolAddresses }
                .toSet()
        assertEquals(99, firstGroup.size, "a full group holds 99 pools")
        val lastGroup = poolAddresses - firstGroup
        assertEquals(51, lastGroup.size, "150 pools give a last group of 51")
        assertTrue(
            rpc.calls.none { call -> call.addresses.any { it in lastGroup } },
            "the last group waits for its even time",
        )
        assertTrue(rpc.calls.all { CLOCK_SYSVAR_ADDRESS in it.addresses }, "every full-read call holds the Clock sysvar")
        assertTrue(rpc.calls.all { it.addresses.size == 100 }, "every full group's call holds 100 addresses")
        assertTrue(rpc.calls.all { it.at == start.plusSeconds(100) }, "the first group goes at its even time")

        clock.advance(Duration.ofSeconds(50))
        part.tick()
        waitFor("all 150 full-read builds") { adapter.builds.size >= 150 }
        waitFor("the last group is read") { rpc.calls.any { call -> call.addresses.any { it in lastGroup } } }
        waitForQuiet()

        val lastGroupCalls = rpc.calls.filter { call -> call.addresses.any { it in lastGroup } }
        assertTrue(lastGroupCalls.all { it.at == start.plusSeconds(150) }, "the last group goes at its even time")
        assertTrue(rpc.calls.all { CLOCK_SYSVAR_ADDRESS in it.addresses }, "every call holds the Clock sysvar")
        val short = rpc.calls.filter { it.addresses.size != 100 }
        assertEquals(
            listOf(7, 52),
            short.map { it.addresses.size }.sorted(),
            "only the last group's pool-account call (51 + Clock) and its last live call (6 + Clock) are short",
        )
        val shortPoolAccount = short.single { call -> call.addresses.count { it in poolAddresses } == 51 }
        assertEquals(52, shortPoolAccount.addresses.size, "the last group's pool-account call holds 51 pools and the Clock")
        val shortLive = short.single { call -> call.addresses.none { it in poolAddresses } }
        assertEquals(7, shortLive.addresses.size, "the last live-account call of the last group holds 6 accounts and the Clock")
    }

    @Test
    fun `Q-069-6 a pool that cannot swap is a build failure and is not in the view as built`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        part.start()
        val fixture = addPool(marker = 1, status = 1)
        join(fixture)
        waitFor("the failed build") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
        assertEquals("the pool cannot swap", failed.reason)

        clock.advance(Duration.ofSeconds(60))
        part.tick()
        waitFor("a second build attempt") { adapter.builds.count { it.address == fixture.address } >= 2 }
        waitForQuiet()
        assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data, "a full read does not publish it either")
        assertTrue(viewOf(fixture.address).data !is IndexedPoolData.Built, "the view never shows it as built")
    }

    @Test
    fun `Q-069-7 a catch-up whose pool account is missing is a build failure with one WARN and does not repeat`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newPart(liveSessions = LiveSessionSource { sessions })
        part.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        server.removeAccount(fixture.address.toBase58())
        sessions = listOf(LiveSessionSource.Session("qa-new", start.plusSeconds(1)))
        val appender = attachWarnAppender()
        try {
            clock.advance(Duration.ofSeconds(10))
            val answerReceivedAt = clock.instant()
            part.tick()
            waitFor("the catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals("the pool account or the Clock sysvar is missing", failed.reason)
            assertEquals(answerReceivedAt, failed.readTime, "the answer's received time is the read time (5.4)")
            assertEquals(1, warnings(appender, fixture.address).size, "one WARN for the failure")

            val calls = rpc.calls.size
            clock.advance(Duration.ofSeconds(5))
            part.tick()
            waitForQuiet()
            assertEquals(calls, rpc.calls.size, "the next tick starts no new catch-up while the same session is live")
            assertEquals(1, warnings(appender, fixture.address).size, "no second WARN")
        } finally {
            detachWarnAppender(appender)
        }
    }

    @Test
    fun `Q-069-8 the second refresh passes the live accounts of the first one as lastAccounts`() {
        newPart()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }

        val seen = adapter.lastAccountsSeen.getValue(fixture.address)
        assertTrue(seen.first().isEmpty(), "the first read has no last accounts")

        server.slot = 4_000
        putPoolAccount(fixture, marker = 2)
        part.onAccountChanged(fixture.address, 4_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change build") { builtMarker(fixture.address) == 2L }

        val second = adapter.lastAccountsSeen.getValue(fixture.address)[1]
        assertEquals(fixture.live.toSet(), second.keys, "the second refresh gets the first read's live accounts")
        assertTrue(second.values.all { it != null }, "the live accounts of the first read are the ones read")
    }

    @Test
    fun `Q-069-9 every build context holds the epoch chain time and slot of the same Clock answer and never a null slot`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        val catchUpClock = ClockPoint(1_200, 9, start.plusSeconds(60))
        val changeClock = ClockPoint(2_000, 11, start.plusSeconds(120))
        val fullReadPoolClock = ClockPoint(2_500, 12, start.plusSeconds(150))
        val fullReadLiveClock = ClockPoint(3_000, 13, start.plusSeconds(180))

        // Catch-up: the pool-account answer holds the first Clock, the live-account answer the second.
        rpc.beforeCall = { number, _ -> if (number == 2) putClock(catchUpClock) }
        part.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()
        assertBuildContext(adapter.builds.last(), catchUpClock, "the catch-up")

        // Change: one Clock for the live-account answer.
        rpc.beforeCall = null
        putClock(changeClock)
        server.slot = 1_600
        part.onAccountChanged(fixture.address, 1_500, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change build") { builtMarker(fixture.address) == 2L }
        assertBuildContext(adapter.builds.last(), changeClock, "the change")

        // Full read: the pool-account answer holds one Clock and the live-account answer another. The build context
        // must hold one complete triple, never a mix of the two answers.
        putClock(fullReadPoolClock)
        server.slot = 1_700
        rpc.calls.clear()
        rpc.beforeCall = { number, _ -> if (number == 2) putClock(fullReadLiveClock) }
        clock.advance(Duration.ofSeconds(60))
        part.tick()
        waitFor("the full read build") { adapter.builds.size >= 3 }
        assertBuildContext(adapter.builds.last(), fullReadPoolClock, "the full read")

        assertTrue(adapter.builds.all { it.context.slot != null }, "no build context holds a null slot")
    }

    @Test
    fun `Q-069-10 a symbol read for an indexed pool is in the store after flush and the part writes nothing itself`() {
        newPart()
        val mintA = mint(symbol = "IDX")
        val mintB = mint()
        val fixture = addPool(mintA = mintA, mintB = mintB)
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        waitFor("the symbol is read") { tokenData.get(mintA)?.symbol == "IDX" }
        assertEquals("", tokenData.get(mintB)?.symbol, "a token with no metadata keeps an empty symbol")

        assertEquals(0, store.writeCalls, "the indexed pools make no write call to the IndexStore")
        assertTrue(innerStore.loadTokens().isEmpty(), "nothing is in the store before the saver's flush")
        assertTrue(saver.flush(), "the flush works")
        val saved = innerStore.loadTokens().associateBy { it.mint }
        assertEquals("IDX", saved[mintA]?.symbol, "the symbol is in the store after flush()")
        assertEquals("", saved[mintB]?.symbol)
    }

    // ---- More rules of 7.6 ----

    @Test
    fun `Q-069-11 the read time is the earliest received time of the answers used`() {
        newPart()
        val fixture = addPool(marker = 1)
        var number = 0
        // The live-account answer comes one second after the pool-account answer.
        rpc.beforeCall = { _, _ -> if (++number == 2) clock.advance(Duration.ofSeconds(1)) }
        join(fixture)
        waitFor("the catch-up build") { builtMarker(fixture.address) == 1L }
        assertEquals(
            start,
            adapter.builds
                .last()
                .context.dataTime,
            "the earliest of the answers used (5.4)",
        )
    }

    @Test
    fun `Q-069-12 the full read skips a pool whose pool-account answer is older than the one held`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        part.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        server.slot = 5_000
        putPoolAccount(fixture, marker = 2)
        part.onAccountChanged(fixture.address, 5_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change build") { builtMarker(fixture.address) == 2L }
        waitForQuiet()

        // The full read answers at slot 4,000, below the held 5,000: this round skips the pool.
        server.slot = 4_000
        putPoolAccount(fixture, marker = 3)
        clock.advance(Duration.ofSeconds(60))
        val buildsBefore = adapter.builds.size
        part.tick()
        waitForQuiet()
        assertEquals(buildsBefore, adapter.builds.size, "the older answer builds nothing")
        assertEquals(2L, builtMarker(fixture.address), "the held data stays")
    }

    @Test
    fun `Q-069-13 a catch-up runs when every live session started after the pool was read`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newPart(liveSessions = LiveSessionSource { sessions })
        part.start()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        sessions = listOf(LiveSessionSource.Session("older", start.minusSeconds(30)))
        rpc.calls.clear()
        part.tick()
        waitForQuiet()
        assertEquals(0, rpc.calls.size, "no catch-up while a session started before the read")

        sessions =
            listOf(
                LiveSessionSource.Session("new-a", start.plusSeconds(1)),
                LiveSessionSource.Session("new-b", start.plusSeconds(2)),
            )
        val buildsBefore = adapter.builds.count { it.address == fixture.address }
        part.tick()
        waitFor("the catch-up build") { adapter.builds.count { it.address == fixture.address } > buildsBefore }
    }

    @Test
    fun `Q-069-14 a pool that leaves the indexed set is forgotten with its live accounts`() {
        newPart()
        val fixture = addPool(marker = 1)
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        part.onChange(emptyList(), listOf(fixture.address))
        assertFalse(part.isIndexed(fixture.address), "the pool leaves the indexed set")
        assertTrue(part.view().none { it.address == fixture.address }, "the view holds no entry for it")

        rpc.calls.clear()
        part.onAccountChanged(fixture.address, 9_000, changedAccount(fixture, marker = 2), clock.instant())
        waitForQuiet()
        assertEquals(0, rpc.calls.size, "a change of a forgotten pool gives no read")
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

    /** The three values of one Clock sysvar answer; a build context must hold a complete triple from one answer. */
    private data class ClockPoint(
        val slot: Long,
        val epoch: Long,
        val chainTime: Instant,
    )

    private fun newPart(
        fullReadTime: Duration = Duration.ofMinutes(20),
        liveSessions: LiveSessionSource = LiveSessionSource.NONE,
    ): IndexedPools {
        queue = ReadQueue(rpc, clock)
        queue.start()
        part =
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
            )
        return part
    }

    private fun addPool(
        mintA: Pubkey = mint(),
        mintB: Pubkey = mint(),
        marker: Long = 1,
        status: Int = 0,
    ): Fixture {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        val live = listOf(key(), key())
        val fixture = Fixture(address, mintA, mintB, vaultA, vaultB, live)
        putPoolAccount(fixture, marker, status)
        live.forEach { putAccount(it, ByteArray(16)) }
        registry.add(PoolKeys(address, adapter.dexName, mintA, mintB, vaultA, vaultB))
        saver.noteNewPools(listOf(address))
        registry.setIndexed(address, true)
        return fixture
    }

    private fun join(fixture: Fixture) {
        part.onChange(listOf(fixture.address), emptyList())
    }

    private fun putPoolAccount(
        fixture: Fixture,
        marker: Long,
        status: Int = 0,
    ) {
        val data =
            QaDexAdapter.poolAccountData(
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
            QaDexAdapter.poolAccountData(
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

    private fun putClock(point: ClockPoint) {
        val data = ByteArray(40)
        putU64(data, 0, point.slot)
        putU64(data, 16, point.epoch)
        putU64(data, 32, point.chainTime.epochSecond)
        server.putAccount(FakeAccount(CLOCK_SYSVAR_ADDRESS, CLOCK_SYSVAR_ADDRESS, 1, false, data))
    }

    private fun key(): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        Random(nextKey++).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    private fun mint(symbol: String? = null): Pubkey {
        val mint = key()
        val data = ByteArray(82)
        data[44] = 6.toByte()
        data[45] = 1.toByte()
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
        if (symbol != null) {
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
        data[0] = 4.toByte()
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
                        listOf(AccountFilter.DataSize(QaDexAdapter.POOL_ACCOUNT_SIZE.toLong())),
                    ),
                ),
                { event ->
                    if (event is StreamEvent.AccountChanged) {
                        part.onAccountChanged(
                            Pubkey.fromBase58(event.address),
                            event.slot,
                            event.account,
                            event.receivedAt,
                        )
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

    private fun viewOf(address: Pubkey): IndexedPoolView = part.view().first { it.address == address }

    private fun builtMarker(address: Pubkey): Long? {
        val data = viewOf(address).data
        if (data !is IndexedPoolData.Built) return null
        val pool = data.pool
        val result = pool.quote(pool.tokenA, BigInteger.ONE)
        return (result as? QuoteResult.Filled)?.amountOut?.toLong()
    }

    private fun assertBuildContext(
        build: QaBuild,
        point: ClockPoint,
        mode: String,
    ) {
        assertEquals(point.epoch, build.context.epoch, "the epoch of $mode")
        assertEquals(point.chainTime, build.context.chainTime, "the chain time of $mode")
        assertEquals(point.slot, build.context.slot, "the slot of $mode")
        assertNotNull(build.context.slot, "the slot of $mode is never null")
    }

    private fun attachWarnAppender(): ListAppender<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return appender
    }

    private fun detachWarnAppender(appender: ListAppender<ILoggingEvent>) {
        val logger = LoggerFactory.getLogger(IndexedPools::class.java) as Logger
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun warnings(
        appender: ListAppender<ILoggingEvent>,
        address: Pubkey,
    ): List<ILoggingEvent> = appender.list.filter { it.level == Level.WARN && it.formattedMessage.contains(address.toBase58()) }

    /** Waits until no read of the indexed pools waits for its answer: a quiet moment for the call log. */
    private fun waitForQuiet() {
        waitFor("no read of the indexed pools is in flight") { !part.hasPendingReads() }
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
