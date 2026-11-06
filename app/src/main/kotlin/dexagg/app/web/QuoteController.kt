package dexagg.app.web

import com.fasterxml.jackson.annotation.JsonPropertyOrder
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import dexagg.core.quote.QuoteOutcome
import dexagg.core.quote.QuoteService
import dexagg.core.search.RouteHop
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigInteger

/**
 * `GET /api/v1/quote?inputMint={address}&outputMint={address}&amount={digits}` (architecture.md 8.3, F-04):
 * the best exact input quote of the current market snapshot. There is no exact output quote (FX-3).
 *
 * Every parameter is optional text (8.1). The `amount` text is checked here: 1 to 30 digits `0-9` only.
 * A bad or missing `amount` gives `AMOUNT_NOT_VALID`, never `REQUEST_NOT_VALID`. A missing mint gives
 * `TOKEN_NOT_FOUND`. Any other parameter, such as `swapMode`, is ignored.
 *
 * One answer comes from one snapshot (ADR-020): the whole body is built from the route and the snapshot
 * in [QuoteOutcome.Found]. This class never reads the market store.
 */
@RestController
@RequestMapping("/api/v1")
class QuoteController(
    private val quoteService: QuoteService,
) {
    @GetMapping("/quote")
    fun quote(
        @RequestParam(name = "inputMint", required = false) inputMint: String?,
        @RequestParam(name = "outputMint", required = false) outputMint: String?,
        @RequestParam(name = "amount", required = false) amount: String?,
    ): ResponseEntity<*> {
        val parsedAmount = parseAmount(amount) ?: return ApiErrorCode.AMOUNT_NOT_VALID.toResponse()
        return when (val outcome = quoteService.quote(inputMint.orEmpty(), outputMint.orEmpty(), parsedAmount)) {
            QuoteOutcome.AmountNotValid -> ApiErrorCode.AMOUNT_NOT_VALID.toResponse()
            QuoteOutcome.TokenNotFound -> ApiErrorCode.TOKEN_NOT_FOUND.toResponse()
            QuoteOutcome.SameToken -> ApiErrorCode.SAME_TOKEN.toResponse()
            QuoteOutcome.NoRouteFound -> ApiErrorCode.NO_ROUTE_FOUND.toResponse()
            QuoteOutcome.DataTooOld -> ApiErrorCode.DATA_TOO_OLD.toResponse()
            QuoteOutcome.NotEnoughLiquidity -> ApiErrorCode.NOT_ENOUGH_LIQUIDITY.toResponse()
            is QuoteOutcome.Found -> ResponseEntity.ok(outcome.toResponse())
        }
    }

    /** The amount text of 8.3: 1 to 30 digits `0-9`. `null` when the text is missing or has another form. */
    private fun parseAmount(text: String?): BigInteger? = if (text != null && AMOUNT_TEXT.matches(text)) BigInteger(text) else null

    private fun QuoteOutcome.Found.toResponse(): QuoteResponse {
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

    private companion object {
        val AMOUNT_TEXT = Regex("[0-9]{1,30}")
    }
}

/** The body of a successful `GET /api/v1/quote` (architecture.md 8.3). There is no price (FX-5). */
@JsonPropertyOrder("inputToken", "outputToken", "inAmount", "outAmount", "dataAgeMs", "route")
data class QuoteResponse(
    val inputToken: TokenResponse,
    val outputToken: TokenResponse,
    val inAmount: String,
    val outAmount: String,
    val dataAgeMs: Long,
    val route: List<QuoteRouteHopResponse>,
)

/** One hop of the route: the DEX, the pool, and the tokens and amounts of the hop. */
@JsonPropertyOrder("dex", "pool", "input", "output", "inAmount", "outAmount")
data class QuoteRouteHopResponse(
    val dex: String,
    val pool: String,
    val input: TokenResponse,
    val output: TokenResponse,
    val inAmount: String,
    val outAmount: String,
)
