package dexagg.solana.indexer.publish

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.Freshness
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.TokenId
import dexagg.core.quote.QuoteOutcome
import dexagg.core.quote.QuoteService
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.keys.SolanaChainRules
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.indexer.indexed.IndexedPoolData
import dexagg.solana.indexer.indexed.IndexedPoolView
import dexagg.solana.indexer.registry.PoolRegistry
import dexagg.solana.indexer.store.StoredToken
import dexagg.solana.rpc.LiveStreamSession
import dexagg.solana.rpc.PoolChangeStream
import dexagg.solana.rpc.RpcProviderKind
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Tests of the publisher (SOLANADEXA-70, SOLANADEXA-108, architecture.md 5.4, 7.7, ADR-012): the data time rule with
 * live and quiet streams, the saved pools and build failures, the wrapper that passes quotes, the log level of a
 * missing token, and the publish time of 10,000 pools.
 */
class PublisherTest {
    private val start = Instant.parse("2026-11-23T10:00:00Z")
    private val clock = MovableClock(start)
    private val stream = FakeStream()
    private val registry = PoolRegistry()
    private val store = MarketStore()
    private val tokenData = HashMap<Pubkey, StoredToken>()
    private var views: List<IndexedPoolView> = emptyList()
    private var publisher =
        Publisher(
            views = { views },
            registry = registry,
            tokenData = { tokenData[it] },
            stream = stream,
            marketStore = store,
            clock = clock,
            publishInterval = Duration.ofSeconds(1),
        )

    // ADR-018: the log lines of the publisher, at DEBUG too, so the tests can check their levels.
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

    // ---- The data time rule ----

    @Test
    fun `SOLANADEXA-11 AC 8 a quiet pool with a live session keeps an age under 2 s for 5 minutes`() {
        // A pool was read once at 10:00:00. A session has been live since 09:59:00 (before the read) and sends a slot
        // message every 0.4 s. With no new read, every published data time follows the newest slot message (5.4).
        val pool = pool(1, dataTime = start)
        views = listOf(builtView(pool, start))
        val liveSince = start.minusSeconds(60)
        stream.sessions = listOf(session(liveSince, start.minusMillis(400)))

        var step = 0
        while (step < 5 * 60 * 1000 / 400) {
            val now = clock.instant()
            stream.sessions = listOf(session(liveSince, now.minusMillis(400)))
            publisher.publishNow()
            val published = publishedPool()
            val age = assertNotNull(Freshness.age(published, now), "the published pool has a data time")
            assertTrue(age < Duration.ofSeconds(2), "the age at ${clock.instant()} is $age, not under 2 s")
            clock.advance(Duration.ofMillis(400))
            step++
        }
        val age = assertNotNull(Freshness.age(publishedPool(), clock))
        assertTrue(age < Duration.ofSeconds(2), "the age after 5 minutes is $age, not under 2 s")
    }

    @Test
    fun `SOLANADEXA-11 AC 10 with no live session the age grows and the quote says DataTooOld`() {
        // The quiet part of AC 10: no stream session at all, so no slot message moves the data time up.
        val pool = pool(1, dataTime = start)
        views = listOf(builtView(pool, start))
        publisher.publishNow()
        val quote = quoteService()

        clock.advance(Duration.ofSeconds(10))
        publisher.publishNow()
        assertTrue(quote.quote(addressOf(pool, true), addressOf(pool, false), BigInteger.ONE) is QuoteOutcome.Found)

        clock.advance(Duration.ofSeconds(1))
        publisher.publishNow()
        val age = assertNotNull(Freshness.age(publishedPool(), clock))
        assertTrue(age > Duration.ofSeconds(10), "the age is $age, above the freshness limit")
        assertEquals(QuoteOutcome.DataTooOld, quote.quote(addressOf(pool, true), addressOf(pool, false), BigInteger.ONE))
    }

    @Test
    fun `SOLANADEXA-11 AC 5 and SOLANADEXA-13 AC 5 a waiting change keeps the data time until the build`() {
        val pool = pool(1, dataTime = start)
        views = listOf(builtView(pool, start))
        stream.sessions = listOf(session(start.minusSeconds(60), start.plusSeconds(5)))
        publisher.publishNow()
        assertEquals(start.plusSeconds(5), publishedPool().dataTime)

        // A change waits to be read: the data time stays where it was, even though newer slot messages come.
        views = listOf(builtView(pool, start, changeWaits = true))
        stream.sessions = listOf(session(start.minusSeconds(60), start.plusSeconds(10)))
        publisher.publishNow()
        assertEquals(start.plusSeconds(5), publishedPool().dataTime)

        // The build finished: the new read time is the data time (no slot message is newer than it).
        views = listOf(builtView(pool, start.plusSeconds(12)))
        publisher.publishNow()
        assertEquals(start.plusSeconds(12), publishedPool().dataTime)
    }

    @Test
    fun `a pool rebuilt with a newer read time while the next change waits is published with that read time`() {
        // R1-1: a busy pool builds again while its next change already waits, so the view holds a newer build with a
        // newer read time. Only the slot part is dropped while a change waits (5.4): the data time follows the read
        // time of the build, so it never stays behind (SOLANADEXA-11 AC 5).
        val pool = pool(1, dataTime = start)
        var readTime = start.plusSeconds(1)
        views = listOf(builtView(pool, readTime))
        publisher.publishNow()
        assertEquals(readTime, publishedPool().dataTime)

        repeat(19) {
            readTime = readTime.plusSeconds(1)
            clock.advance(Duration.ofSeconds(1))
            views = listOf(builtView(pool, readTime, changeWaits = true))
            publisher.publishNow()
            assertEquals(readTime, publishedPool().dataTime, "the data time follows the read time of the build")
        }
    }

    @Test
    fun `the 5-4 example a new session live after the read does not move the data time`() {
        // The pool was read at 10:00:00. S1 is live since 09:59:00 and its last slot came at 10:05:00.3.
        val pool = pool(1, dataTime = start)
        views = listOf(builtView(pool, start))
        clock.advance(Duration.ofMinutes(6))
        stream.sessions = listOf(session(start.minusSeconds(60), Instant.parse("2026-11-23T10:05:00.300Z")))
        publisher.publishNow()
        assertEquals(Instant.parse("2026-11-23T10:05:00.300Z"), publishedPool().dataTime)

        // S1 is lost; S2 is live only since 10:03:00, after the read time, so it does not move the data time.
        stream.sessions = listOf(session(Instant.parse("2026-11-23T10:03:00Z"), Instant.parse("2026-11-23T10:06:00Z")))
        publisher.publishNow()
        assertEquals(Instant.parse("2026-11-23T10:05:00.300Z"), publishedPool().dataTime)
    }

    // ---- The snapshot ----

    @Test
    fun `a failed pool is not published and a pool with no data is a saved pool`() {
        val built = pool(1, dataTime = start)
        val failedAddress = key(2)
        val savedAddress = key(3)
        val savedMints = mintToken(30) to mintToken(31)
        val savedDex = "Raydium CLMM"
        registry.add(
            PoolKeys(savedAddress, savedDex, savedMints.first, savedMints.second, key(32), key(33)),
        )
        views =
            listOf(
                builtView(built, start),
                IndexedPoolView(failedAddress, IndexedPoolData.Failed("the pool account does not decode", start), false),
                IndexedPoolView(savedAddress, IndexedPoolData.NoDataYet, false),
            )

        publisher.publishNow()
        val snapshot = store.current()
        assertEquals(setOf(built.id.address, savedAddress.toBase58()), snapshot.pools.map { it.id.address }.toSet())
        val failed = snapshot.pools.firstOrNull { it.id.address == failedAddress.toBase58() }
        assertNull(failed, "a pool with a build failure is not published")

        val saved = snapshot.pools.first { it.id.address == savedAddress.toBase58() }
        assertEquals(savedDex, saved.dex)
        assertNull(saved.dataTime, "a saved pool has no data time")
        assertEquals(QuoteResult.NotEnoughLiquidity, saved.quote(TokenId("solana", savedMints.first.toBase58()), BigInteger.ONE))
        assertEquals(
            setOf(
                built.tokenA,
                built.tokenB,
                TokenId("solana", savedMints.first.toBase58()),
                TokenId("solana", savedMints.second.toBase58()),
            ),
            snapshot.tokens.map { it.id }.toSet(),
        )
    }

    @Test
    fun `a built pool is wrapped so that quote passes to it`() {
        val pool = pool(1, dataTime = start)
        views = listOf(builtView(pool, start))
        stream.sessions = listOf(session(start.minusSeconds(60), start.plusSeconds(3)))
        publisher.publishNow()
        val published = publishedPool()
        assertEquals(pool.quote(pool.tokenA, BigInteger.valueOf(1_000)), published.quote(pool.tokenA, BigInteger.valueOf(1_000)))
        assertEquals(start.plusSeconds(3), published.dataTime)
    }

    // ---- A token that is not known yet ----

    @Test
    fun `a built pool with a missing token is left out and logs one WARN line per token`() {
        // SOLANADEXA-108, 7.7 "Token data": a built pool always has the mint data of both tokens, so a missing one
        // is a defect. The pool is left out, and the token gets one WARN line, once over several publishes.
        val knownMint = mintToken(1_000)
        val missingMint = key(900_001)
        val built = poolWith(1, knownMint, missingMint, dataTime = start)
        views = listOf(builtView(built, start))

        repeat(3) { publisher.publishNow() }

        assertTrue(store.current().pools.isEmpty(), "a built pool with a missing token is left out of the snapshot")
        assertTrue(store.current().tokens.isEmpty(), "5.3: the known token has no published pool, so it is left out too")
        val warns = logs.list.filter { it.level == Level.WARN }
        assertEquals(1, warns.size, "one WARN line per token, once over several publishes")
        assertTrue(
            warns.single().formattedMessage.contains(missingMint.toBase58()),
            "the WARN line names the missing token",
        )
    }

    @Test
    fun `a saved pool with a missing token is left out and logs only a DEBUG line`() {
        // SOLANADEXA-108, 7.7 "Token data": a pool with no build yet may wait for its token data, for example until
        // its catch-up reads the mints. That is expected, so the log line is DEBUG, and no WARN line is written.
        val knownMint = mintToken(1_001)
        val missingMint = key(900_002)
        val savedAddress = key(3)
        registry.add(PoolKeys(savedAddress, "Raydium CLMM", knownMint, missingMint, key(32), key(33)))
        views = listOf(IndexedPoolView(savedAddress, IndexedPoolData.NoDataYet, false))

        repeat(3) { publisher.publishNow() }

        assertTrue(store.current().pools.isEmpty(), "a saved pool with a missing token is left out of the snapshot")
        assertTrue(store.current().tokens.isEmpty(), "5.3: the known token has no published pool, so it is left out too")
        assertTrue(logs.list.none { it.level == Level.WARN }, "a pool with no build yet logs no WARN line")
        val debugs = logs.list.filter { it.level == Level.DEBUG }
        assertTrue(debugs.isNotEmpty(), "a pool with no build yet logs a DEBUG line")
        assertTrue(
            debugs.all { it.formattedMessage.contains(missingMint.toBase58()) },
            "the DEBUG line names the missing token",
        )
    }

    @Test
    fun `a token missing first for a saved pool and then for a built pool gives the WARN line`() {
        // SOLANADEXA-108, 7.7 "Token data": the DEBUG line of a pool with no build yet is counted apart from the WARN
        // line of a built pool, so the later built pool still gets its WARN line for the same token.
        val knownMint = mintToken(1_002)
        val missingMint = key(900_003)
        val address = key(4)
        registry.add(PoolKeys(address, "Orca Whirlpools", knownMint, missingMint, key(34), key(35)))
        views = listOf(IndexedPoolView(address, IndexedPoolData.NoDataYet, false))
        publisher.publishNow()
        assertTrue(logs.list.none { it.level == Level.WARN }, "the saved pool logs no WARN line")
        assertEquals(1, logs.list.count { it.level == Level.DEBUG }, "the saved pool logs its DEBUG line")

        val built = poolWith(4, knownMint, missingMint, dataTime = start)
        views = listOf(builtView(built, start))
        publisher.publishNow()

        val warns = logs.list.filter { it.level == Level.WARN }
        assertEquals(1, warns.size, "the built pool gives the WARN line although the token was logged at DEBUG before")
        assertTrue(warns.single().formattedMessage.contains(missingMint.toBase58()))
        assertEquals(1, logs.list.count { it.level == Level.DEBUG }, "the DEBUG line is not written again")
    }

    @Test
    fun `a pool left out for a missing token is in the next snapshot once the token data is there`() {
        // SOLANADEXA-108, 7.7 "Token data": a saved pool and a built pool are left out while a token is missing, and
        // both are in the next snapshot after the read that gives the token data.
        val savedMintA = key(900_010)
        val savedMintB = key(900_011)
        val savedAddress = key(5)
        registry.add(PoolKeys(savedAddress, "Raydium AMM v4", savedMintA, savedMintB, key(36), key(37)))
        views = listOf(IndexedPoolView(savedAddress, IndexedPoolData.NoDataYet, false))
        publisher.publishNow()
        assertTrue(store.current().pools.isEmpty(), "the saved pool is left out while its tokens are missing")

        registerToken(savedMintA, 10)
        registerToken(savedMintB, 11)
        publisher.publishNow()
        assertEquals(listOf(PoolId("solana", savedAddress.toBase58())), store.current().pools.map { it.id })

        val builtMintA = key(900_012)
        val builtMintB = key(900_013)
        val built = poolWith(6, builtMintA, builtMintB, dataTime = start)
        views = listOf(builtView(built, start))
        publisher.publishNow()
        assertTrue(store.current().pools.isEmpty(), "the built pool is left out while its tokens are missing")

        registerToken(builtMintA, 12)
        registerToken(builtMintB, 13)
        publisher.publishNow()
        assertEquals(listOf(built.id), store.current().pools.map { it.id })
    }

    // ---- Start ----

    @Test
    fun `the publisher started early publishes nothing until it is told`() {
        val pool = pool(1, dataTime = start)
        views = listOf(builtView(pool, start))
        val slow =
            Publisher(
                views = { views },
                registry = registry,
                tokenData = { tokenData[it] },
                stream = stream,
                marketStore = store,
                clock = clock,
                publishInterval = Duration.ofHours(1),
            )
        try {
            slow.start()
            slow.tick()
            assertSame(MarketSnapshot.EMPTY, store.current(), "nothing is published before the publisher is told")

            slow.startPublishing()
            assertEquals(listOf(pool.id), store.current().pools.map { it.id })
        } finally {
            slow.stop()
        }
    }

    // ---- Publish time ----

    @Test
    fun `publishing 10,000 pools takes less than 100 ms`() {
        val pooled = (0 until 10_000).map { n -> pool(n.toLong(), dataTime = start) }
        views = pooled.map { builtView(it, start) }
        publisher.publishNow() // warm up
        var fastest = Long.MAX_VALUE
        repeat(3) {
            val startedAt = System.nanoTime()
            publisher.publishNow()
            fastest = minOf(fastest, System.nanoTime() - startedAt)
        }
        assertEquals(10_000, store.current().pools.size)
        assertTrue(fastest < 100_000_000, "publishing 10,000 pools took ${fastest / 1_000_000} ms, not under 100 ms")
    }

    // ---- Helpers ----

    private fun publishedPool(): Pool = store.current().pools.single()

    private fun quoteService(): QuoteService =
        QuoteService(
            hopLimit = 3,
            freshnessLimit = Duration.ofSeconds(10),
            chainRules = SolanaChainRules(),
            marketStore = store,
            clock = clock,
        )

    private fun addressOf(
        pool: Pool,
        sideA: Boolean,
    ): String = if (sideA) pool.tokenA.address else pool.tokenB.address

    private fun builtView(
        pool: Pool,
        readTime: Instant,
        changeWaits: Boolean = false,
    ): IndexedPoolView = IndexedPoolView(Pubkey.fromBase58(pool.id.address), IndexedPoolData.Built(pool, readTime), changeWaits)

    private fun session(
        liveSince: Instant,
        lastSlotAt: Instant,
    ): LiveStreamSession = LiveStreamSession("free-1", RpcProviderKind.FREE, liveSince, lastSlotAt)

    /** A test pool with the given mints, and the given built data time; its token data is registered as given. */
    private fun poolWith(
        n: Long,
        mintA: Pubkey,
        mintB: Pubkey,
        dataTime: Instant?,
    ): ConstantProductTestPool = pool(PoolId("solana", key(n).toBase58()), mintA, mintB, dataTime)

    /** A test pool with one token pair, registered token data, and the given built data time. */
    private fun pool(
        n: Long,
        dataTime: Instant?,
    ): ConstantProductTestPool = pool(PoolId("solana", key(n).toBase58()), mintToken(n * 2), mintToken(n * 2 + 1), dataTime)

    private fun pool(
        id: PoolId,
        mintA: Pubkey,
        mintB: Pubkey,
        dataTime: Instant?,
    ): ConstantProductTestPool =
        ConstantProductTestPool(
            id = id,
            tokenA = TokenId("solana", mintA.toBase58()),
            tokenB = TokenId("solana", mintB.toBase58()),
            reserveA = BigInteger.valueOf(1_000_000_000),
            reserveB = BigInteger.valueOf(2_000_000_000),
            dataTime = dataTime,
        )

    private fun mintToken(n: Long): Pubkey {
        val mint = key(100_000 + n)
        registerToken(mint, n)
        return mint
    }

    /** Puts the chain data of [mint] into the token data, as the read of the mint does (7.6). */
    private fun registerToken(
        mint: Pubkey,
        n: Long,
    ) {
        tokenData[mint] = StoredToken(mint, key(200_000 + n), 6, "T$n", start)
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

    private class FakeStream : PoolChangeStream {
        @Volatile
        var sessions: List<LiveStreamSession> = emptyList()

        override fun start() = Unit

        override fun close() = Unit

        override fun status(now: Instant): List<LiveStreamSession> = sessions
    }
}
