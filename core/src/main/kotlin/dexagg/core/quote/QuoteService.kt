package dexagg.core.quote

import dexagg.core.market.ChainRules
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.search.Route
import dexagg.core.search.RouteSearch
import dexagg.core.search.RouteSearchResult
import dexagg.core.search.TokenSearch
import java.math.BigInteger
import java.time.Clock
import java.time.Duration

/** The outcome of a quote (architecture.md 5.7). */
sealed interface QuoteOutcome {
    /** The amount is 0 or less, or above the largest amount of the chain (check 1). */
    data object AmountNotValid : QuoteOutcome

    /** The input or the output token is not in the snapshot (check 2). */
    data object TokenNotFound : QuoteOutcome

    /** The input and the output token are the same (check 3). */
    data object SameToken : QuoteOutcome

    /** No path exists within the hop limit, fresh or not (check 4). */
    data object NoRouteFound : QuoteOutcome

    /** Paths exist, but on every path some hop has no fresh pool (check 5). */
    data object DataTooOld : QuoteOutcome

    /** Paths with fresh pools exist, but none can take the whole amount (check 6). */
    data object NotEnoughLiquidity : QuoteOutcome

    /**
     * The best [route] (check 7), and the [snapshot] the quote read (ADR-020).
     *
     * Code that turns this into an answer takes the token records from [snapshot], never from a
     * later read of the market store. The snapshot is immutable.
     */
    data class Found(
        val route: Route,
        val snapshot: MarketSnapshot,
    ) : QuoteOutcome
}

/**
 * Gives the best exact input quote (architecture.md 5.7). There is no other quote kind (FX-3).
 *
 * It reads the market snapshot once per quote and returns the first outcome that applies, in the order of 5.7.
 * The class has no state and is safe to use from many threads.
 */
class QuoteService(
    private val hopLimit: Int,
    private val freshnessLimit: Duration,
    private val chainRules: ChainRules,
    private val marketStore: MarketStore,
    private val clock: Clock,
    private val tokenSearch: TokenSearch = TokenSearch(chainRules),
    private val routeSearch: RouteSearch = RouteSearch(),
) {
    init {
        require(hopLimit >= 1) { "hopLimit must be 1 or more, not $hopLimit." }
    }

    /** Quotes an exact input swap of [amount] (smallest unit) from the token at [inputAddress] to the one at [outputAddress]. */
    fun quote(
        inputAddress: String,
        outputAddress: String,
        amount: BigInteger,
    ): QuoteOutcome {
        if (amount.signum() <= 0 || amount > chainRules.maxTokenAmount) return QuoteOutcome.AmountNotValid
        val snapshot = marketStore.current()
        val input = tokenSearch.findByAddress(snapshot, inputAddress)
        val output = tokenSearch.findByAddress(snapshot, outputAddress)
        if (input == null || output == null) return QuoteOutcome.TokenNotFound
        if (input.id == output.id) return QuoteOutcome.SameToken
        return when (
            val result = routeSearch.search(snapshot, input.id, output.id, amount, hopLimit, freshnessLimit, clock.instant())
        ) {
            RouteSearchResult.NoPath -> QuoteOutcome.NoRouteFound
            RouteSearchResult.NoFreshPath -> QuoteOutcome.DataTooOld
            RouteSearchResult.NotEnoughLiquidity -> QuoteOutcome.NotEnoughLiquidity
            is RouteSearchResult.Found -> QuoteOutcome.Found(result.route, snapshot)
        }
    }
}
