package dexagg.core.search

import dexagg.core.market.Freshness
import dexagg.core.market.Pool
import dexagg.core.market.QuoteResult
import dexagg.core.market.TokenId
import java.math.BigInteger
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** Rule 4: the result is the same as checking every path (ADR-005). */
class RouteSearchRandomTest {
    private class Reference(
        val outcome: String,
        val addresses: List<String> = emptyList(),
        val amountOut: BigInteger? = null,
    )

    /** The simple "check every path" version: lists every path of tokens, then walks each by rule 2. */
    private fun reference(
        pools: List<Pool>,
        from: TokenId,
        to: TokenId,
        amount: BigInteger,
        hopLimit: Int,
    ): Reference {
        val tokens = pools.flatMap { listOf(it.tokenA, it.tokenB) }.toSet()
        val paths = ArrayList<List<TokenId>>()

        fun grow(path: List<TokenId>) {
            if (path.last() == to) {
                paths.add(path)
                return
            }
            if (path.size > hopLimit) return
            for (token in tokens) if (token !in path) grow(path + token)
        }
        grow(listOf(from))

        fun between(
            a: TokenId,
            b: TokenId,
        ) = pools.filter { (it.tokenA == a && it.tokenB == b) || (it.tokenA == b && it.tokenB == a) }

        val connected = paths.filter { path -> path.zipWithNext().all { (a, b) -> between(a, b).isNotEmpty() } }
        if (connected.isEmpty()) return Reference("NoPath")
        val freshOf = { pool: Pool -> Freshness.isFresh(pool, NOW, LIMIT) }
        val freshPaths = connected.filter { path -> path.zipWithNext().all { (a, b) -> between(a, b).any(freshOf) } }
        if (freshPaths.isEmpty()) return Reference("NoFreshPath")

        class Walk(
            val addresses: List<String>,
            val out: BigInteger,
        )

        val walks =
            freshPaths.mapNotNull { path ->
                var money = amount
                val used = ArrayList<String>()
                for ((a, b) in path.zipWithNext()) {
                    if (money.signum() == 0) return@mapNotNull null
                    val options =
                        between(a, b).filter(freshOf).mapNotNull { pool ->
                            (pool.quote(a, money) as? QuoteResult.Filled)?.let { pool.id.address to it.amountOut }
                        }
                    val top = options.maxOfOrNull { it.second } ?: return@mapNotNull null
                    val pick = options.filter { it.second == top }.minOf { it.first }
                    used.add(pick)
                    money = top
                }
                Walk(used, money)
            }
        if (walks.isEmpty()) return Reference("NotEnoughLiquidity")
        val bestOut = walks.maxOf { it.out }
        val bestWalks = walks.filter { it.out == bestOut }
        val fewest = bestWalks.minOf { it.addresses.size }
        val winner =
            bestWalks.filter { it.addresses.size == fewest }.minWith { l, r ->
                l.addresses
                    .zip(r.addresses)
                    .map { (x, y) -> x.compareTo(y) }
                    .firstOrNull { it != 0 } ?: 0
            }
        return Reference("Found", winner.addresses, winner.out)
    }

    @Test
    fun `F-13 AC 12 search equals checking every path on 300 random snapshots`() {
        val random = Random(20261102L)
        var found = 0
        val outcomes = HashSet<String>()
        repeat(300) { case ->
            val tokenNames = listOf("t0", "t1", "t2", "t3", "t4", "t5")
            val pools =
                (0 until 4 + random.nextInt(10)).map { index ->
                    val a = random.nextInt(tokenNames.size)
                    val b = (a + 1 + random.nextInt(tokenNames.size - 1)) % tokenNames.size
                    // Small reserve choices make equal outputs (ties) common.
                    val reserves = longArrayOf(10, 100, 1000, 1000, 5000)
                    cp(
                        address = "p${random.nextInt(100).toString().padStart(2, '0')}-$index",
                        a = tokenNames[a],
                        b = tokenNames[b],
                        reserveA = reserves[random.nextInt(reserves.size)],
                        reserveB = reserves[random.nextInt(reserves.size)],
                        feeBps = if (random.nextInt(3) == 0) 30 else 0,
                        ageSeconds = listOf<Long?>(1, 5, 10, 11, null, 1, 1)[random.nextInt(7)],
                        maxAmountIn = if (random.nextInt(4) == 0) listOf(5L, 50L, 500L)[random.nextInt(3)] else null,
                    )
                }
            val from = tokenNames[random.nextInt(tokenNames.size)]
            val to = tokenNames.filter { it != from }[random.nextInt(tokenNames.size - 1)]
            val amount = listOf(1L, 10L, 100L, 1000L)[random.nextInt(4)]
            val hopLimit = 1 + random.nextInt(4)

            val expected = reference(pools, tid(from), tid(to), BigInteger.valueOf(amount), hopLimit)
            val actual = search(pools, from, to, amount, hopLimit)
            val message = "case $case"
            when (actual) {
                is RouteSearchResult.Found -> {
                    found++
                    assertEquals("Found", expected.outcome, message)
                    assertEquals(expected.addresses, actual.route.hops.map { it.pool.id.address }, message)
                    assertEquals(expected.amountOut, actual.route.amountOut, message)
                    val tokens =
                        listOf(
                            actual.route.hops
                                .first()
                                .tokenIn,
                        ) + actual.route.hops.map { it.tokenOut }
                    assertEquals(tokens.size, tokens.toSet().size, message)
                    assert(actual.route.hops.size <= hopLimit)
                }

                RouteSearchResult.NoPath -> {
                    assertEquals("NoPath", expected.outcome, message)
                }

                RouteSearchResult.NoFreshPath -> {
                    assertEquals("NoFreshPath", expected.outcome, message)
                }

                RouteSearchResult.NotEnoughLiquidity -> {
                    assertEquals("NotEnoughLiquidity", expected.outcome, message)
                }
            }
            outcomes.add(expected.outcome)
        }
        // The random cases must reach every outcome, or the comparison proves little.
        assertEquals(setOf("Found", "NoPath", "NoFreshPath", "NotEnoughLiquidity"), outcomes)
        assert(found > 50) { "only $found found routes" }
    }
}
