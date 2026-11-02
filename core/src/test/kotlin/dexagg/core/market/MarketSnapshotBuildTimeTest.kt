package dexagg.core.market

import java.math.BigInteger
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** architecture.md 5.3: a snapshot of 10,000 pools builds in less than 100 ms. */
class MarketSnapshotBuildTimeTest {
    @Test
    fun `snapshot of 10,000 pools and 3,000 tokens builds in less than 100 ms (median of 10 runs after 5 warm-up runs)`() {
        val tokenCount = 3_000
        val poolCount = 10_000
        val tokens = (0 until tokenCount).map { Token(TokenId("test", "token-$it"), "T$it", 6) }
        val dataTime = Instant.parse("2026-11-02T10:00:00Z")
        val random = java.util.Random(35)
        val pools =
            (0 until poolCount).map { index ->
                val first = random.nextInt(tokenCount)
                var second = random.nextInt(tokenCount - 1)
                if (second >= first) second++
                ConstantProductTestPool(
                    id = PoolId("test", "pool-$index"),
                    tokenA = tokens[first].id,
                    tokenB = tokens[second].id,
                    reserveA = BigInteger.valueOf(1_000_000L + index),
                    reserveB = BigInteger.valueOf(2_000_000L + index),
                    feeBps = 25,
                    dataTime = dataTime,
                )
            }
        val tokenMap = tokens.associateBy { it.id }

        repeat(5) { MarketSnapshot(pools, tokenMap) }
        val runsInNanos =
            (1..10).map {
                val start = System.nanoTime()
                val snapshot = MarketSnapshot(pools, tokenMap)
                val took = System.nanoTime() - start
                assertEquals(poolCount, snapshot.pools.size)
                took
            }
        val medianMillis = runsInNanos.sorted().let { (it[4] + it[5]) / 2 } / 1_000_000.0
        println("MarketSnapshot build of $poolCount pools and $tokenCount tokens: median $medianMillis ms")
        assertTrue(medianMillis < 100.0, "Median build time $medianMillis ms is not below 100 ms.")
    }
}
