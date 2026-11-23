package dexagg.solana.indexer.qa070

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
import dexagg.solana.indexer.publish.Publisher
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * QA acceptance tests of SOLANADEXA-70: the publisher of `architecture.md` 7.7 publishes a market snapshot every
 * `publish-interval`, with each indexed pool's data time by 5.4 (ADR-012).
 *
 * The scenarios come from the task's acceptance criteria and "What to Build", before any reading of the publisher's
 * code. They use only the publisher's own contract, the way `app` will use it: the constructor with the view function,
 * the registry, the token data function, the stream pool, the market store, and the clock; `start`, `startPublishing`,
 * `publishNow`, and `stop`; and what a reader of the market store sees. The pool data is the core test pool, the
 * stream pool is a fake, and the clock is moved by hand (technical standards 8). Scenario IDs Q-070-n are the first
 * word of each test name.
 *
 * Scenario list:
 *
 * * Q-070-1 — SOLANADEXA-11 AC 8: a quiet pool with a live session keeps an age under 2 s for 5 minutes, no new read.
 * * Q-070-2 — SOLANADEXA-11 AC 10 (quiet part): with no live session the age grows and the quote says `DataTooOld`.
 * * Q-070-3 — SOLANADEXA-11 AC 5 / SOLANADEXA-13 AC 5: a waiting change keeps the old data time; after the build
 *   the data time is the new read time (also for a pool rebuilt while the next change already waits).
 * * Q-070-4 — the 5.4 example: a session lost, and a new session live after the read, do not move the data time.
 * * Q-070-5 — technical: publishing 10,000 pools takes less than 100 ms.
 * * Q-070-6 — technical: a `Failed` view entry is not published; a `NoDataYet` one is a saved pool, data time `null`.
 * * Q-070-7 — technical: the branch changes nothing in `core` (checked by the Playwright spec, not here).
 * * Q-070-8 — 5.3/7.7: the snapshot holds only the indexed pools of the view and their tokens; a built pool's quote
 *   passes to it.
 * * Q-070-9 — 7.7/7.8: the publisher can start early and publishes nothing until `startPublishing`; `stop` ends it.
 * * Q-070-10 — 7.7: a new snapshot is published every `publish-interval`.
 * * Q-070-11 — 5.4 boundary: a session live exactly at the read time counts; one live just after does not.
 */
class Qa070PublisherTest {
    private val start = Instant.parse("2026-11-23T10:00:00Z")
    private val clock = MovedClock(start)
    private val stream = FakeStream()
    private val registry = PoolRegistry()
    private val store = MarketStore()
    private val tokenData = HashMap<Pubkey, StoredToken>()
    private var views: List<IndexedPoolView> = emptyList()
    private var publisher = newPublisher(Duration.ofSeconds(1))

    @AfterEach
    fun tearDown() {
        publisher.stop()
    }

    // ---- Product criteria ----

    // Q-070-1: SOLANADEXA-11 AC 8 — the pool was read once at 10:00:00 and does not change. A session is live since
    // 09:59:00 and sends a slot message every 0.4 s. With no new read, every published age stays under 2 s for 5
    // minutes, because the data time follows the newest slot message (5.4).
    @Test
    fun `Q-070-1 SOLANADEXA-11 AC 8 a quiet pool with a live session keeps an age under 2 s for 5 minutes`() {
        val pool = pool(1)
        views = listOf(builtView(pool, start))
        val liveSince = start.minusSeconds(60)
        var step = 0
        while (step < FIVE_MINUTES / SLOT_EVERY_MS) {
            val now = clock.instant()
            stream.sessions = listOf(session(liveSince, now.minusMillis(SLOT_EVERY_MS)))
            publisher.publishNow()
            val published = publishedPool()
            val age = assertNotNull(Freshness.age(published, now), "the published pool has a data time")
            assertTrue(age < Duration.ofSeconds(2), "the age at $now is $age, not under 2 s")
            clock.advance(Duration.ofMillis(SLOT_EVERY_MS))
            step++
        }
        // The pool was never read again: the view still holds the one build with its first read time, while the data
        // time moved up with the slots.
        val built = assertIs<IndexedPoolData.Built>(views.single().data)
        assertEquals(start, built.readTime, "the pool was read once, at the start")
        val dataTime = assertNotNull(publishedPool().dataTime)
        assertTrue(dataTime > start.plusSeconds(4 * 60), "the data time followed the slots for 5 minutes: $dataTime")
        val age = assertNotNull(Freshness.age(publishedPool(), clock))
        assertTrue(age < Duration.ofSeconds(2), "the age after 5 minutes is $age, not under 2 s")
    }

    // Q-070-2: SOLANADEXA-11 AC 10 (quiet part) — with no live session the data time stays at the read time, so the
    // age grows. While the age is within the freshness limit (10 s) the quote service finds a route; after it, the
    // same quote says DataTooOld. The quote service of core reads the published snapshot.
    @Test
    fun `Q-070-2 SOLANADEXA-11 AC 10 with no live session the age grows and the quote says DataTooOld`() {
        val pool = pool(1)
        views = listOf(builtView(pool, start))
        publisher.publishNow()
        val quote = quoteService()
        assertIs<QuoteOutcome.Found>(
            quote.quote(pool.tokenA.address, pool.tokenB.address, BigInteger.ONE),
            "a fresh pool gives a quote",
        )

        clock.advance(Duration.ofSeconds(10))
        publisher.publishNow()
        assertIs<QuoteOutcome.Found>(
            quote.quote(pool.tokenA.address, pool.tokenB.address, BigInteger.ONE),
            "at the freshness limit the pool is still fresh",
        )

        clock.advance(Duration.ofSeconds(1))
        publisher.publishNow()
        val age = assertNotNull(Freshness.age(publishedPool(), clock))
        assertTrue(age > Duration.ofSeconds(10), "the age is $age, above the freshness limit")
        assertEquals(
            QuoteOutcome.DataTooOld,
            quote.quote(pool.tokenA.address, pool.tokenB.address, BigInteger.ONE),
            "after the freshness limit the quote says DataTooOld",
        )
    }

    // Q-070-3: SOLANADEXA-11 AC 5 / SOLANADEXA-13 AC 5 — a change of the pool waits to be read, so its data time
    // keeps the last value even while newer slot messages come. After the build the data time is the new read time.
    // A pool rebuilt with a newer read time while its next change already waits is published with that read time:
    // only the slot part is dropped while a change waits (5.4).
    @Test
    fun `Q-070-3 SOLANADEXA-11 AC 5 and SOLANADEXA-13 AC 5 a waiting change keeps the data time and the build moves it`() {
        val pool = pool(1)
        views = listOf(builtView(pool, start))
        stream.sessions = listOf(session(start.minusSeconds(60), start.plusSeconds(5)))
        publisher.publishNow()
        assertEquals(start.plusSeconds(5), publishedPool().dataTime, "the data time follows the slots of a live session")

        // A change waits: the data time stays where it was, also with newer slot messages.
        views = listOf(builtView(pool, start, changeWaits = true))
        stream.sessions = listOf(session(start.minusSeconds(60), start.plusSeconds(10)))
        publisher.publishNow()
        assertEquals(start.plusSeconds(5), publishedPool().dataTime, "a waiting change keeps the old data time")

        // The build finished: the new read time is the data time (no slot is newer than it).
        views = listOf(builtView(pool, start.plusSeconds(12)))
        publisher.publishNow()
        assertEquals(start.plusSeconds(12), publishedPool().dataTime, "after the build the data time is the new read time")

        // A busy pool builds again while the next change already waits: the data time follows the read time of each
        // new build (R1-1 of the review).
        var readTime = start.plusSeconds(13)
        repeat(5) {
            views = listOf(builtView(pool, readTime, changeWaits = true))
            publisher.publishNow()
            assertEquals(
                readTime,
                publishedPool().dataTime,
                "a build with a newer read time is published with that read time while a change waits",
            )
            readTime = readTime.plusSeconds(1)
        }
    }

    // Q-070-4: the 5.4 example — the pool was read at 10:00:00 and did not change. S1 is live since 09:59:00 and its
    // last slot message came at 10:05:00.3, so the data time is 10:05:00.3. S1 is lost; S2 is live only since
    // 10:03:00, after the read, so it does not move the data time: it stays at the last value until the pool is read
    // again (catch-up).
    @Test
    fun `Q-070-4 the 5-4 example a new session live after the read does not move the data time`() {
        val pool = pool(1)
        val lastValue = Instant.parse("2026-11-23T10:05:00.300Z")
        views = listOf(builtView(pool, start))
        clock.advance(Duration.ofMinutes(6))
        stream.sessions = listOf(session(start.minusSeconds(60), lastValue))
        publisher.publishNow()
        assertEquals(lastValue, publishedPool().dataTime, "the data time follows the live session")

        // S1 is lost; S2 is live only since 10:03:00, after the read time.
        stream.sessions = listOf(session(Instant.parse("2026-11-23T10:03:00Z"), Instant.parse("2026-11-23T10:06:00Z")))
        publisher.publishNow()
        assertEquals(lastValue, publishedPool().dataTime, "a session live after the read does not move the data time")

        // A catch-up read of the pool moves it: the new read time is the data time.
        val catchUpRead = Instant.parse("2026-11-23T10:06:00Z")
        views = listOf(builtView(pool, catchUpRead))
        publisher.publishNow()
        assertEquals(catchUpRead, publishedPool().dataTime, "a new read moves the data time")
    }

    // ---- Technical criteria ----

    // Q-070-5: technical — publishing 10,000 pools takes less than 100 ms (5.3, 7.7). Best of three after a warm-up.
    @Test
    fun `Q-070-5 publishing 10,000 pools takes less than 100 ms`() {
        val pooled = (0 until 10_000).map { n -> pool(n.toLong()) }
        views = pooled.map { builtView(it, start) }
        publisher.publishNow() // warm up
        var fastest = Long.MAX_VALUE
        repeat(3) {
            val startedAt = System.nanoTime()
            publisher.publishNow()
            fastest = minOf(fastest, System.nanoTime() - startedAt)
        }
        assertEquals(10_000, store.current().pools.size, "every pool is in the snapshot")
        assertTrue(fastest < 100_000_000, "publishing 10,000 pools took ${fastest / 1_000_000} ms, not under 100 ms")
    }

    // Q-070-6: technical — a pool whose view entry is Failed is not in the snapshot. A pool whose entry is NoDataYet
    // is in it as a saved pool: tokens and DEX from the registry data, data time null, and its quote says
    // NotEnoughLiquidity (5.2, 7.7).
    @Test
    fun `Q-070-6 a failed pool is not published and a pool with no data is a saved pool`() {
        val built = pool(1)
        val failedAddress = key(500)
        val savedAddress = key(501)
        val savedMints = mintToken(510) to mintToken(511)
        val savedDex = "Raydium CLMM"
        registry.add(PoolKeys(savedAddress, savedDex, savedMints.first, savedMints.second, key(512), key(513)))
        views =
            listOf(
                builtView(built, start),
                IndexedPoolView(failedAddress, IndexedPoolData.Failed("the pool account does not decode", start), false),
                IndexedPoolView(savedAddress, IndexedPoolData.NoDataYet, false),
            )

        publisher.publishNow()
        val snapshot = store.current()
        assertEquals(
            setOf(built.id.address, savedAddress.toBase58()),
            snapshot.pools.map { it.id.address }.toSet(),
            "only the built pool and the saved pool are in the snapshot",
        )
        assertNull(
            snapshot.pools.firstOrNull { it.id.address == failedAddress.toBase58() },
            "a pool with a build failure is not published",
        )

        val saved = snapshot.pools.first { it.id.address == savedAddress.toBase58() }
        assertEquals(savedDex, saved.dex, "the saved pool takes its DEX from the saved data")
        assertEquals(TokenId("solana", savedMints.first.toBase58()), saved.tokenA, "the saved pool takes token A")
        assertEquals(TokenId("solana", savedMints.second.toBase58()), saved.tokenB, "the saved pool takes token B")
        assertNull(saved.dataTime, "a saved pool has no data time")
        assertEquals(
            QuoteResult.NotEnoughLiquidity,
            saved.quote(saved.tokenA, BigInteger.ONE),
            "a pool with no data time gives NotEnoughLiquidity",
        )
        assertEquals(
            setOf(
                built.tokenA,
                built.tokenB,
                TokenId("solana", savedMints.first.toBase58()),
                TokenId("solana", savedMints.second.toBase58()),
            ),
            snapshot.tokens.map { it.id }.toSet(),
            "the token map holds exactly the tokens of the published pools",
        )
    }

    // Q-070-8: 5.3 and 7.7 — the snapshot holds only the pools of the view (the indexed pools) and their tokens. A
    // token with no pool is not in the snapshot. A built pool is wrapped so that its quote passes to the built pool,
    // with the data time the publisher computed.
    @Test
    fun `Q-070-8 the snapshot holds only the indexed pools and their tokens and a built pool quote passes to it`() {
        val first = pool(1)
        val second = pool(2)
        val unused = mintToken(900) // chain data known, but no pool uses it
        views = listOf(builtView(first, start), builtView(second, start))
        stream.sessions = listOf(session(start.minusSeconds(60), start.plusSeconds(3)))
        publisher.publishNow()

        val snapshot = store.current()
        assertEquals(setOf(first.id, second.id), snapshot.pools.map { it.id }.toSet(), "only the pools of the view")
        assertEquals(
            setOf(first.tokenA, first.tokenB, second.tokenA, second.tokenB),
            snapshot.tokens.map { it.id }.toSet(),
            "only the tokens of the published pools",
        )
        assertNull(
            snapshot.token(TokenId("solana", unused.toBase58())),
            "a token with no pool is not in the snapshot",
        )

        val published = snapshot.pools.first { it.id == first.id }
        val amountIn = BigInteger.valueOf(10_000)
        assertEquals(first.quote(first.tokenA, amountIn), published.quote(first.tokenA, amountIn), "quote passes to the built pool")
        assertIs<QuoteResult.Filled>(published.quote(first.tokenA, amountIn), "the built pool gives an amount")
        assertEquals(start.plusSeconds(3), published.dataTime, "the wrapper carries the computed data time")
    }

    // Q-070-9: 7.7 and 7.8 — the publisher can start early: start() starts the schedule but publishes nothing until
    // startPublishing(). startPublishing() publishes a snapshot at once. After stop() nothing is published.
    @Test
    fun `Q-070-9 the publisher started early publishes nothing until it is told and stops on stop`() {
        val pool = pool(1)
        views = listOf(builtView(pool, start))
        val early = newPublisher(Duration.ofHours(1))
        try {
            early.start()
            early.tick()
            assertSame(MarketSnapshot.EMPTY, store.current(), "nothing is published before the publisher is told")

            early.startPublishing()
            assertEquals(listOf(pool.id), store.current().pools.map { it.id }, "the snapshot appears when told")

            val published = store.current()
            early.stop()
            early.tick()
            early.publishNow()
            assertSame(published, store.current(), "nothing is published after stop")
        } finally {
            early.stop()
        }
    }

    // Q-070-10: 7.7 — a new snapshot is published every publish-interval while the publisher publishes. The interval
    // is short, and the test waits with a time limit for the next snapshot (technical standards 8: no fixed sleep).
    @Test
    fun `Q-070-10 a new snapshot is published every publish interval`() {
        val pool = pool(1)
        views = listOf(builtView(pool, start))
        val scheduled = newPublisher(Duration.ofMillis(25))
        try {
            scheduled.start()
            scheduled.startPublishing()
            val first = store.current()
            assertEquals(listOf(pool.id), first.pools.map { it.id }, "the first snapshot appears at once")
            waitFor("the next published snapshot") { store.current() !== first }
            assertEquals(
                pool.id,
                store.current().pools.single().id,
                "the scheduled snapshot holds the indexed pool",
            )
        } finally {
            scheduled.stop()
        }
    }

    // Q-070-11: the 5.4 boundary — a session whose liveSince is exactly the read time counts ("at or before"), and a
    // session that became live just after the read time does not.
    @Test
    fun `Q-070-11 SOLANADEXA-11 AC 8 a session live since the read time counts and one live after it does not`() {
        val counted = pool(1)
        views = listOf(builtView(counted, start))
        stream.sessions = listOf(session(start, start.plusSeconds(2)))
        publisher.publishNow()
        assertEquals(
            start.plusSeconds(2),
            publishedPool().dataTime,
            "a session live since exactly the read time counts",
        )

        val notCounted = pool(2)
        views = listOf(builtView(notCounted, start))
        stream.sessions = listOf(session(start.plusMillis(1), start.plusSeconds(2)))
        publisher.publishNow()
        assertEquals(
            start,
            publishedPool().dataTime,
            "a session live one millisecond after the read time does not count",
        )
    }

    // ---- Fixtures ----

    private fun newPublisher(interval: Duration): Publisher =
        Publisher(
            views = { views },
            registry = registry,
            tokenData = { tokenData[it] },
            stream = stream,
            marketStore = store,
            clock = clock,
            publishInterval = interval,
        )

    private fun publishedPool(): Pool = store.current().pools.single()

    private fun quoteService(): QuoteService =
        QuoteService(
            hopLimit = 3,
            freshnessLimit = Duration.ofSeconds(10),
            chainRules = SolanaChainRules(),
            marketStore = store,
            clock = clock,
        )

    private fun builtView(
        pool: Pool,
        readTime: Instant,
        changeWaits: Boolean = false,
    ): IndexedPoolView = IndexedPoolView(Pubkey.fromBase58(pool.id.address), IndexedPoolData.Built(pool, readTime), changeWaits)

    private fun session(
        liveSince: Instant,
        lastSlotAt: Instant,
    ): LiveStreamSession = LiveStreamSession("free-1", RpcProviderKind.FREE, liveSince, lastSlotAt)

    /** A test pool with one token pair and its token data, and the given built data time. */
    private fun pool(
        n: Long,
        dataTime: Instant? = start,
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
        val mint = key(1_000_000 + n)
        tokenData[mint] = StoredToken(mint, key(2_000_000 + n), 6, "T$n", start)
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

    /** Waits until [condition] is true, at most 10 s (technical standards 8: no fixed sleep). */
    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.onSpinWait()
            Thread.sleep(2)
        }
    }

    /** A clock the test moves by hand (technical standards 8). */
    private class MovedClock(
        @Volatile private var time: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = time

        fun advance(by: Duration) {
            time = time.plus(by)
        }
    }

    /** A stream pool that gives the sessions the test sets. */
    private class FakeStream : PoolChangeStream {
        @Volatile
        var sessions: List<LiveStreamSession> = emptyList()

        override fun start() = Unit

        override fun close() = Unit

        override fun status(now: Instant): List<LiveStreamSession> = sessions
    }

    private companion object {
        const val FIVE_MINUTES = 5 * 60 * 1000
        const val SLOT_EVERY_MS = 400L
    }
}
