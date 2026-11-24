package dexagg.solana.indexer.qa108

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketStore
import dexagg.core.market.PoolId
import dexagg.core.market.TokenId
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.indexer.indexed.IndexedPoolData
import dexagg.solana.indexer.indexed.IndexedPoolView
import dexagg.solana.indexer.publish.Publisher
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.StoredToken
import dexagg.solana.rpc.LiveStreamSession
import dexagg.solana.rpc.PoolChangeStream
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
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA acceptance tests of SOLANADEXA-108: the publisher logs a missing token data by `architecture.md` 7.7 "Token data"
 * (technical-standards.md 6). A built pool's missing token is a defect and logs `WARN`, once per token. A pool with no
 * build yet may wait for that data, so it logs `DEBUG` only, never `WARN`. In both cases the pool stays out of the
 * snapshot until the token data is there, and then appears in the next snapshot.
 *
 * The scenarios come from the task's technical acceptance criteria and "What to Build", before any reading of the
 * publisher's code. They use the publisher's own contract the way `app` uses it: the constructor with the view
 * function, the registry, the token data function, the stream, the market store, and the clock; then `publishNow` and
 * what a reader of the market store sees. The log lines are read with Logback's `ListAppender` on the publisher's
 * logger, at `DEBUG`, and the logger is put back afterwards (ADR-018, technical-standards.md 8). Scenario IDs
 * Q-108-n are the first word of each test name.
 *
 * Scenario list:
 *
 * * Q-108-1 — a built pool whose token is missing is left out, and one `WARN` line names the token, once over several
 *   publishes.
 * * Q-108-2 — a saved pool (no build yet) whose token is missing is left out, and no `WARN` line is logged (a
 *   `DEBUG` line names the token).
 * * Q-108-3 — a saved pool left out for a missing token is in the next snapshot once the token data is there.
 * * Q-108-4 — a built pool left out for a missing token is in the next snapshot once the token data is there.
 * * Q-108-5 — a token missing first for a saved pool and then for a built pool gives the `WARN` line for the built
 *   pool.
 * * Q-108-6 — 5.3: the other token of a left-out pool is not in the snapshot when no other pool holds it, and it is
 *   when another published pool holds it.
 * * Q-108-7 — the Developer's `PublisherTest` (SOLANADEXA-70 and this task) still passes; checked by the Playwright
 *   spec, not here.
 * * Q-108-8 — the branch changes nothing in `core`; checked by the Playwright spec, not here.
 */
class Qa108PublisherLogLevelTest {
    private val start = Instant.parse("2026-11-23T10:00:00Z")
    private val clock = MovedClock(start)
    private val stream = FakeStream()
    private val registry = PoolRegistry()
    private val store = MarketStore()
    private val tokenData = HashMap<Pubkey, StoredToken>()
    private var views: List<IndexedPoolView> = emptyList()
    private var publisher = newPublisher()

    // ADR-018: the publisher's log lines, at DEBUG too, so the tests can check their level.
    private val logger = LoggerFactory.getLogger(Publisher::class.java) as Logger
    private val logs = ListAppender<ILoggingEvent>()
    private var oldLevel: Level? = null

    @BeforeEach
    fun captureLogs() {
        oldLevel = logger.level
        logger.level = Level.DEBUG
        logs.start()
        logger.addAppender(logs)
    }

    @AfterEach
    fun tearDown() {
        publisher.stop()
        logger.detachAppender(logs)
        logs.stop()
        logger.level = oldLevel
    }

    // Q-108-1: a built pool always has the mint data of both tokens (6.4 BuildContext), so a missing one is a defect.
    // The pool is left out, and the missing token gets one WARN line, once over several publishes.
    @Test
    fun `Q-108-1 a built pool with a missing token is left out and logs one WARN line once`() {
        val knownMint = registerToken(1, "KNOWN")
        val missingMint = key(5_001_002)
        val built = pool(1, knownMint, missingMint)
        views = listOf(builtView(built, start))

        repeat(3) { publisher.publishNow() }

        assertTrue(store.current().pools.isEmpty(), "a built pool with a missing token is left out of the snapshot")
        assertTrue(store.current().tokens.isEmpty(), "5.3: the other token has no published pool, so it is left out too")
        val warns = logs.list.filter { it.level == Level.WARN }
        assertEquals(1, warns.size, "exactly one WARN line over three publishes")
        assertTrue(
            warns.single().formattedMessage.contains(missingMint.toBase58()),
            "the WARN line names the missing token: ${warns.single().formattedMessage}",
        )
    }

    // Q-108-2: a pool with no build yet may wait for its token data, for example until its catch-up reads the mints
    // (7.6). That is expected, so the publisher logs DEBUG only and never WARN. The pool stays out of the snapshot.
    @Test
    fun `Q-108-2 a saved pool with a missing token is left out and logs no WARN line`() {
        val knownMint = registerToken(2, "KNOWN")
        val missingMint = key(5_002_002)
        val savedAddress = key(5_002_003)
        registry.add(PoolKeys(savedAddress, "Raydium CLMM", knownMint, missingMint, key(5_002_004), key(5_002_005)))
        views = listOf(IndexedPoolView(savedAddress, IndexedPoolData.NoDataYet, false))

        repeat(3) { publisher.publishNow() }

        assertTrue(store.current().pools.isEmpty(), "a saved pool with a missing token is left out of the snapshot")
        assertTrue(store.current().tokens.isEmpty(), "5.3: the other token has no published pool, so it is left out too")
        assertTrue(logs.list.none { it.level == Level.WARN }, "a pool with no build yet logs no WARN line at all")
        val debugs = logs.list.filter { it.level == Level.DEBUG }
        assertTrue(debugs.any { it.formattedMessage.contains(missingMint.toBase58()) }, "a DEBUG line names the missing token")
    }

    // Q-108-3: a saved pool waits for the read that gives its token data; the next publish then holds the pool.
    @Test
    fun `Q-108-3 a saved pool is in the next snapshot once the token data is there`() {
        val mintA = key(5_003_001)
        val mintB = key(5_003_002)
        val savedAddress = key(5_003_003)
        registry.add(PoolKeys(savedAddress, "Orca Whirlpools", mintA, mintB, key(5_003_004), key(5_003_005)))
        views = listOf(IndexedPoolView(savedAddress, IndexedPoolData.NoDataYet, false))

        publisher.publishNow()
        assertTrue(store.current().pools.isEmpty(), "the saved pool is left out while its token data is missing")

        registerTokenData(mintA, "SAVED_A", 6)
        registerTokenData(mintB, "SAVED_B", 9)
        publisher.publishNow()

        val snapshot = store.current()
        assertEquals(
            listOf(PoolId("solana", savedAddress.toBase58())),
            snapshot.pools.map { it.id },
            "the saved pool is in the next snapshot once its token data is there",
        )
        assertEquals("SAVED_A", snapshot.token(TokenId("solana", mintA.toBase58()))?.symbol, "token A carries its symbol")
        assertEquals(9, snapshot.token(TokenId("solana", mintB.toBase58()))?.decimals, "token B carries its decimals")
    }

    // Q-108-4: a built pool waits for the read that gives its token data; the next publish then holds the pool.
    @Test
    fun `Q-108-4 a built pool is in the next snapshot once the token data is there`() {
        val mintA = key(5_004_001)
        val mintB = key(5_004_002)
        val built = pool(4, mintA, mintB)
        views = listOf(builtView(built, start))

        publisher.publishNow()
        assertTrue(store.current().pools.isEmpty(), "the built pool is left out while its token data is missing")

        registerTokenData(mintA, "BUILT_A", 6)
        registerTokenData(mintB, "BUILT_B", 0)
        publisher.publishNow()

        val snapshot = store.current()
        assertEquals(listOf(built.id), snapshot.pools.map { it.id }, "the built pool is in the next snapshot")
        assertEquals("BUILT_A", snapshot.token(TokenId("solana", mintA.toBase58()))?.symbol)
        assertEquals(0, snapshot.token(TokenId("solana", mintB.toBase58()))?.decimals)
    }

    // Q-108-5: the DEBUG line of a pool with no build yet does not hide the WARN line of a built pool for the same
    // token. The built pool gives exactly one WARN line, naming the token.
    @Test
    fun `Q-108-5 a token missing first for a saved pool and then for a built pool gives the WARN line`() {
        val knownMint = registerToken(5, "KNOWN")
        val missingMint = key(5_005_002)
        val address = key(5_005_003)
        registry.add(PoolKeys(address, "Meteora DLMM", knownMint, missingMint, key(5_005_004), key(5_005_005)))
        views = listOf(IndexedPoolView(address, IndexedPoolData.NoDataYet, false))
        publisher.publishNow()
        assertTrue(logs.list.none { it.level == Level.WARN }, "the saved pool logs no WARN line")
        assertTrue(
            logs.list.any { it.level == Level.DEBUG && it.formattedMessage.contains(missingMint.toBase58()) },
            "the saved pool logs its DEBUG line",
        )

        val built = pool(5, knownMint, missingMint)
        views = listOf(builtView(built, start))
        publisher.publishNow()

        assertTrue(store.current().pools.isEmpty(), "the built pool is left out while the token is missing")
        val warns = logs.list.filter { it.level == Level.WARN }
        assertEquals(1, warns.size, "the built pool gives its WARN line although the token was logged at DEBUG before")
        assertTrue(
            warns.single().formattedMessage.contains(missingMint.toBase58()),
            "the WARN line names the token: ${warns.single().formattedMessage}",
        )
    }

    // Q-108-6: 5.3 — a token is in the snapshot only if a published pool holds it. The other token of a left-out pool
    // is not in the snapshot when no other published pool holds it. When another published pool holds it, it is.
    @Test
    fun `Q-108-6 the other token of a left-out pool is not in the snapshot unless another pool holds it`() {
        val sharedMint = registerToken(6, "SHARED")
        val missingMint = key(5_006_002)
        val otherMint = registerToken(7, "OTHER")
        val leftOut = pool(6, sharedMint, missingMint)
        val published = pool(7, sharedMint, otherMint)

        // Both pools are in the view: the left-out pool must not add its missing token, and the published pool keeps
        // the shared token in the snapshot.
        views = listOf(builtView(leftOut, start), builtView(published, start))
        publisher.publishNow()
        val both = store.current()
        assertEquals(setOf(published.id), both.pools.map { it.id }.toSet(), "only the pool with all its token data is published")
        assertEquals(
            setOf(TokenId("solana", sharedMint.toBase58()), TokenId("solana", otherMint.toBase58())),
            both.tokens.map { it.id }.toSet(),
            "the shared token stays in the snapshot because the published pool holds it",
        )
        assertNull(both.token(TokenId("solana", missingMint.toBase58())), "the missing token is not in the snapshot")

        // Now only the left-out pool is indexed: the shared token has no published pool, so it leaves the snapshot.
        views = listOf(builtView(leftOut, start))
        publisher.publishNow()
        assertTrue(store.current().pools.isEmpty(), "the left-out pool is not published")
        assertTrue(store.current().tokens.isEmpty(), "5.3: no published pool holds the shared token, so it is not in the snapshot")
    }

    // ---- Fixtures ----

    private fun newPublisher(): Publisher =
        Publisher(
            views = { views },
            registry = registry,
            tokenData = { tokenData[it] },
            stream = stream,
            marketStore = store,
            clock = clock,
            publishInterval = Duration.ofSeconds(1),
        )

    private fun builtView(
        pool: ConstantProductTestPool,
        readTime: Instant,
    ): IndexedPoolView = IndexedPoolView(Pubkey.fromBase58(pool.id.address), IndexedPoolData.Built(pool, readTime), false)

    private fun pool(
        n: Long,
        mintA: Pubkey,
        mintB: Pubkey,
    ): ConstantProductTestPool =
        ConstantProductTestPool(
            id = PoolId("solana", key(6_000_000 + n).toBase58()),
            tokenA = TokenId("solana", mintA.toBase58()),
            tokenB = TokenId("solana", mintB.toBase58()),
            reserveA = BigInteger.valueOf(1_000_000_000),
            reserveB = BigInteger.valueOf(2_000_000_000),
            dataTime = start,
        )

    /** Puts a token into the token data, as the read of its mint does (7.6), and returns its mint. */
    private fun registerToken(
        n: Long,
        symbol: String,
    ): Pubkey {
        val mint = key(5_100_000 + n)
        registerTokenData(mint, symbol, 6)
        return mint
    }

    private fun registerTokenData(
        mint: Pubkey,
        symbol: String,
        decimals: Int,
    ) {
        tokenData[mint] = StoredToken(mint, key(5_200_000), decimals, symbol, start)
    }

    private fun key(n: Long): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        var v = (n + 1) * -0x61c8864680b583ebL
        for (i in 0 until 4) {
            v = (v xor (v ushr 29)) * -0x40a7b892e31b1a47L + i
            for (j in 0 until 8) bytes[i * 8 + j] = (v ushr (8 * j)).toByte()
        }
        return Pubkey.fromBytes(bytes)
    }

    /** A clock the test moves by hand (technical standards 8). */
    private class MovedClock(
        @Volatile private var time: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = time
    }

    /** A stream pool with no live session: the log-level rule does not need one. */
    private class FakeStream : PoolChangeStream {
        override fun start() = Unit

        override fun close() = Unit

        override fun status(now: Instant): List<LiveStreamSession> = emptyList()
    }
}
