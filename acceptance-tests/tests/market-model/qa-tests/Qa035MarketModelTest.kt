package dexagg.core.market.qa035

// QA acceptance tests for SOLANADEXA-35: the chain-neutral market model (architecture.md 5.1 to 5.4).
// Written by QA from the task's criteria. They use only the public API of `core` (TokenId, Token, Pool,
// QuoteResult, MarketSnapshot, MarketStore, Freshness) and QA's own Pool implementation, not the
// Developer's test pool. The spec `acceptance-tests/tests/market-model/solanadexa-35-market-model.spec.ts`
// copies this file into a clean clone of the commit under test and runs it there.
// Every test name starts with its scenario ID.

import dexagg.core.market.Freshness
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import java.math.BigInteger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** QA's own simple pool: a fixed output, only for the market model tests. */
private class QaPool(
    address: String,
    override val tokenA: TokenId,
    override val tokenB: TokenId,
    override val dataTime: Instant? = null,
    override val dex: String = "QA DEX",
) : Pool {
    override val id: PoolId = PoolId(CHAIN, address)

    override fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult = if (dataTime == null) QuoteResult.NotEnoughLiquidity else QuoteResult.Filled(amountIn)
}

private const val CHAIN = "qachain"

private fun tokenId(address: String) = TokenId(CHAIN, address)

private fun token(
    address: String,
    symbol: String = address.uppercase(),
    decimals: Int = 6,
) = Token(tokenId(address), symbol, decimals)

private fun tokenMap(vararg tokens: Token): Map<TokenId, Token> = tokens.associateBy { it.id }

class Qa035MarketModelTest {
    private val t0: Instant = Instant.parse("2026-11-02T10:00:00Z")
    private val limit: Duration = Duration.ofSeconds(10)

    // ---------- Freshness (5.4, FR-6, SOLANADEXA-13 AC 5) ----------

    @Test
    fun `Q-035-1 a pool with null dataTime is never fresh`() {
        val pool = QaPool("p1", tokenId("a"), tokenId("b"), dataTime = null)
        for (testLimit in listOf(Duration.ZERO, limit, Duration.ofDays(365_000))) {
            assertFalse(Freshness.isFresh(pool, Clock.fixed(t0, ZoneOffset.UTC), testLimit), "clock, limit $testLimit")
            assertFalse(Freshness.isFresh(pool, t0, testLimit), "instant, limit $testLimit")
        }
        assertNull(Freshness.age(pool, Clock.fixed(t0, ZoneOffset.UTC)))
    }

    @Test
    fun `Q-035-2 a pool exactly at the limit is fresh`() {
        val pool = QaPool("p1", tokenId("a"), tokenId("b"), dataTime = t0)
        val now = t0.plus(limit)
        assertTrue(Freshness.isFresh(pool, Clock.fixed(now, ZoneOffset.UTC), limit))
        assertTrue(Freshness.isFresh(pool, now, limit))
        // limit 0: only a pool read at "now" is fresh
        assertTrue(Freshness.isFresh(pool, Clock.fixed(t0, ZoneOffset.UTC), Duration.ZERO))
    }

    @Test
    fun `Q-035-3 a pool 1 ms over the limit is not fresh`() {
        val pool = QaPool("p1", tokenId("a"), tokenId("b"), dataTime = t0)
        val now = t0.plus(limit).plusMillis(1)
        assertFalse(Freshness.isFresh(pool, Clock.fixed(now, ZoneOffset.UTC), limit))
        assertFalse(Freshness.isFresh(pool, now, limit))
        assertFalse(Freshness.isFresh(pool, Clock.fixed(t0.plusMillis(1), ZoneOffset.UTC), Duration.ZERO))
    }

    @Test
    fun `Q-035-4 age is now minus dataTime, and 1 ms under the limit is fresh`() {
        val pool = QaPool("p1", tokenId("a"), tokenId("b"), dataTime = t0)
        val clock = Clock.fixed(t0.plusMillis(9_999), ZoneOffset.UTC)
        assertEquals(Duration.ofMillis(9_999), Freshness.age(pool, clock))
        assertEquals(Duration.ofMillis(9_999), Freshness.age(pool, clock.instant()))
        assertTrue(Freshness.isFresh(pool, clock, limit))
    }

    @Test
    fun `Q-035-5 the data age of a route is the largest age of its pools`() {
        val now = t0.plusSeconds(20)
        val pools =
            listOf(
                QaPool("p1", tokenId("a"), tokenId("b"), dataTime = t0.plusSeconds(18)),
                QaPool("p2", tokenId("b"), tokenId("c"), dataTime = t0.plusMillis(12_345)),
                QaPool("p3", tokenId("c"), tokenId("d"), dataTime = t0.plusSeconds(19)),
            )
        assertEquals(Duration.ofMillis(7_655), Freshness.dataAge(pools, now))
        assertEquals(Duration.ofSeconds(2), Freshness.dataAge(pools.take(1), now))
    }

    // ---------- Snapshot lookups (5.3) ----------

    private val a = token("a")
    private val b = token("b")
    private val c = token("c")
    private val d = token("d")
    private val ab1 = QaPool("ab1", a.id, b.id, t0)
    private val ba2 = QaPool("ba2", b.id, a.id, t0) // the same pair, the other token order
    private val bc = QaPool("bc", b.id, c.id, t0)
    private val ca = QaPool("ca", c.id, a.id, t0)
    private val cd = QaPool("cd", c.id, d.id, t0)

    private fun lookupSnapshot() = MarketSnapshot(listOf(ab1, ba2, bc, ca, cd), tokenMap(a, b, c, d))

    @Test
    fun `Q-035-6 pools between two tokens are the right pools for both token orders`() {
        val snapshot = lookupSnapshot()
        val ids = { first: Token, second: Token -> snapshot.poolsBetween(first.id, second.id).map { it.id.address }.toSet() }
        assertEquals(setOf("ab1", "ba2"), ids(a, b))
        assertEquals(setOf("ab1", "ba2"), ids(b, a))
        assertEquals(setOf("bc"), ids(b, c))
        assertEquals(setOf("bc"), ids(c, b))
        assertEquals(setOf("ca"), ids(a, c))
        assertEquals(setOf("ca"), ids(c, a))
        assertEquals(setOf("cd"), ids(d, c))
        assertEquals(2, snapshot.poolsBetween(b.id, a.id).size, "no pool twice")
    }

    @Test
    fun `Q-035-7 pools between two tokens with no common pool, or an unknown token, are empty`() {
        val snapshot = lookupSnapshot()
        assertTrue(snapshot.poolsBetween(a.id, d.id).isEmpty())
        assertTrue(snapshot.poolsBetween(d.id, a.id).isEmpty())
        assertTrue(snapshot.poolsBetween(a.id, tokenId("unknown")).isEmpty())
        assertTrue(snapshot.poolsBetween(tokenId("unknown"), a.id).isEmpty())
        assertTrue(snapshot.poolsBetween(a.id, TokenId("otherchain", "b")).isEmpty(), "other chain, same address")
    }

    @Test
    fun `Q-035-8 pools of a token are every pool with it on either side`() {
        val snapshot = lookupSnapshot()
        assertEquals(setOf("ab1", "ba2", "ca"), snapshot.poolsOf(a.id).map { it.id.address }.toSet())
        assertEquals(setOf("ab1", "ba2", "bc"), snapshot.poolsOf(b.id).map { it.id.address }.toSet())
        assertEquals(setOf("bc", "ca", "cd"), snapshot.poolsOf(c.id).map { it.id.address }.toSet())
        assertEquals(setOf("cd"), snapshot.poolsOf(d.id).map { it.id.address }.toSet())
        assertEquals(3, snapshot.poolsOf(a.id).size, "no pool twice")
        assertTrue(snapshot.poolsOf(tokenId("unknown")).isEmpty())
    }

    @Test
    fun `Q-035-9 the snapshot gives the token for an address`() {
        val noSymbol = token("e", symbol = "", decimals = 0)
        val bigDecimals = token("f", symbol = "F", decimals = 255)
        val snapshot =
            MarketSnapshot(
                listOf(ab1, QaPool("ef", noSymbol.id, bigDecimals.id, t0)),
                tokenMap(a, b, noSymbol, bigDecimals),
            )
        assertEquals(a, snapshot.token(tokenId("a")))
        assertEquals(noSymbol, snapshot.token(tokenId("e")), "PD-13 empty symbol is kept")
        assertEquals(255, snapshot.token(tokenId("f"))?.decimals)
        assertNull(snapshot.token(tokenId("unknown")))
        assertNull(snapshot.token(TokenId("otherchain", "a")), "same address on another chain")
    }

    @Test
    fun `Q-035-10 building fails when a pool token is not in the token map`() {
        assertFailsWith<Exception>("tokenB missing") { MarketSnapshot(listOf(ab1), tokenMap(a)) }
        assertFailsWith<Exception>("tokenA missing") { MarketSnapshot(listOf(ab1), tokenMap(b)) }
        assertFailsWith<Exception>("one pool of many") { MarketSnapshot(listOf(ab1, bc), tokenMap(a, b)) }
    }

    @Test
    fun `Q-035-11 FR-17 a token with no pool is not in the snapshot`() {
        val snapshot = MarketSnapshot(listOf(ab1), tokenMap(a, b, c))
        assertNull(snapshot.token(c.id))
        assertEquals(setOf(a, b), snapshot.tokens.toSet())
        assertTrue(snapshot.poolsOf(c.id).isEmpty())
    }

    @Test
    fun `Q-035-12 the snapshot does not change when its inputs change after it is built`() {
        val pools = mutableListOf<Pool>(ab1)
        val tokens = mutableMapOf(a.id to a, b.id to b)
        val snapshot = MarketSnapshot(pools, tokens)
        pools.add(bc)
        pools.clear()
        tokens.clear()
        assertEquals(listOf<Pool>(ab1), snapshot.pools.toList())
        assertEquals(a, snapshot.token(a.id))
        assertEquals(listOf<Pool>(ab1), snapshot.poolsBetween(a.id, b.id).toList())
    }

    // ---------- Market store (5.3) ----------

    @Test
    fun `Q-035-13 a new store starts with an empty snapshot`() {
        val snapshot = MarketStore().current()
        assertTrue(snapshot.pools.isEmpty())
        assertTrue(snapshot.tokens.isEmpty())
        assertNull(snapshot.token(a.id))
        assertTrue(snapshot.poolsOf(a.id).isEmpty())
    }

    @Test
    fun `Q-035-14 publish replaces the snapshot as a whole`() {
        val store = MarketStore()
        val first = MarketSnapshot(listOf(ab1), tokenMap(a, b))
        val second = MarketSnapshot(listOf(cd), tokenMap(c, d))
        store.publish(first)
        assertSame(first, store.current())
        store.publish(second)
        assertSame(second, store.current())
        assertNull(store.current().token(a.id), "nothing of the first snapshot is left")
        assertTrue(store.current().poolsBetween(a.id, b.id).isEmpty())
    }

    // ---------- Build time (5.3) ----------

    @Test
    fun `Q-035-15 a snapshot of 10,000 pools and 3,000 tokens builds in less than 100 ms`() {
        val tokens = (0 until 3_000).map { token("t$it") }
        val tokenMapAll = tokenMap(*tokens.toTypedArray())
        val pools =
            (0 until 10_000).map {
                val first = it % 3_000
                val second = (first + 1 + it / 3_000 * 7 + it % 11) % 3_000
                QaPool("p$it", tokens[first].id, tokens[if (second == first) (first + 1) % 3_000 else second].id, t0)
            }
        repeat(5) { MarketSnapshot(pools, tokenMapAll) }
        val times =
            (0 until 10)
                .map {
                    val start = System.nanoTime()
                    val snapshot = MarketSnapshot(pools, tokenMapAll)
                    val took = System.nanoTime() - start
                    assertEquals(10_000, snapshot.pools.size)
                    assertEquals(3_000, snapshot.tokens.size)
                    took
                }.sorted()
        val middleMs = (times[4] + times[5]) / 2 / 1_000_000.0
        println("Q-035-15 middle build time: $middleMs ms; all: ${times.map { it / 1_000_000.0 }}")
        assertTrue(middleMs < 100.0, "middle build time $middleMs ms")
    }

    // ---------- Many threads (5.3) ----------

    @Test
    fun `Q-035-16 readers on many threads never see a mixed snapshot while another thread publishes`() {
        val store = MarketStore()
        val readers = 8
        val publishes = 3_000
        val pool = Executors.newFixedThreadPool(readers + 1)
        val stop = AtomicBoolean(false)
        val problems = ConcurrentLinkedQueue<String>()
        val reads = AtomicLong()
        val started = CountDownLatch(readers)

        // Snapshot n: tokens g{n}-0..g{n}-(k-1), pools g{n}-p{i} between g{n}-i and g{n}-(i+1); k = 2 + n % 20.
        // A snapshot is whole when every pool, token, and lookup belongs to the same generation n.
        fun build(n: Int): MarketSnapshot {
            val k = 2 + n % 20
            val tokens = (0 until k).map { token("g$n-$it") }
            val pools = (0 until k - 1).map { QaPool("g$n-p$it", tokens[it].id, tokens[it + 1].id, t0) }
            return MarketSnapshot(pools, tokenMap(*tokens.toTypedArray()))
        }

        fun check(snapshot: MarketSnapshot) {
            if (snapshot.pools.isEmpty()) {
                if (snapshot.tokens.isNotEmpty()) problems.add("empty pools but tokens ${snapshot.tokens.size}")
                return
            }
            val generation = snapshot.pools.first().id.address.substringBefore("-")
            val k = 2 + generation.removePrefix("g").toInt() % 20
            if (snapshot.pools.size != k - 1) problems.add("$generation: ${snapshot.pools.size} pools, want ${k - 1}")
            if (snapshot.tokens.size != k) problems.add("$generation: ${snapshot.tokens.size} tokens, want $k")
            if (snapshot.pools.any { !it.id.address.startsWith("$generation-") }) problems.add("$generation: mixed pools")
            if (snapshot.tokens.any { !it.id.address.startsWith("$generation-") }) problems.add("$generation: mixed tokens")
            val between = snapshot.poolsBetween(tokenId("$generation-0"), tokenId("$generation-1"))
            if (between.map { it.id.address } != listOf("$generation-p0")) problems.add("$generation: poolsBetween $between")
            if (snapshot.token(tokenId("$generation-${k - 1}")) == null) problems.add("$generation: last token missing")
        }

        val futures =
            (0 until readers).map {
                pool.submit {
                    started.countDown()
                    while (!stop.get()) {
                        check(store.current())
                        reads.incrementAndGet()
                    }
                }
            }
        try {
            assertTrue(started.await(30, TimeUnit.SECONDS), "readers started")
            val publisher =
                pool.submit {
                    for (n in 1..publishes) store.publish(build(n)) // built on the publisher thread, while readers run
                }
            publisher.get(120, TimeUnit.SECONDS)
        } finally {
            stop.set(true)
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        }
        assertTrue(problems.isEmpty(), "mixed snapshots seen: ${problems.take(10)}")
        assertTrue(reads.get() > readers, "readers read (${reads.get()} reads)")
        assertEquals("g$publishes-p0", store.current().pools.first().id.address)
    }

    @Test
    fun `Q-035-17 a Pool from outside core works with the snapshot and the quote result`() {
        val pool = QaPool("x", a.id, b.id, dataTime = null)
        assertEquals(QuoteResult.NotEnoughLiquidity, pool.quote(a.id, BigInteger.TEN))
        val live = QaPool("y", a.id, b.id, dataTime = t0)
        assertEquals(QuoteResult.Filled(BigInteger.TEN), live.quote(a.id, BigInteger.TEN))
        val snapshot = MarketSnapshot(listOf(live), tokenMap(a, b))
        assertNotNull(snapshot.poolsBetween(b.id, a.id).singleOrNull())
    }
}
