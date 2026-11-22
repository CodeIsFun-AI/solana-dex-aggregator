package dexagg.solana.indexer.qa107

// QA acceptance tests for SOLANADEXA-107: a failed live-account list is a build failure in every refresh
// (architecture.md 7.6 "Live-account list fails", 5.4, 7.8 step 5, 11; ADR-016). QA wrote the scenarios from the
// task's acceptance criteria before reading the implementation.
//
// The indexed pools have no HTTP API, so the tests use their public Kotlin API (IndexedPools, ReadQueue), the fake RPC
// server (architecture.md 4.4), a fake DEX adapter written for these tests, the Saver with an in-memory IndexStore, a
// moved clock, and Logback's ListAppender for the WARN lines (ADR-018). Each test names its scenario `Q-107-{n}` and
// the criterion it proves.
//
// Scenarios:
//   Q-107-1  Product (SOLANADEXA-11 AC 11, 7.8 step 5): a first catch-up of a pool with no read time whose
//            `liveAccounts` fails gives `Failed`, not "no data yet", with the pool-account answer's received time.
//   Q-107-2  A catch-up of a pool with data, after its sessions were lost, whose `liveAccounts` fails gives `Failed`
//            with the new answer's received time; the next ticks start no new catch-up; one WARN in all.
//   Q-107-3  A full read whose `liveAccounts` fails gives `Failed` with the pool-account answer's received time; the
//            next full read reads the pool again and logs no second WARN.
//   Q-107-4  A change whose `liveAccounts` fails sends no live-account read (request log).
//   Q-107-5  After a `liveAccounts` failure in a change, the next call of the pool gets an empty `lastAccounts`, and
//            the next refresh with a working adapter builds the pool.
//   Q-107-6  The same after a `liveAccounts` failure in a catch-up: the next full read gets an empty `lastAccounts`
//            and builds the pool.
//   Q-107-7  The same after a `liveAccounts` failure in a full read.
//   Q-107-8  A catch-up whose pool-account answer is below the slot already held does nothing on a `liveAccounts`
//            failure, as for a missing pool account: the built pool and its read time stay, with no WARN.
//   Q-107-9  One WARN per pool until the failure changes: a working build clears it, and a later failure warns again.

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
import dexagg.solana.indexer.balance.TokenData
import dexagg.solana.indexer.indexed.IndexedPoolData
import dexagg.solana.indexer.indexed.IndexedPoolView
import dexagg.solana.indexer.indexed.IndexedPools
import dexagg.solana.indexer.indexed.LiveSessionSource
import dexagg.solana.indexer.read.CLOCK_SYSVAR_ADDRESS
import dexagg.solana.indexer.read.ReadQueue
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.InMemoryIndexStore
import dexagg.solana.indexer.store.Saver
import dexagg.solana.rpc.Account
import dexagg.solana.rpc.DataSlice
import dexagg.solana.rpc.MultipleAccountsResult
import dexagg.solana.rpc.SolanaRpc
import dexagg.solana.rpc.SolanaRpcClient
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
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
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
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

    override fun getMultipleAccounts(
        addresses: List<String>,
        dataSlice: DataSlice?,
    ): MultipleAccountsResult {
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

/** A fake DEX adapter written for the QA tests only. It records every build and every `lastAccounts` it is given. */
private class QaDexAdapter(
    override val dexName: String = "QA Fake DEX",
    override val programId: Pubkey = Pubkey.fromBytes(ByteArray(Pubkey.LENGTH) { 42 }),
) : DexAdapter {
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

/**
 * QA acceptance tests of SOLANADEXA-107. Each test name starts with its scenario ID `Q-107-{n}` and names the
 * criterion it proves. The tests read the product only from the outside: its public API, its requests on the fake
 * server, its view, and its log lines.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Qa107LiveAccountsFailureTest {
    private val start = Instant.parse("2026-11-18T10:00:00Z")
    private val clock = QaClock(start)
    private val initialSlot = 1_000L
    private val epoch = 7L

    private lateinit var server: FakeRpcServer
    private lateinit var client: SolanaRpcClient
    private lateinit var rpc: QaRecordingRpc
    private lateinit var registry: PoolRegistry
    private lateinit var saver: Saver
    private lateinit var tokenData: TokenData
    private lateinit var queue: ReadQueue
    private lateinit var adapter: QaDexAdapter
    private lateinit var part: IndexedPools
    private var nextKey = 1L

    @BeforeEach
    fun setUp() {
        server = FakeRpcServer.start()
        server.slot = initialSlot
        client = SolanaRpcClient("fake", server.url, Duration.ofSeconds(30))
        rpc = QaRecordingRpc(client, clock)
        registry = PoolRegistry()
        saver = Saver(registry, InMemoryIndexStore(), clock)
        tokenData = TokenData(saver, clock)
        adapter = QaDexAdapter()
        part =
            IndexedPools(
                registry,
                ReadQueue(rpc, clock).also {
                    queue = it
                    it.start()
                },
                tokenData,
                saver,
                clock,
                listOf<DexAdapter>(adapter),
                Duration.ofMinutes(20),
                Duration.ofHours(1),
                LiveSessionSource.NONE,
            )
        putClock(ClockPoint(initialSlot, epoch, start))
    }

    @AfterEach
    fun tearDown() {
        if (::part.isInitialized) part.stop()
        if (::queue.isInitialized) queue.stop()
        if (::saver.isInitialized) saver.stop()
        if (::client.isInitialized) client.close()
        if (::server.isInitialized) server.stop()
    }

    @Test
    fun `Q-107-1 SOLANADEXA-11 AC 11 a first catch-up whose liveAccounts fails gives Failed not no data yet with the answer's read time`() {
        part.start()
        val fixture = addPool()
        adapter.failingLiveAccounts.add(fixture.address)
        clock.advance(Duration.ofSeconds(10))
        val answerReceivedAt = clock.instant()
        val logs = attachWarnAppender()
        try {
            join(fixture)
            waitFor("the first catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()

            val data = viewOf(fixture.address).data
            val failed = assertIs<IndexedPoolData.Failed>(data, "the first catch-up ends Failed, not no data yet")
            assertEquals(answerReceivedAt, failed.readTime, "the pool-account answer's received time is the read time (5.4)")
            assertTrue(
                part.view().none { it.data is IndexedPoolData.NoDataYet },
                "7.8 step 5: no indexed pool stays no data yet, so the first start can end",
            )
            assertEquals(1, warnings(logs, fixture.address).size, "one WARN for the failure")
        } finally {
            detachWarnAppender(logs)
        }
    }

    @Test
    fun `Q-107-2 a catch-up of a pool with data after its sessions were lost gives Failed and does not repeat on every tick`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newPart(liveSessions = LiveSessionSource { sessions })
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        sessions = listOf(LiveSessionSource.Session("qa-new", start.plusSeconds(1)))
        val logs = attachWarnAppender()
        try {
            rpc.calls.clear()
            clock.advance(Duration.ofSeconds(10))
            val answerReceivedAt = clock.instant()
            part.tick()
            waitFor("the catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()

            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals(answerReceivedAt, failed.readTime, "the new answer's received time is the read time (5.4)")
            assertTrue(
                rpc.calls.none { call -> call.addresses.any { it in fixture.liveAddresses() } },
                "the failing refresh sends no live-account read",
            )
            assertEquals(1, warnings(logs, fixture.address).size, "one WARN for the failure")

            // The read time is after the new session's liveSince: no catch-up on the next tick.
            val calls = rpc.calls.size
            clock.advance(Duration.ofSeconds(5))
            part.tick()
            waitForQuiet()
            assertEquals(calls, rpc.calls.size, "the next tick starts no new catch-up while the same session is live")
            assertEquals(1, warnings(logs, fixture.address).size, "no second WARN while the failure is the same")
        } finally {
            detachWarnAppender(logs)
        }
    }

    @Test
    fun `Q-107-3 a full read whose liveAccounts fails gives Failed and the next full read reads the pool again with no second WARN`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        val logs = attachWarnAppender()
        try {
            rpc.calls.clear()
            clock.advance(Duration.ofSeconds(60))
            val answerReceivedAt = clock.instant()
            part.tick()
            waitFor("the full read failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()

            val failed = assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
            assertEquals(answerReceivedAt, failed.readTime, "the pool-account answer's received time is the read time (5.4)")
            assertTrue(
                rpc.calls.none { call -> call.addresses.any { it in fixture.liveAddresses() } },
                "the failing full read sends no live-account read",
            )
            assertEquals(1, warnings(logs, fixture.address).size, "one WARN for the failure")

            // The next full read reads the pool again and logs no second WARN.
            rpc.calls.clear()
            clock.advance(Duration.ofSeconds(60))
            part.tick()
            waitFor("the next full read reads the pool") {
                rpc.calls.any { call -> fixture.address.toBase58() in call.addresses }
            }
            waitForQuiet()
            assertEquals(1, warnings(logs, fixture.address).size, "one WARN until the failure changes")
        } finally {
            detachWarnAppender(logs)
        }
    }

    @Test
    fun `Q-107-4 a change whose liveAccounts fails sends no live-account read`() {
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        rpc.calls.clear()
        server.slot = 5_000
        putPoolAccount(fixture, marker = 2)
        part.onAccountChanged(fixture.address, 5_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitForQuiet()

        assertTrue(
            rpc.calls.none { call -> call.addresses.any { it in fixture.liveAddresses() } },
            "the failing change sends no live-account read",
        )
        assertIs<IndexedPoolData.Failed>(viewOf(fixture.address).data)
    }

    @Test
    fun `Q-107-5 after a liveAccounts failure in a change the next call gets an empty lastAccounts and a build works`() {
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        server.slot = 5_000
        putPoolAccount(fixture, marker = 2)
        part.onAccountChanged(fixture.address, 5_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitForQuiet()

        // The adapter works again: a higher change builds the pool and gets no last accounts (ADR-016).
        adapter.failingLiveAccounts.remove(fixture.address)
        server.slot = 6_000
        putPoolAccount(fixture, marker = 2)
        part.onAccountChanged(fixture.address, 6_000, changedAccount(fixture, marker = 2), clock.instant())
        waitFor("the change builds the pool") { builtMarker(fixture.address) == 2L }
        val nextCall = adapter.lastAccountsSeen.getValue(fixture.address).last()
        assertTrue(nextCall.isEmpty(), "the failure leaves no live accounts for the next refresh (ADR-016)")
        assertEquals(2L, builtMarker(fixture.address), "the view gives the built pool again")
    }

    @Test
    fun `Q-107-6 after a liveAccounts failure in a catch-up the next call gets an empty lastAccounts and a build works`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newPart(fullReadTime = Duration.ofSeconds(60), liveSessions = LiveSessionSource { sessions })
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        sessions = listOf(LiveSessionSource.Session("qa-new", start.plusSeconds(1)))
        clock.advance(Duration.ofSeconds(10))
        part.tick()
        waitFor("the catch-up failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitForQuiet()

        // The adapter works again: the next full read builds the pool and gets no last accounts (ADR-016).
        adapter.failingLiveAccounts.remove(fixture.address)
        clock.advance(Duration.ofSeconds(60))
        part.tick()
        waitFor("the full read builds the pool") { builtMarker(fixture.address) == 1L }
        val nextCall = adapter.lastAccountsSeen.getValue(fixture.address).last()
        assertTrue(nextCall.isEmpty(), "the failure leaves no live accounts for the next refresh (ADR-016)")
        assertIs<IndexedPoolData.Built>(viewOf(fixture.address).data, "the view gives the built pool again")
    }

    @Test
    fun `Q-107-7 after a liveAccounts failure in a full read the next call gets an empty lastAccounts and a build works`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        clock.advance(Duration.ofSeconds(60))
        part.tick()
        waitFor("the full read failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
        waitForQuiet()

        // The adapter works again: the next full read builds the pool and gets no last accounts (ADR-016).
        adapter.failingLiveAccounts.remove(fixture.address)
        clock.advance(Duration.ofSeconds(60))
        part.tick()
        waitFor("the full read builds the pool") { builtMarker(fixture.address) == 1L }
        val nextCall = adapter.lastAccountsSeen.getValue(fixture.address).last()
        assertTrue(nextCall.isEmpty(), "the failure leaves no live accounts for the next refresh (ADR-016)")
        assertIs<IndexedPoolData.Built>(viewOf(fixture.address).data, "the view gives the built pool again")
    }

    @Test
    fun `Q-107-8 a catch-up answer below the held slot does nothing on a liveAccounts failure`() {
        var sessions: List<LiveSessionSource.Session> = emptyList()
        newPart(liveSessions = LiveSessionSource { sessions })
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        // The pool-account answer is at slot 400, below the held 1,000: the failure is not applied.
        adapter.failingLiveAccounts.add(fixture.address)
        sessions = listOf(LiveSessionSource.Session("qa-new", start.plusSeconds(1)))
        server.slot = 400
        val logs = attachWarnAppender()
        try {
            clock.advance(Duration.ofSeconds(10))
            part.tick()
            waitForQuiet()

            val data = assertIs<IndexedPoolData.Built>(viewOf(fixture.address).data, "the held pool stays built")
            assertEquals(start, data.readTime, "the held read time stays")
            assertEquals(1L, builtMarker(fixture.address), "the held pool is unchanged")
            assertEquals(0, warnings(logs, fixture.address).size, "nothing failed, so no WARN")
        } finally {
            detachWarnAppender(logs)
        }
    }

    @Test
    fun `Q-107-9 one WARN per pool until the failure changes and a new failure after a build warns again`() {
        newPart(fullReadTime = Duration.ofSeconds(60))
        part.start()
        val fixture = addPool()
        join(fixture)
        waitFor("the first build") { builtMarker(fixture.address) == 1L }
        waitForQuiet()

        adapter.failingLiveAccounts.add(fixture.address)
        val logs = attachWarnAppender()
        try {
            clock.advance(Duration.ofSeconds(60))
            part.tick()
            waitFor("the full read failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            assertEquals(1, warnings(logs, fixture.address).size, "one WARN for the failure")

            // A working full read clears the failure and logs nothing.
            adapter.failingLiveAccounts.remove(fixture.address)
            clock.advance(Duration.ofSeconds(60))
            part.tick()
            waitFor("the build works again") { builtMarker(fixture.address) == 1L }
            waitForQuiet()
            assertEquals(1, warnings(logs, fixture.address).size, "a working build adds no WARN")

            // A later failure is a new failure: it logs again, once.
            adapter.failingLiveAccounts.add(fixture.address)
            clock.advance(Duration.ofSeconds(60))
            part.tick()
            waitFor("the second failure") { viewOf(fixture.address).data is IndexedPoolData.Failed }
            waitForQuiet()
            assertEquals(2, warnings(logs, fixture.address).size, "the failure changed, so it warns again once")
        } finally {
            detachWarnAppender(logs)
        }
    }

    // ---- Fixtures ----

    private class Fixture(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
        val live: List<Pubkey>,
    ) {
        fun liveAddresses(): Set<String> = live.map { it.toBase58() }.toSet()
    }

    /** The three values of one Clock sysvar answer. */
    private data class ClockPoint(
        val slot: Long,
        val epoch: Long,
        val chainTime: Instant,
    )

    private fun newPart(
        fullReadTime: Duration = Duration.ofMinutes(20),
        liveSessions: LiveSessionSource = LiveSessionSource.NONE,
    ) {
        // Replaces the part of setUp with the test's own full-read time and sessions, on the same queue.
        queue.stop()
        saver.stop()
        registry = PoolRegistry()
        saver = Saver(registry, InMemoryIndexStore(), clock)
        tokenData = TokenData(saver, clock)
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
    }

    private fun addPool(
        mintA: Pubkey = mint(),
        mintB: Pubkey = mint(),
        marker: Long = 1,
    ): Fixture {
        val address = key()
        val vaultA = key()
        val vaultB = key()
        val live = listOf(key(), key())
        val fixture = Fixture(address, mintA, mintB, vaultA, vaultB, live)
        putPoolAccount(fixture, marker)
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
    ) {
        val data =
            QaDexAdapter.poolAccountData(
                fixture.mintA,
                fixture.mintB,
                fixture.vaultA,
                fixture.vaultB,
                marker,
                fixture.live,
            )
        server.putAccount(FakeAccount(fixture.address.toBase58(), adapter.programId.toBase58(), 1, false, data))
    }

    private fun changedAccount(
        fixture: Fixture,
        marker: Long,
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

    private fun mint(): Pubkey {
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
        return mint
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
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
