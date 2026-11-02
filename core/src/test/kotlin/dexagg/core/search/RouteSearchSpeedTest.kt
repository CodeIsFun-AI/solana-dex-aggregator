package dexagg.core.search

import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import java.math.BigInteger
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/** Architecture.md 5.6 rule 5: a 3-hop search on 10,000 pools and 3,000 tokens takes less than 300 ms. */
class RouteSearchSpeedTest {
    private val random = Random(41L)
    private val hubs = listOf(tid("hub0"), tid("hub1"))
    private val small = (0 until 2998).map { tid("s$it") }
    private val tokens = (hubs + small).associateWith { Token(it, it.address, 6) }

    private fun makePool(
        index: Int,
        a: TokenId,
        b: TokenId,
    ): Pool =
        ConstantProductTestPool(
            id = PoolId("test", "pool$index"),
            tokenA = a,
            tokenB = b,
            reserveA = BigInteger.valueOf(1_000_000L + random.nextInt(1_000_000)),
            reserveB = BigInteger.valueOf(1_000_000L + random.nextInt(1_000_000)),
            feeBps = 30,
            dataTime = NOW.minusSeconds(1),
        )

    private val snapshot: MarketSnapshot by lazy {
        val pools = ArrayList<Pool>()
        // Each hub is in 3,000 of the 10,000 pools (30 %); the other 4,000 pools are between small tokens.
        for (hub in hubs) repeat(3000) { pools.add(makePool(pools.size, hub, small[random.nextInt(small.size)])) }
        while (pools.size < 10_000) {
            val first = random.nextInt(small.size)
            val second = (first + 1 + random.nextInt(small.size - 1)) % small.size
            pools.add(makePool(pools.size, small[first], small[second]))
        }
        MarketSnapshot(pools, tokens)
    }

    private fun medianMillis(
        from: TokenId,
        to: TokenId,
    ): Double {
        val search = RouteSearch()
        val run = {
            val start = System.nanoTime()
            search.search(snapshot, from, to, BigInteger.valueOf(10_000), 3, LIMIT, NOW)
            (System.nanoTime() - start) / 1_000_000.0
        }
        repeat(5) { run() }
        val times = (0 until 10).map { run() }.sorted()
        println("RouteSearch speed $from to $to: median ${(times[4] + times[5]) / 2} ms, all $times")
        return (times[4] + times[5]) / 2
    }

    @Test
    fun `NFR-1 3-hop search between two hubs takes less than 300 ms`() {
        val median = medianMillis(hubs[0], hubs[1])
        assertTrue(median < 300, "median $median ms")
    }

    @Test
    fun `NFR-1 3-hop search between two small tokens takes less than 300 ms`() {
        val median = medianMillis(small[0], small[1])
        assertTrue(median < 300, "median $median ms")
    }
}
