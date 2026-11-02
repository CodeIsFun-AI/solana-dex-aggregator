package dexagg.core.search

import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Pool
import dexagg.core.market.PoolId
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import java.math.BigInteger
import java.time.Duration
import java.time.Instant

internal val NOW: Instant = Instant.parse("2026-11-02T12:00:00Z")
internal val LIMIT: Duration = Duration.ofSeconds(10)

internal fun tid(address: String): TokenId = TokenId("test", address)

internal fun cp(
    address: String,
    a: String,
    b: String,
    reserveA: Long,
    reserveB: Long,
    feeBps: Int = 0,
    ageSeconds: Long? = 1,
    maxAmountIn: Long? = null,
): ConstantProductTestPool =
    ConstantProductTestPool(
        id = PoolId("test", address),
        tokenA = tid(a),
        tokenB = tid(b),
        reserveA = BigInteger.valueOf(reserveA),
        reserveB = BigInteger.valueOf(reserveB),
        feeBps = feeBps,
        dataTime = ageSeconds?.let { NOW.minusSeconds(it) },
        maxAmountIn = maxAmountIn?.let { BigInteger.valueOf(it) },
    )

internal fun snapshotOf(pools: List<Pool>): MarketSnapshot {
    val tokens = HashMap<TokenId, Token>()
    for (pool in pools) {
        for (id in listOf(pool.tokenA, pool.tokenB)) tokens[id] = Token(id, id.address.uppercase(), 6)
    }
    return MarketSnapshot(pools, tokens)
}

internal fun search(
    pools: List<Pool>,
    from: String,
    to: String,
    amount: Long,
    hopLimit: Int = 3,
): RouteSearchResult = RouteSearch().search(snapshotOf(pools), tid(from), tid(to), BigInteger.valueOf(amount), hopLimit, LIMIT, NOW)

internal fun RouteSearchResult.route(): Route = (this as RouteSearchResult.Found).route
