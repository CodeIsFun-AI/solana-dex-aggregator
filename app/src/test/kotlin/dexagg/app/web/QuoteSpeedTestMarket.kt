package dexagg.app.web

import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.PoolId
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import java.math.BigInteger
import java.time.Instant
import kotlin.random.Random

/**
 * The made-up market of the quote speed test (SOLANADEXA-73, architecture.md 5.6 point 5).
 *
 * It has 10,000 constant-product pools and 3,000 tokens. Each of the 2 hub tokens is in 30 % of
 * the pools (3,000 pools each). One big token is in 500 pools, and the other pools join small
 * tokens. Every pool has the same fixed data time, so every pool is fresh.
 *
 * The pools are made with [SEED], so two builds with the same [dataTime] give the same market.
 */
internal object QuoteSpeedTestMarket {
    /** The fixed seed of the pools and the reserves (SOLANADEXA-73 technical criterion). */
    const val SEED = 20261108L

    const val POOL_COUNT = 10_000
    const val TOKEN_COUNT = 3_000

    private const val HUB_POOLS = 3_000
    private const val BIG_POOLS = 500
    private const val SMALL_POOLS = POOL_COUNT - HUB_POOLS - HUB_POOLS - BIG_POOLS
    private const val FEE_BPS = 30

    private const val HUB_A_INDEX = 0
    private const val HUB_B_INDEX = 1
    private const val BIG_INDEX = 2
    private const val FIRST_SMALL_INDEX = 3
    private val SMALL_INDEXES = FIRST_SMALL_INDEX until TOKEN_COUNT

    val hubA: TokenId = tokenId(HUB_A_INDEX)
    val hubB: TokenId = tokenId(HUB_B_INDEX)
    val big: TokenId = tokenId(BIG_INDEX)

    /** Three small tokens that a hub reaches directly (pairs 5 to 7 of the speed test). */
    val hubSmallA: TokenId = tokenId(100)
    val hubSmallB: TokenId = tokenId(200)
    val hubSmallC: TokenId = tokenId(300)

    /** Three small-token pairs with no direct pool (pairs 8 to 10 of the speed test). */
    val smallPairA: Pair<TokenId, TokenId> = tokenId(400) to tokenId(500)
    val smallPairB: Pair<TokenId, TokenId> = tokenId(600) to tokenId(700)
    val smallPairC: Pair<TokenId, TokenId> = tokenId(800) to tokenId(900)

    /**
     * The 10 token pairs of the speed test, in the order of the task: 4 hub-hub-like pairs
     * (hub to hub in both directions, hub to the big token in both directions), 3 hub to small
     * pairs, and 3 small to small pairs with no direct pool.
     */
    val pairs: List<Pair<TokenId, TokenId>> =
        listOf(
            hubA to hubB,
            hubB to hubA,
            hubA to big,
            big to hubA,
            hubA to hubSmallA,
            hubB to hubSmallB,
            hubA to hubSmallC,
            smallPairA,
            smallPairB,
            smallPairC,
        )

    /** The 3 input sizes of each pair, in the smallest unit. */
    val amounts: List<BigInteger> =
        listOf(
            BigInteger.valueOf(1_000_000L),
            BigInteger.valueOf(10_000_000L),
            BigInteger.valueOf(100_000_000L),
        )

    /** Builds the market; every pool has [dataTime] as its data time. */
    fun build(dataTime: Instant): MarketSnapshot {
        val tokens = (0 until TOKEN_COUNT).associate { index -> tokenId(index) to token(index) }
        val random = Random(SEED)
        val pools = ArrayList<ConstantProductTestPool>(POOL_COUNT)

        // 3,000 pools of hub A and 3,000 pools of hub B, each against small tokens. The two ranges
        // are shifted, so many small tokens hold a pool with both hubs and hub-to-hub paths exist.
        repeat(HUB_POOLS) { index ->
            pools += pool(pools.size, HUB_A_INDEX, smallIndex(index), random, dataTime)
        }
        repeat(HUB_POOLS) { index ->
            pools += pool(pools.size, HUB_B_INDEX, smallIndex(index + 1_500), random, dataTime)
        }

        // 500 pools of the big token against small tokens.
        repeat(BIG_POOLS) { index ->
            pools += pool(pools.size, BIG_INDEX, smallIndex(index * 7 + 3), random, dataTime)
        }

        // The other pools join two small tokens. The three small pairs of the speed test must have
        // no direct pool, so they are left out here.
        val excluded = setOf(indexPairKey(400, 500), indexPairKey(600, 700), indexPairKey(800, 900))
        while (pools.size < POOL_COUNT) {
            val first = smallIndex(random.nextInt(SMALL_INDEXES.count()))
            val second = smallIndex(random.nextInt(SMALL_INDEXES.count()))
            if (first == second || indexPairKey(first, second) in excluded) continue
            pools += pool(pools.size, first, second, random, dataTime)
        }
        return MarketSnapshot(pools, tokens)
    }

    private fun smallIndex(offset: Int): Int = FIRST_SMALL_INDEX + Math.floorMod(offset, SMALL_INDEXES.count())

    private fun indexPairKey(
        first: Int,
        second: Int,
    ): Pair<Int, Int> = if (first <= second) first to second else second to first

    private fun pool(
        number: Int,
        first: Int,
        second: Int,
        random: Random,
        dataTime: Instant,
    ): ConstantProductTestPool =
        ConstantProductTestPool(
            id = PoolId("solana", "speed-pool-%05d".format(number)),
            tokenA = tokenId(first),
            tokenB = tokenId(second),
            reserveA = reserve(random),
            reserveB = reserve(random),
            feeBps = FEE_BPS,
            dataTime = dataTime,
            dex = "Speed Test CP",
        )

    private fun reserve(random: Random): BigInteger = BigInteger.valueOf(random.nextLong(1_000_000_000L, 1_000_000_000_000L))

    private fun tokenId(index: Int): TokenId = TokenId("solana", "SpeedToken%04d".format(index))

    private fun token(index: Int): Token {
        val decimals = if (index == BIG_INDEX) 9 else 6
        return Token(tokenId(index), "SPD$index", decimals)
    }
}
