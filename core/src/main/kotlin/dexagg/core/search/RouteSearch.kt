package dexagg.core.search

import dexagg.core.market.Freshness
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Pool
import dexagg.core.market.QuoteResult
import dexagg.core.market.TokenId
import java.math.BigInteger
import java.time.Duration
import java.time.Instant

/** One hop of a route: the pool, the tokens, and the amounts (architecture.md 5.6). */
data class RouteHop(
    val pool: Pool,
    val tokenIn: TokenId,
    val tokenOut: TokenId,
    val amountIn: BigInteger,
    val amountOut: BigInteger,
)

/**
 * A found route (architecture.md 5.6).
 *
 * @property dataAge the largest age of the pools of the route at the time of the search (FR-6).
 */
data class Route(
    val hops: List<RouteHop>,
    val amountIn: BigInteger,
    val amountOut: BigInteger,
    val dataAge: Duration,
)

/** The outcome of a route search. The quote service maps these to outcomes 4 to 7 of architecture.md 5.7. */
sealed interface RouteSearchResult {
    /** The best route. */
    data class Found(
        val route: Route,
    ) : RouteSearchResult

    /** No path exists within the hop limit, counting every pool, fresh or not (outcome 4). */
    data object NoPath : RouteSearchResult

    /** Paths exist, but on every path some hop has no fresh pool (outcome 5). */
    data object NoFreshPath : RouteSearchResult

    /** Paths with fresh pools exist, but none can take the whole amount (outcome 6). */
    data object NotEnoughLiquidity : RouteSearchResult
}

/**
 * Finds the route with the most output (architecture.md 5.6, ADR-005).
 *
 * It checks every simple token path up to the hop limit. On each hop it takes the fresh pool with the
 * most output for the amount that arrives. Ties between pools of one hop go to the smaller pool address.
 * Ties between paths go to fewer hops, then to the pool addresses of the hops in text order.
 * Only pool outputs count: no network fee is an input. Amounts are whole numbers ([BigInteger]).
 * A hop that gives 0 cannot feed a next hop, so such a path cannot take the amount.
 * The class has no state and is safe to use from many threads.
 */
class RouteSearch {
    /**
     * Searches [snapshot] for the best route that turns [amount] of [input] into [output].
     *
     * [input] and [output] must differ, [amount] must be above 0, and [hopLimit] must be 1 or more.
     * A pool is fresh when its age at [now] is at most [freshnessLimit].
     */
    fun search(
        snapshot: MarketSnapshot,
        input: TokenId,
        output: TokenId,
        amount: BigInteger,
        hopLimit: Int,
        freshnessLimit: Duration,
        now: Instant,
    ): RouteSearchResult {
        require(input != output) { "Input and output token must differ." }
        require(amount.signum() > 0) { "amount must be above 0, not $amount." }
        require(hopLimit >= 1) { "hopLimit must be 1 or more, not $hopLimit." }

        if (!reachable(snapshot, input, output, hopLimit) { true }) return RouteSearchResult.NoPath
        val isFresh = { pool: Pool -> Freshness.isFresh(pool, now, freshnessLimit) }
        if (!reachable(snapshot, input, output, hopLimit, isFresh)) return RouteSearchResult.NoFreshPath

        val run = Run(snapshot, output, hopLimit, isFresh)
        run.extend(input, amount)
        val best = run.best ?: return RouteSearchResult.NotEnoughLiquidity
        val dataAge = checkNotNull(Freshness.dataAge(best.map { it.pool }, now)) { "A fresh pool has no data age." }
        return RouteSearchResult.Found(Route(best, amount, best.last().amountOut, dataAge))
    }

    /** True if a path of at most [hopLimit] hops exists over pools that pass [usable]. A shortest path is simple. */
    private fun reachable(
        snapshot: MarketSnapshot,
        input: TokenId,
        output: TokenId,
        hopLimit: Int,
        usable: (Pool) -> Boolean,
    ): Boolean {
        val seen = hashSetOf(input)
        var level = listOf(input)
        repeat(hopLimit) {
            val next = ArrayList<TokenId>()
            for (token in level) {
                for (pool in snapshot.poolsOf(token)) {
                    if (!usable(pool)) continue
                    val other = otherToken(pool, token)
                    if (other == output) return true
                    if (seen.add(other)) next.add(other)
                }
            }
            level = next
        }
        return false
    }

    private class Run(
        private val snapshot: MarketSnapshot,
        private val output: TokenId,
        private val hopLimit: Int,
        private val isFresh: (Pool) -> Boolean,
    ) {
        var best: List<RouteHop>? = null
        private val visited = HashSet<TokenId>()
        private val hops = ArrayList<RouteHop>()

        fun extend(
            current: TokenId,
            amountIn: BigInteger,
        ) {
            visited.add(current)
            if (hops.size == hopLimit - 1) {
                takeHop(current, output, amountIn)
            } else {
                val neighbours = LinkedHashSet<TokenId>()
                for (pool in snapshot.poolsOf(current)) neighbours.add(otherToken(pool, current))
                for (next in neighbours) {
                    if (next !in visited) takeHop(current, next, amountIn)
                }
            }
            visited.remove(current)
        }

        private fun takeHop(
            current: TokenId,
            next: TokenId,
            amountIn: BigInteger,
        ) {
            val hop = bestHop(current, next, amountIn) ?: return
            if (next == output) {
                hops.add(hop)
                consider(hops)
                hops.removeLast()
            } else if (hop.amountOut.signum() > 0) {
                hops.add(hop)
                extend(next, hop.amountOut)
                hops.removeLast()
            }
        }

        /** The fresh pool between the two tokens with the most output; ties go to the smaller address. */
        private fun bestHop(
            tokenIn: TokenId,
            tokenOut: TokenId,
            amountIn: BigInteger,
        ): RouteHop? {
            var bestPool: Pool? = null
            var bestOut: BigInteger? = null
            for (pool in snapshot.poolsBetween(tokenIn, tokenOut)) {
                if (!isFresh(pool)) continue
                val out = (pool.quote(tokenIn, amountIn) as? QuoteResult.Filled)?.amountOut ?: continue
                val current = bestOut
                if (current == null || out > current || (out == current && pool.id.address < bestPool!!.id.address)) {
                    bestPool = pool
                    bestOut = out
                }
            }
            return if (bestPool == null) null else RouteHop(bestPool, tokenIn, tokenOut, amountIn, bestOut!!)
        }

        private fun consider(candidate: List<RouteHop>) {
            val current = best
            if (current == null || isBetter(candidate, current)) best = candidate.toList()
        }

        private fun isBetter(
            candidate: List<RouteHop>,
            current: List<RouteHop>,
        ): Boolean {
            val byOutput = candidate.last().amountOut.compareTo(current.last().amountOut)
            if (byOutput != 0) return byOutput > 0
            if (candidate.size != current.size) return candidate.size < current.size
            for (i in candidate.indices) {
                val byAddress =
                    candidate[i]
                        .pool.id.address
                        .compareTo(current[i].pool.id.address)
                if (byAddress != 0) return byAddress < 0
            }
            return false
        }
    }

    private companion object {
        fun otherToken(
            pool: Pool,
            token: TokenId,
        ): TokenId = if (pool.tokenA == token) pool.tokenB else pool.tokenA
    }
}
