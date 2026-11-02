package dexagg.core.search

import dexagg.core.market.Pool
import java.math.BigInteger
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class RouteSearchTest {
    private fun Route.poolAddresses(): List<String> = hops.map { it.pool.id.address }

    private fun big(value: Long): BigInteger = BigInteger.valueOf(value)

    @Test
    fun `F-13 AC 1 best route with 1 hop, output computed by hand`() {
        // p1: 2000 * 100 / 1100 = 181. p2: 1500 * 100 / 1100 = 136. The 2-hop path through z gives less.
        val pools =
            listOf(
                cp("p1", "x", "y", 1000, 2000),
                cp("p2", "x", "y", 1000, 1500),
                cp("z1", "x", "z", 1000, 1000),
                cp("z2", "z", "y", 1000, 1000),
            )
        val route = search(pools, "x", "y", 100).route()
        assertEquals(listOf("p1"), route.poolAddresses())
        assertEquals(big(181), route.amountOut)
        assertEquals(big(100), route.amountIn)
        assertEquals(RouteHop(pools[0], tid("x"), tid("y"), big(100), big(181)), route.hops.single())
    }

    @Test
    fun `F-13 AC 1 best route with 2 hops, output computed by hand`() {
        // x to z: 1000 * 100 / 1100 = 90. z to y: 2000 * 90 / 1090 = 165. Direct: 100 * 100 / 1100 = 9.
        val pools =
            listOf(
                cp("direct", "x", "y", 1000, 100),
                cp("xz", "x", "z", 1000, 1000),
                cp("zy", "z", "y", 1000, 2000),
            )
        val route = search(pools, "x", "y", 100).route()
        assertEquals(listOf("xz", "zy"), route.poolAddresses())
        assertEquals(listOf(big(90), big(165)), route.hops.map { it.amountOut })
        assertEquals(listOf(tid("x"), tid("z")), route.hops.map { it.tokenIn })
        assertEquals(listOf(tid("z"), tid("y")), route.hops.map { it.tokenOut })
        assertEquals(big(90), route.hops[1].amountIn)
        assertEquals(big(165), route.amountOut)
    }

    @Test
    fun `F-13 AC 1 best route with 3 hops, output computed by hand`() {
        // x to a: 90. a to b: 1000 * 90 / 1090 = 82. b to y: 10000 * 82 / 1082 = 757.
        // Direct x to y gives 90. The 2-hop path x, a, y gives 82.
        val pools =
            listOf(
                cp("direct", "x", "y", 1000, 1000),
                cp("xa", "x", "a", 1000, 1000),
                cp("ab", "a", "b", 1000, 1000),
                cp("by", "b", "y", 1000, 10000),
                cp("ay", "a", "y", 1000, 1000),
            )
        val route = search(pools, "x", "y", 100).route()
        assertEquals(listOf("xa", "ab", "by"), route.poolAddresses())
        assertEquals(big(757), route.amountOut)
    }

    @Test
    fun `F-13 AC 2 the choice follows pool outputs only, whatever the pool name or DEX`() {
        // The search has no network fee input. Two pools with the same output: the smaller address wins.
        val pools = listOf(cp("b", "x", "y", 1000, 1000), cp("a", "x", "y", 1000, 1000))
        assertEquals(listOf("a"), search(pools, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 3 limit 1 uses only direct pools`() {
        val pools =
            listOf(
                cp("direct", "x", "y", 1000, 100),
                cp("xz", "x", "z", 1000, 1000),
                cp("zy", "z", "y", 1000, 2000),
            )
        assertEquals(listOf("direct"), search(pools, "x", "y", 100, hopLimit = 1).route().poolAddresses())
        assertEquals(listOf("xz", "zy"), search(pools, "x", "y", 100, hopLimit = 2).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 3 no route has more hops than the limit`() {
        val pools = listOf(cp("xa", "x", "a", 1000, 1000), cp("ab", "a", "b", 1000, 1000), cp("by", "b", "y", 1000, 1000))
        assertEquals(RouteSearchResult.NoPath, search(pools, "x", "y", 100, hopLimit = 2))
        assertEquals(RouteSearchResult.NoPath, search(pools, "x", "y", 100, hopLimit = 1))
        assertEquals(3, search(pools, "x", "y", 100, hopLimit = 3).route().hops.size)
    }

    @Test
    fun `F-13 AC 4 an old pool is never in a route, even when it gives more`() {
        val pools =
            listOf(
                cp("old", "x", "y", 1000, 100000, ageSeconds = 11),
                cp("nullTime", "x", "y", 1000, 100000, ageSeconds = null),
                cp("fresh", "x", "y", 1000, 1000),
            )
        assertEquals(listOf("fresh"), search(pools, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 4 a pool exactly at the freshness limit is used`() {
        val pools = listOf(cp("edge", "x", "y", 1000, 1000, ageSeconds = 10))
        assertEquals(listOf("edge"), search(pools, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 4 a path with an old hop is not used when a fresh path exists`() {
        val pools =
            listOf(
                cp("xz", "x", "z", 1000, 1000),
                cp("zy", "z", "y", 1000, 100000, ageSeconds = 30),
                cp("direct", "x", "y", 1000, 1000),
            )
        assertEquals(listOf("direct"), search(pools, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 5 the data age is the oldest age of the pools of the route`() {
        val pools =
            listOf(
                cp("xz", "x", "z", 1000, 1000, ageSeconds = 2),
                cp("zy", "z", "y", 1000, 1000, ageSeconds = 7),
            )
        val route = search(pools, "x", "y", 100).route()
        assertEquals(Duration.ofSeconds(7), route.dataAge)
        assert(route.dataAge <= LIMIT)
    }

    @Test
    fun `F-13 AC 8 a pool fee changes the route choice`() {
        // Both pools have equal reserves. Without the fee, "a" would win on the address tie.
        val withFee = cp("a", "x", "y", 1000, 1000, feeBps = 3000)
        val noFee = cp("b", "x", "y", 1000, 1000)
        val route = search(listOf(withFee, noFee), "x", "y", 100).route()
        assertEquals(listOf("b"), route.poolAddresses())
        assertEquals(big(90), route.amountOut)
        assertEquals(listOf("a"), search(listOf(withFee.copy(feeBps = 0), noFee), "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 8 a pool fee on one hop makes another path win`() {
        val pools =
            listOf(
                cp("direct", "x", "y", 1000, 1000, feeBps = 9000),
                cp("xz", "x", "z", 100000, 100000),
                cp("zy", "z", "y", 100000, 100000),
            )
        assertEquals(listOf("xz", "zy"), search(pools, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 9 a pool that cannot take the amount is skipped`() {
        val pools =
            listOf(
                cp("big", "x", "y", 1000, 100000, maxAmountIn = 50),
                cp("small", "x", "y", 1000, 1000),
            )
        assertEquals(listOf("small"), search(pools, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `F-13 AC 9 a path that cannot take the amount is not chosen`() {
        val pools =
            listOf(
                cp("direct", "x", "y", 1000, 1000),
                cp("xz", "x", "z", 1000, 1000),
                cp("zy", "z", "y", 1000, 100000, maxAmountIn = 10),
            )
        assertEquals(listOf("direct"), search(pools, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `result tells no path at all`() {
        val pools = listOf(cp("xz", "x", "z", 1000, 1000), cp("wy", "w", "y", 1000, 1000))
        assertEquals(RouteSearchResult.NoPath, search(pools, "x", "y", 100))
    }

    @Test
    fun `result tells no path when the only path is longer than the limit, even if its pools are old`() {
        val pools = listOf(cp("xz", "x", "z", 1000, 1000, ageSeconds = 99), cp("zy", "z", "y", 1000, 1000, ageSeconds = 99))
        assertEquals(RouteSearchResult.NoPath, search(pools, "x", "y", 100, hopLimit = 1))
    }

    @Test
    fun `result tells paths exist but a hop has no fresh pool`() {
        val pools =
            listOf(
                cp("xz", "x", "z", 1000, 1000),
                cp("zy", "z", "y", 1000, 1000, ageSeconds = 99),
                cp("zy2", "z", "y", 1000, 1000, ageSeconds = null),
                cp("direct", "x", "y", 1000, 1000, ageSeconds = 11),
            )
        assertEquals(RouteSearchResult.NoFreshPath, search(pools, "x", "y", 100))
    }

    @Test
    fun `result tells fresh paths exist but none can take the amount`() {
        val pools =
            listOf(
                cp("direct", "x", "y", 1000, 1000, maxAmountIn = 10),
                cp("xz", "x", "z", 1000, 1000),
                cp("zy", "z", "y", 1000, 1000, maxAmountIn = 10),
            )
        assertEquals(RouteSearchResult.NotEnoughLiquidity, search(pools, "x", "y", 100))
    }

    @Test
    fun `a middle hop that gives 0 cannot take the amount`() {
        // x to z: 1 * 1 / 1001 = 0, so the path cannot go on.
        val pools = listOf(cp("xz", "x", "z", 1000, 1), cp("zy", "z", "y", 1000, 1000))
        assertEquals(RouteSearchResult.NotEnoughLiquidity, search(pools, "x", "y", 1))
    }

    @Test
    fun `rule 3 ties go to fewer hops`() {
        // Direct gives 90. The path through z gives 1000 * 90 / (910 + 90) = 90.
        val pools =
            listOf(
                cp("a-xz", "x", "z", 1000, 1000),
                cp("a-zy", "z", "y", 910, 1000),
                cp("z-direct", "x", "y", 1000, 1000),
            )
        val route = search(pools, "x", "y", 100).route()
        assertEquals(big(90), route.amountOut)
        assertEquals(listOf("z-direct"), route.poolAddresses())
    }

    @Test
    fun `rule 3 ties with equal hops go to the pool addresses in text order, whatever the input order`() {
        val pathZ = listOf(cp("z1", "x", "z", 1000, 1000), cp("z2", "z", "y", 1000, 1000))
        val pathW = listOf(cp("a1", "x", "w", 1000, 1000), cp("a2", "w", "y", 1000, 1000))
        val expected = listOf("a1", "a2")
        assertEquals(expected, search(pathZ + pathW, "x", "y", 100).route().poolAddresses())
        assertEquals(expected, search(pathW + pathZ, "x", "y", 100).route().poolAddresses())
        // First hop equal: the second hop decides.
        val shared = cp("m1", "x", "z", 1000, 1000)
        val second = listOf(cp("s9", "z", "y", 1000, 1000), cp("s2", "z", "y", 1000, 1000))
        assertEquals(listOf("m1", "s2"), search(listOf(shared) + second, "x", "y", 100).route().poolAddresses())
    }

    @Test
    fun `no token is twice in a path`() {
        val pools =
            listOf(
                cp("xz", "x", "z", 1000, 1000),
                cp("zw", "z", "w", 1000, 1000),
                cp("wx", "w", "x", 1000, 1000),
                cp("wy", "w", "y", 1000, 1000),
                cp("zy", "z", "y", 1000, 1000),
            )
        val route = search(pools, "x", "y", 100, hopLimit = 5).route()
        val tokens = listOf(route.hops.first().tokenIn) + route.hops.map { it.tokenOut }
        assertEquals(tokens.size, tokens.toSet().size)
    }

    @Test
    fun `the amounts are chained from hop to hop`() {
        val pools = listOf(cp("xz", "x", "z", 1000, 1000), cp("zy", "z", "y", 1000, 2000))
        val route = search(pools, "x", "y", 100).route()
        assertEquals(route.amountIn, route.hops.first().amountIn)
        assertEquals(route.hops[0].amountOut, route.hops[1].amountIn)
        assertEquals(route.amountOut, route.hops.last().amountOut)
        assertSame(pools[0], route.hops[0].pool)
    }

    @Test
    fun `bad inputs are refused`() {
        val pools: List<Pool> = listOf(cp("p", "x", "y", 1000, 1000))
        assertFailsWith<IllegalArgumentException> { search(pools, "x", "x", 100) }
        assertFailsWith<IllegalArgumentException> { search(pools, "x", "y", 0) }
        assertFailsWith<IllegalArgumentException> { search(pools, "x", "y", 100, hopLimit = 0) }
    }
}
