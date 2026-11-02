package dexagg.core.search.qa041

// QA acceptance tests for SOLANADEXA-41: route search in the core (architecture.md 5.6, SOLANADEXA-13).
// Written by QA from the task's criteria. They use only the public API of `core` (RouteSearch,
// RouteSearchResult, Route, RouteHop, MarketSnapshot, Token, TokenId, Pool) and QA's own Pool, whose
// output is a simple whole-number multiple, so every expected value is computed by hand.
// The spec `acceptance-tests/tests/route-search/solanadexa-41-route-search.spec.ts` copies this file
// into a clean clone of the commit under test and runs it there.
// Every test name starts with its scenario ID.

import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.QuoteResult
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import dexagg.core.search.Route
import dexagg.core.search.RouteSearch
import dexagg.core.search.RouteSearchResult
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private val NOW: Instant = Instant.parse("2026-11-02T12:00:00Z")
private val LIMIT: Duration = Duration.ofSeconds(10)

private fun tok(name: String) = TokenId("qachain", name)

/**
 * QA's pool. From tokenA to tokenB the output is amountIn * mulAB, from tokenB to tokenA it is amountIn * mulBA,
 * then a fee of feeBps is taken from the output. An input above maxIn gives NotEnoughLiquidity.
 */
private class QaPool(
    address: String,
    override val tokenA: TokenId,
    override val tokenB: TokenId,
    private val mulAB: Long,
    private val mulBA: Long = 1,
    private val feeBps: Long = 0,
    ageMs: Long? = 1000,
    private val maxIn: BigInteger? = null,
) : Pool {
    override val id: PoolId = PoolId("qachain", address)
    override val dex: String = "QA DEX"
    override val dataTime: Instant? = ageMs?.let { NOW.minusMillis(it) }

    override fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult {
        require(amountIn.signum() > 0)
        if (dataTime == null) return QuoteResult.NotEnoughLiquidity
        if (maxIn != null && amountIn > maxIn) return QuoteResult.NotEnoughLiquidity
        val mul = if (input == tokenA) mulAB else mulBA
        val gross = amountIn.multiply(BigInteger.valueOf(mul))
        return QuoteResult.Filled(gross.multiply(BigInteger.valueOf(10_000 - feeBps)).divide(BigInteger.valueOf(10_000)))
    }
}

private fun pool(
    address: String,
    a: String,
    b: String,
    mulAB: Long,
    mulBA: Long = 1,
    feeBps: Long = 0,
    ageMs: Long? = 1000,
    maxIn: BigInteger? = null,
): Pool = QaPool(address, tok(a), tok(b), mulAB, mulBA, feeBps, ageMs, maxIn)

private fun snap(pools: List<Pool>): MarketSnapshot {
    val tokens = HashMap<TokenId, Token>()
    for (p in pools) for (id in listOf(p.tokenA, p.tokenB)) tokens[id] = Token(id, id.address, 6)
    return MarketSnapshot(pools, tokens)
}

private fun run(
    pools: List<Pool>,
    from: String,
    to: String,
    amount: BigInteger,
    hopLimit: Int = 3,
): RouteSearchResult = RouteSearch().search(snap(pools), tok(from), tok(to), amount, hopLimit, LIMIT, NOW)

private fun run(
    pools: List<Pool>,
    from: String,
    to: String,
    amount: Long,
    hopLimit: Int = 3,
): RouteSearchResult = run(pools, from, to, BigInteger.valueOf(amount), hopLimit)

private fun RouteSearchResult.route(): Route = (this as? RouteSearchResult.Found)?.route ?: fail("Expected Found, got $this")

private fun Route.poolNames(): List<String> = hops.map { it.pool.id.address }

private fun big(n: Long) = BigInteger.valueOf(n)

class Qa041RouteSearchTest {
    // ---- AC 1: best route and output for 1, 2, 3 hops ----

    @Test
    fun `Q-041-1 AC 1 best route with 1 hop`() {
        // Direct pools give 2x and 3x. A 2-hop path gives 1x * 2x = 2x. Best: direct 3x.
        val pools =
            listOf(
                pool("d2", "A", "B", 2),
                pool("d3", "A", "B", 3),
                pool("x1", "A", "M", 1),
                pool("x2", "M", "B", 2),
            )
        val route = run(pools, "A", "B", 100).route()
        assertEquals(listOf("d3"), route.poolNames())
        assertEquals(big(300), route.amountOut)
        assertEquals(big(100), route.amountIn)
        assertEquals(1, route.hops.size)
        assertEquals(tok("A"), route.hops[0].tokenIn)
        assertEquals(tok("B"), route.hops[0].tokenOut)
        assertEquals(big(100), route.hops[0].amountIn)
        assertEquals(big(300), route.hops[0].amountOut)
    }

    @Test
    fun `Q-041-2 AC 1 best route with 2 hops`() {
        // Direct gives 1x = 100. Via M: 2x then 3x = 600.
        val pools =
            listOf(
                pool("direct", "A", "B", 1),
                pool("p1", "A", "M", 2),
                pool("p2", "M", "B", 3),
            )
        val route = run(pools, "A", "B", 100).route()
        assertEquals(listOf("p1", "p2"), route.poolNames())
        assertEquals(big(600), route.amountOut)
        assertEquals(big(200), route.hops[0].amountOut)
        assertEquals(big(200), route.hops[1].amountIn)
        assertEquals(big(600), route.hops[1].amountOut)
        assertEquals(tok("M"), route.hops[0].tokenOut)
        assertEquals(tok("M"), route.hops[1].tokenIn)
    }

    @Test
    fun `Q-041-3 AC 1 best route with 3 hops`() {
        // 3 hops: 2x, 3x, 4x = 24x = 2400. 2 hops via M: 2x*3x = 600. Direct: 5x.
        val pools =
            listOf(
                pool("direct", "A", "B", 5),
                pool("a1", "A", "M", 2),
                pool("a2", "M", "B", 3),
                pool("b1", "A", "N", 2),
                pool("b2", "N", "O", 3),
                pool("b3", "O", "B", 4),
            )
        val route = run(pools, "A", "B", 100).route()
        assertEquals(listOf("b1", "b2", "b3"), route.poolNames())
        assertEquals(big(2400), route.amountOut)
        assertEquals(listOf(big(200), big(600), big(2400)), route.hops.map { it.amountOut })
    }

    @Test
    fun `Q-041-4 AC 1 amounts above 64 bits are exact`() {
        val amount = BigInteger("123456789012345678901234567890")
        val route = run(listOf(pool("p1", "A", "M", 7), pool("p2", "M", "B", 11)), "A", "B", amount).route()
        assertEquals(amount.multiply(big(77)), route.amountOut)
    }

    // ---- AC 2: no network fee input ----

    @Test
    fun `Q-041-5 AC 2 search takes no network fee input`() {
        val method = RouteSearch::class.java.methods.single { it.name == "search" }
        assertEquals(
            listOf(
                MarketSnapshot::class.java,
                TokenId::class.java,
                TokenId::class.java,
                BigInteger::class.java,
                Int::class.javaPrimitiveType,
                Duration::class.java,
                Instant::class.java,
            ),
            method.parameterTypes.toList(),
        )
    }

    // ---- AC 3: hop limit ----

    @Test
    fun `Q-041-6 AC 3 limit 1 uses only direct pools`() {
        val pools = listOf(pool("direct", "A", "B", 1), pool("p1", "A", "M", 5), pool("p2", "M", "B", 5))
        val route = run(pools, "A", "B", 100, hopLimit = 1).route()
        assertEquals(listOf("direct"), route.poolNames())
        assertEquals(big(100), route.amountOut)
    }

    @Test
    fun `Q-041-7 AC 3 limit 2 never gives 3 hops`() {
        val pools =
            listOf(
                pool("direct", "A", "B", 1),
                pool("b1", "A", "N", 5),
                pool("b2", "N", "O", 5),
                pool("b3", "O", "B", 5),
            )
        val route = run(pools, "A", "B", 100, hopLimit = 2).route()
        assertEquals(listOf("direct"), route.poolNames())
        for (limit in 1..3) {
            val r = run(pools, "A", "B", 100, hopLimit = limit).route()
            assertTrue(r.hops.size <= limit, "limit $limit gave ${r.hops.size} hops")
        }
    }

    @Test
    fun `Q-041-8 AC 3 only path is longer than the limit gives no path`() {
        val pools = listOf(pool("p1", "A", "M", 1), pool("p2", "M", "B", 1))
        assertEquals(RouteSearchResult.NoPath, run(pools, "A", "B", 100, hopLimit = 1))
        assertTrue(run(pools, "A", "B", 100, hopLimit = 2) is RouteSearchResult.Found)
    }

    // ---- AC 4: freshness ----

    @Test
    fun `Q-041-9 AC 4 old pool is never used even if it gives more`() {
        val pools = listOf(pool("old", "A", "B", 9, ageMs = 10_001), pool("fresh", "A", "B", 1))
        val route = run(pools, "A", "B", 100).route()
        assertEquals(listOf("fresh"), route.poolNames())
        assertEquals(big(100), route.amountOut)
    }

    @Test
    fun `Q-041-10 AC 4 age equal to the limit is fresh and one ms more is old`() {
        val atLimit = listOf(pool("edge", "A", "B", 3, ageMs = 10_000))
        assertEquals(big(300), run(atLimit, "A", "B", 100).route().amountOut)
        val over = listOf(pool("edge", "A", "B", 3, ageMs = 10_001))
        assertEquals(RouteSearchResult.NoFreshPath, run(over, "A", "B", 100))
    }

    @Test
    fun `Q-041-11 AC 4 pool with no data time is never used`() {
        val pools = listOf(pool("nodata", "A", "B", 9, ageMs = null), pool("fresh", "A", "B", 2))
        assertEquals(listOf("fresh"), run(pools, "A", "B", 100).route().poolNames())
    }

    @Test
    fun `Q-041-12 AC 4 an old pool on one hop blocks that path`() {
        // Path via M is better but its second hop is old. The direct pool is used.
        val pools =
            listOf(
                pool("direct", "A", "B", 1),
                pool("p1", "A", "M", 5),
                pool("p2", "M", "B", 5, ageMs = 60_000),
            )
        assertEquals(listOf("direct"), run(pools, "A", "B", 100).route().poolNames())
    }

    @Test
    fun `Q-041-13 AC 4 no fresh path gives its own result, no path at all gives another`() {
        val old = listOf(pool("old", "A", "B", 2, ageMs = 60_000))
        assertEquals(RouteSearchResult.NoFreshPath, run(old, "A", "B", 100))
        val unrelated = listOf(pool("other", "A", "C", 2))
        assertEquals(RouteSearchResult.NoPath, run(unrelated + pool("o2", "D", "B", 1), "A", "B", 100))
    }

    @Test
    fun `Q-041-14 AC 4 old pools count for no path but fresh path beyond the limit does not`() {
        // Old direct pool exists within limit 1; the fresh path needs 2 hops. Paths exist, none is fresh.
        val pools = listOf(pool("old", "A", "B", 2, ageMs = 60_000), pool("p1", "A", "M", 1), pool("p2", "M", "B", 1))
        assertEquals(RouteSearchResult.NoFreshPath, run(pools, "A", "B", 100, hopLimit = 1))
        assertTrue(run(pools, "A", "B", 100, hopLimit = 2) is RouteSearchResult.Found)
    }

    // ---- AC 5: data age ----

    @Test
    fun `Q-041-15 AC 5 data age is the oldest age of the pools of the route`() {
        val pools = listOf(pool("p1", "A", "M", 2, ageMs = 2000), pool("p2", "M", "B", 2, ageMs = 7000))
        val route = run(pools, "A", "B", 100).route()
        assertEquals(Duration.ofMillis(7000), route.dataAge)
        assertTrue(route.dataAge <= LIMIT)
    }

    @Test
    fun `Q-041-16 AC 5 data age of a route at the limit is within the limit`() {
        val route = run(listOf(pool("p1", "A", "B", 2, ageMs = 10_000)), "A", "B", 100).route()
        assertEquals(LIMIT, route.dataAge)
    }

    @Test
    fun `Q-041-17 AC 5 data age counts only pools of the chosen route`() {
        val pools = listOf(pool("best", "A", "B", 5, ageMs = 500), pool("worse", "A", "B", 1, ageMs = 9000))
        assertEquals(Duration.ofMillis(500), run(pools, "A", "B", 100).route().dataAge)
    }

    // ---- AC 8: pool fee ----

    @Test
    fun `Q-041-18 AC 8 a pool that takes a fee changes the choice`() {
        // Without fee the first pool gives 300. With a 40 percent fee it gives 180, so the 2x pool (200) wins.
        val pools = listOf(pool("fee", "A", "B", 3, feeBps = 4000), pool("plain", "A", "B", 2))
        val route = run(pools, "A", "B", 100).route()
        assertEquals(listOf("plain"), route.poolNames())
        assertEquals(big(200), route.amountOut)
        val withoutFee = run(listOf(pool("fee", "A", "B", 3), pool("plain", "A", "B", 2)), "A", "B", 100).route()
        assertEquals(listOf("fee"), withoutFee.poolNames())
    }

    @Test
    fun `Q-041-19 AC 8 the fee on one hop is in the output of the route`() {
        val pools = listOf(pool("p1", "A", "M", 2, feeBps = 500), pool("p2", "M", "B", 3))
        val route = run(pools, "A", "B", 100).route()
        assertEquals(big(190), route.hops[0].amountOut)
        assertEquals(big(570), route.amountOut)
    }

    // ---- AC 9: not enough liquidity ----

    @Test
    fun `Q-041-20 AC 9 a pool with not enough liquidity is skipped`() {
        val pools = listOf(pool("big", "A", "B", 9, maxIn = big(50)), pool("small", "A", "B", 2))
        assertEquals(listOf("small"), run(pools, "A", "B", 100).route().poolNames())
        assertEquals(listOf("big"), run(pools, "A", "B", 50).route().poolNames())
    }

    @Test
    fun `Q-041-21 AC 9 a path that cannot take the amount is not chosen`() {
        val pools =
            listOf(
                pool("direct", "A", "B", 1),
                pool("p1", "A", "M", 5),
                pool("p2", "M", "B", 5, maxIn = big(100)),
            )
        // 100 in -> 500 at M, the second hop takes at most 100: path fails; direct is used.
        assertEquals(listOf("direct"), run(pools, "A", "B", 100).route().poolNames())
    }

    @Test
    fun `Q-041-22 AC 9 fresh paths that cannot take the amount give their own result`() {
        val pools = listOf(pool("p1", "A", "B", 3, maxIn = big(10)), pool("p2", "A", "M", 1), pool("p3", "M", "B", 1, maxIn = big(10)))
        assertEquals(RouteSearchResult.NotEnoughLiquidity, run(pools, "A", "B", 100))
    }

    @Test
    fun `Q-041-23 AC 9 the four results are different`() {
        val found = run(listOf(pool("p", "A", "B", 1)), "A", "B", 10)
        val noPath = run(listOf(pool("p", "A", "C", 1)), "A", "B", 10)
        val noFresh = run(listOf(pool("p", "A", "B", 1, ageMs = 99_000)), "A", "B", 10)
        val noLiquidity = run(listOf(pool("p", "A", "B", 1, maxIn = big(5))), "A", "B", 10)
        val all = listOf(found, noPath, noFresh, noLiquidity).map { it::class }
        assertEquals(4, all.toSet().size)
    }

    // ---- Technical: ties ----

    @Test
    fun `Q-041-24 rule 3 equal output goes to fewer hops`() {
        val pools = listOf(pool("aa", "A", "M", 2), pool("ab", "M", "B", 3), pool("zz", "A", "B", 6))
        val route = run(pools, "A", "B", 100).route()
        assertEquals(big(600), route.amountOut)
        assertEquals(listOf("zz"), route.poolNames())
    }

    @Test
    fun `Q-041-25 rule 3 equal output and hops go to pool addresses in text order`() {
        // Text order: "pool10" comes before "pool9".
        for (reversed in listOf(false, true)) {
            val list = listOf(pool("pool9", "A", "B", 2), pool("pool10", "A", "B", 2))
            val pools = if (reversed) list.reversed() else list
            assertEquals(listOf("pool10"), run(pools, "A", "B", 100).route().poolNames())
        }
    }

    @Test
    fun `Q-041-26 rule 3 two-hop paths with equal output compare addresses hop by hop`() {
        for (reversed in listOf(false, true)) {
            val list =
                listOf(
                    pool("b1", "A", "N", 2),
                    pool("b2", "N", "B", 3),
                    pool("a1", "A", "M", 3),
                    pool("a2", "M", "B", 2),
                )
            val pools = if (reversed) list.reversed() else list
            assertEquals(listOf("a1", "a2"), run(pools, "A", "B", 100).route().poolNames())
        }
    }

    // ---- Technical: no token twice ----

    @Test
    fun `Q-041-27 no token is twice in a path`() {
        // A -> B -> A -> C would give 10x * 10x * 1x, but A is twice. Only the direct pool is allowed.
        val pools = listOf(pool("p1", "A", "B", 10), pool("p2", "B", "A", 10), pool("p3", "A", "C", 1))
        val route = run(pools, "A", "C", 100).route()
        assertEquals(listOf("p3"), route.poolNames())
        assertEquals(big(100), route.amountOut)
    }

    @Test
    fun `Q-041-28 no token is twice in any found route of many random snapshots`() {
        val random = Random(41)
        repeat(50) {
            val pools = randomPools(random, 6, 12)
            val result = RouteSearch().search(snap(pools), tok("T0"), tok("T5"), big(500), 3, LIMIT, NOW)
            if (result is RouteSearchResult.Found) {
                val tokens =
                    listOf(
                        result.route.hops
                            .first()
                            .tokenIn,
                    ) + result.route.hops.map { it.tokenOut }
                assertEquals(tokens.size, tokens.toSet().size, "token twice in $tokens")
                assertEquals(tok("T0"), tokens.first())
                assertEquals(tok("T5"), tokens.last())
            }
        }
    }

    // ---- Technical: same as checking every path (QA's own reference) ----

    private fun randomPools(
        random: Random,
        tokenCount: Int,
        poolCount: Int,
    ): List<Pool> =
        (0 until poolCount).map { i ->
            val a = random.nextInt(tokenCount)
            var b = random.nextInt(tokenCount - 1)
            if (b >= a) b++
            pool(
                "r%02d".format(i),
                "T$a",
                "T$b",
                1L + random.nextInt(4),
                1L + random.nextInt(4),
                feeBps = random.nextInt(4) * 100L,
                ageMs = if (random.nextInt(8) == 0) null else random.nextInt(14_000) + 1L,
                maxIn = if (random.nextInt(4) == 0) big(200L + random.nextInt(4000)) else null,
            )
        }

    private fun fresh(p: Pool) = p.dataTime != null && Duration.between(p.dataTime, NOW) <= LIMIT

    /** Returns "NoPath", "NoFresh", "NoLiquidity" or "output/hops" for the best path. Checks every simple path. */
    private fun reference(
        pools: List<Pool>,
        from: TokenId,
        to: TokenId,
        amount: BigInteger,
        hopLimit: Int,
    ): String {
        var anyPath = false
        var anyFreshPath = false
        var best: BigInteger? = null
        var bestHops = 0
        val allTokens = pools.flatMap { listOf(it.tokenA, it.tokenB) }.toSet()

        fun walk(
            at: TokenId,
            visited: Set<TokenId>,
            hops: Int,
            allFresh: Boolean,
            carried: BigInteger?,
        ) {
            for (next in allTokens) {
                if (next in visited) continue
                val between = pools.filter { setOf(it.tokenA, it.tokenB) == setOf(at, next) }
                if (between.isEmpty()) continue
                val freshPools = between.filter { fresh(it) }
                val out =
                    if (carried == null) {
                        null
                    } else {
                        freshPools.mapNotNull { (it.quote(at, carried) as? QuoteResult.Filled)?.amountOut }.maxOrNull()
                    }
                val stillFresh = allFresh && freshPools.isNotEmpty()
                if (next == to) {
                    anyPath = true
                    if (stillFresh) anyFreshPath = true
                    if (out != null) {
                        val current = best
                        if (current == null || out > current || (out == current && hops + 1 < bestHops)) {
                            best = out
                            bestHops = hops + 1
                        }
                    }
                } else if (hops + 1 < hopLimit) {
                    // A hop that gives 0 cannot feed the next hop (a pool needs an input above 0).
                    val feed = if (out != null && out.signum() > 0) out else null
                    walk(next, visited + next, hops + 1, stillFresh, feed)
                }
            }
        }
        walk(from, setOf(from), 0, true, amount)
        return when {
            !anyPath -> "NoPath"
            !anyFreshPath -> "NoFresh"
            best == null -> "NoLiquidity"
            else -> "$best/$bestHops"
        }
    }

    @Test
    fun `Q-041-29 result is the same as checking every path on 300 random snapshots`() {
        val random = Random(20261103)
        val seen = HashSet<String>()
        repeat(300) { case ->
            val tokens = 3 + random.nextInt(4)
            val pools = randomPools(random, tokens, 3 + random.nextInt(8))
            val hopLimit = 1 + random.nextInt(3)
            val amount = big(100L + random.nextInt(900))
            val from = tok("T0")
            val to = tok("T${tokens - 1}")
            val expected = reference(pools, from, to, amount, hopLimit)
            val actual = RouteSearch().search(snap(pools), from, to, amount, hopLimit, LIMIT, NOW)
            val actualText =
                when (actual) {
                    RouteSearchResult.NoPath -> "NoPath"
                    RouteSearchResult.NoFreshPath -> "NoFresh"
                    RouteSearchResult.NotEnoughLiquidity -> "NoLiquidity"
                    is RouteSearchResult.Found -> "${actual.route.amountOut}/${actual.route.hops.size}"
                }
            seen += if (expected.contains('/')) "Found" else expected
            assertEquals(expected, actualText, "case $case, limit $hopLimit, pools ${pools.map { it.id.address }}")
        }
        assertTrue(seen.size >= 3, "random cases should hit several outcomes, got $seen")
    }

    // ---- Technical: speed budget (architecture.md 5.6 rule 5), QA's own snapshot ----

    @Test
    fun `Q-041-30 speed budget 3 hops on 10000 pools and 3000 tokens in less than 300 ms`() {
        val random = Random(7)
        val tokenCount = 3000
        val pools = ArrayList<Pool>()
        for (i in 0 until 10_000) {
            // 30 percent of the pools hold hub H0, 30 percent hub H1, the rest hold two small tokens.
            val roll = random.nextInt(100)
            val a =
                if (roll < 30) {
                    "H0"
                } else if (roll < 60) {
                    "H1"
                } else {
                    "S${random.nextInt(tokenCount - 2)}"
                }
            var b = "S${random.nextInt(tokenCount - 2)}"
            if (a == b) b = "S${(b.drop(1).toInt() + 1) % (tokenCount - 2)}"
            pools += pool("sp%05d".format(i), a, b, 1L + random.nextInt(3), 1L + random.nextInt(3))
        }
        val snapshot = snap(pools)
        val search = RouteSearch()

        fun median(
            from: String,
            to: String,
        ): Double {
            repeat(5) { search.search(snapshot, tok(from), tok(to), big(1_000_000), 3, LIMIT, NOW) }
            val times =
                (1..10)
                    .map {
                        val start = System.nanoTime()
                        search.search(snapshot, tok(from), tok(to), big(1_000_000), 3, LIMIT, NOW)
                        (System.nanoTime() - start) / 1e6
                    }.sorted()
            return (times[4] + times[5]) / 2
        }
        val hubs = median("H0", "H1")
        val small = median("S1", "S2")
        println("QA speed: hub to hub $hubs ms, small to small $small ms")
        assertTrue(hubs < 300, "hub to hub took $hubs ms")
        assertTrue(small < 300, "small to small took $small ms")
        assertNotNull(snapshot.token(tok("H0")))
    }
}
