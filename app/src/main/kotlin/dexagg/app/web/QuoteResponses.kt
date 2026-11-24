package dexagg.app.web

import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import dexagg.core.quote.QuoteOutcome
import dexagg.core.search.RouteHop

/**
 * The success body of architecture.md 8.3 for a found quote.
 *
 * One answer comes from one snapshot (ADR-020): the whole body is built from the route and the snapshot in
 * [QuoteOutcome.Found]. The market store is never read here.
 */
internal fun QuoteOutcome.Found.toQuoteResponse(): QuoteResponse {
    val input = snapshot.tokenOrFail(route.hops.first().tokenIn)
    val output = snapshot.tokenOrFail(route.hops.last().tokenOut)
    return QuoteResponse(
        inputToken = input.toTokenResponse(),
        outputToken = output.toTokenResponse(),
        inAmount = route.amountIn.toString(),
        outAmount = route.amountOut.toString(),
        dataAgeMs = route.dataAge.toMillis(),
        route = route.hops.map { it.toResponse(snapshot) },
    )
}

private fun RouteHop.toResponse(snapshot: MarketSnapshot): QuoteRouteHopResponse =
    QuoteRouteHopResponse(
        dex = pool.dex,
        pool = pool.id.address,
        input = snapshot.tokenOrFail(tokenIn).toTokenResponse(),
        output = snapshot.tokenOrFail(tokenOut).toTokenResponse(),
        inAmount = amountIn.toString(),
        outAmount = amountOut.toString(),
    )

/**
 * A token of the quoted route must be in the snapshot the quote came from. A missing one is a bug,
 * so it goes up as an unexpected error (`INTERNAL_ERROR`).
 */
private fun MarketSnapshot.tokenOrFail(id: TokenId): Token =
    token(id) ?: throw IllegalStateException("Token $id is in the quoted route but not in the market snapshot.")

private fun Token.toTokenResponse(): TokenResponse = TokenResponse(mint = id.address, symbol = symbol, decimals = decimals)

/** The error of an outcome that is not [QuoteOutcome.Found], in the form of architecture.md 8.1; `null` for `Found`. */
internal fun QuoteOutcome.toApiError(): ApiError? =
    when (this) {
        QuoteOutcome.AmountNotValid -> ApiErrorCode.AMOUNT_NOT_VALID
        QuoteOutcome.TokenNotFound -> ApiErrorCode.TOKEN_NOT_FOUND
        QuoteOutcome.SameToken -> ApiErrorCode.SAME_TOKEN
        QuoteOutcome.NoRouteFound -> ApiErrorCode.NO_ROUTE_FOUND
        QuoteOutcome.DataTooOld -> ApiErrorCode.DATA_TOO_OLD
        QuoteOutcome.NotEnoughLiquidity -> ApiErrorCode.NOT_ENOUGH_LIQUIDITY
        is QuoteOutcome.Found -> null
    }?.let { code -> ApiError(code = code.name, message = code.message) }
