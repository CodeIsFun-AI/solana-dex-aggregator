package dexagg.solana.indexer.publish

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
import org.junit.jupiter.api.Test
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
 * Tests of the publisher (SOLANADEXA-70, architecture.md 5.4, 7.7, ADR-012): the data time rule with live and quiet
 * streams, the saved pools and build failures, the wrapper that passes quotes, and the publish time of 10,000 pools.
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

    @AfterEach
    fun tearDown() {
        publisher.stop()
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

    /** A test pool with one token pair, registered token data, and the given built data time. */
    private fun pool(
        n: Long,
        dataTime: Instant?,
    ): ConstantProductTestPool {
        val address = key(n)
        val mintA = mintToken(n * 2)
        val mintB = mintToken(n * 2 + 1)
        return ConstantProductTestPool(
            id = PoolId("solana", address.toBase58()),
            tokenA = TokenId("solana", mintA.toBase58()),
            tokenB = TokenId("solana", mintB.toBase58()),
            reserveA = BigInteger.valueOf(1_000_000_000),
            reserveB = BigInteger.valueOf(2_000_000_000),
            dataTime = dataTime,
        )
    }

    private fun mintToken(n: Long): Pubkey {
        val mint = key(100_000 + n)
        tokenData[mint] = StoredToken(mint, key(200_000 + n), 6, "T$n", start)
        return mint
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
