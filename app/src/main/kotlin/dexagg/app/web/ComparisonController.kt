package dexagg.app.web

import com.fasterxml.jackson.annotation.JsonPropertyOrder
import dexagg.app.compare.ComparisonOutcome
import dexagg.app.compare.ComparisonService
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.quote.QuoteOutcome
import dexagg.core.search.TokenSearch
import dexagg.jupiter.JupiterResult
import dexagg.jupiter.NotAvailable
import dexagg.jupiter.Quote
import dexagg.jupiter.RouteStep
import dexagg.jupiter.fr1DexesOnlyApplied
import dexagg.jupiter.noSplitRoutesApplied
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * `GET /api/v1/compare?inputMint={address}&outputMint={address}&amount={digits}` (architecture.md 8.5.3,
 * SOLANADEXA-15): our quote next to Jupiter's, with the difference in percent.
 *
 * Every parameter is optional text (8.1), the same ones and checks as 8.3. The comparison service makes the
 * amount text check and the two quote checks before Jupiter is asked (PD-27). An amount or same-token refusal
 * is a 400 answer with our error only; every other case is a 200 comparison body.
 *
 * The API gives no quick-search line (PD-23) and no pass or fail verdict (AC 4). Nothing is logged per
 * comparison (CN-12).
 */
@RestController
@RequestMapping("/api/v1")
class ComparisonController(
    private val comparisonService: ComparisonService,
    private val marketStore: MarketStore,
    private val tokenSearch: TokenSearch,
) {
    @GetMapping("/compare")
    fun compare(
        @RequestParam(name = "inputMint", required = false) inputMint: String?,
        @RequestParam(name = "outputMint", required = false) outputMint: String?,
        @RequestParam(name = "amount", required = false) amount: String?,
    ): ResponseEntity<*> =
        when (val outcome = comparisonService.compare(inputMint, outputMint, amount)) {
            ComparisonOutcome.AmountNotValid -> ApiErrorCode.AMOUNT_NOT_VALID.toResponse()
            ComparisonOutcome.SameToken -> ApiErrorCode.SAME_TOKEN.toResponse()
            is ComparisonOutcome.Compared -> ResponseEntity.ok(outcome.toResponse())
        }

    private fun ComparisonOutcome.Compared.toResponse(): ComparisonResponse {
        val snapshot = marketStore.current()
        return ComparisonResponse(
            ours = ours.toOursResponse(),
            jupiter = jupiter.toJupiterResponse(snapshot),
            difference = difference,
        )
    }

    /** `ours`: exactly one of `quote` and `error` is not `null` (8.5.3). */
    private fun QuoteOutcome.toOursResponse(): ComparisonOursResponse =
        if (this is QuoteOutcome.Found) {
            ComparisonOursResponse(quote = toQuoteResponse(), error = null)
        } else {
            ComparisonOursResponse(quote = null, error = toApiError())
        }

    /** Jupiter's part: always named "Jupiter Metis" (PD-22); not available gives no route, amounts, or limits. */
    private fun JupiterResult.toJupiterResponse(snapshot: MarketSnapshot): ComparisonJupiterResponse =
        when (this) {
            NotAvailable -> {
                ComparisonJupiterResponse(
                    available = false,
                    message = JUPITER_NOT_AVAILABLE_MESSAGE,
                    inAmount = null,
                    outAmount = null,
                    route = null,
                    limits = null,
                )
            }

            is Quote -> {
                ComparisonJupiterResponse(
                    available = true,
                    message = null,
                    inAmount = inAmount.toString(),
                    outAmount = outAmount.toString(),
                    route = steps.map { it.toResponse(snapshot) },
                    limits =
                        ComparisonLimitsResponse(
                            fr1DexesOnly = fr1DexesOnlyApplied().toLimitText(),
                            noSplitRoutes = noSplitRoutesApplied().toLimitText(),
                        ),
                )
            }
        }

    private fun RouteStep.toResponse(snapshot: MarketSnapshot): ComparisonJupiterHopResponse =
        ComparisonJupiterHopResponse(
            dex = label,
            pool = pool,
            input = snapshot.toRouteToken(inputMint),
            output = snapshot.toRouteToken(outputMint),
            inAmount = inAmount.toString(),
            outAmount = outAmount.toString(),
            bps = bps,
        )

    /**
     * A token of Jupiter's route by address (5.5), from the current snapshot. A mint we do not know gives an
     * empty symbol and `decimals: null`; Jupiter may route through a token we do not index.
     */
    private fun MarketSnapshot.toRouteToken(mint: String): ComparisonTokenResponse {
        val token = tokenSearch.findByAddress(this, mint)
        return if (token == null) {
            ComparisonTokenResponse(mint = mint, symbol = "", decimals = null)
        } else {
            ComparisonTokenResponse(mint = token.id.address, symbol = token.symbol, decimals = token.decimals)
        }
    }

    private fun Boolean.toLimitText(): String = if (this) LIMIT_APPLIED else LIMIT_NOT_APPLIED

    private companion object {
        const val JUPITER_NOT_AVAILABLE_MESSAGE = "Jupiter quote not available."
        const val LIMIT_APPLIED = "APPLIED"
        const val LIMIT_NOT_APPLIED = "NOT_APPLIED"
    }
}

/** The body of `GET /api/v1/compare` (architecture.md 8.5.3). There is no quick-search line and no verdict. */
@JsonPropertyOrder("ours", "jupiter", "difference")
data class ComparisonResponse(
    val ours: ComparisonOursResponse,
    val jupiter: ComparisonJupiterResponse,
    val difference: String?,
)

/** Our side: exactly one of [quote] and [error] is not `null`. */
@JsonPropertyOrder("quote", "error")
data class ComparisonOursResponse(
    val quote: QuoteResponse?,
    val error: ApiError?,
)

/** Jupiter's side, named "Jupiter Metis" (PD-22). A not-available answer has no amounts, route, or limits. */
@JsonPropertyOrder("name", "available", "message", "inAmount", "outAmount", "route", "limits")
data class ComparisonJupiterResponse(
    val name: String = "Jupiter Metis",
    val available: Boolean,
    val message: String?,
    val inAmount: String?,
    val outAmount: String?,
    val route: List<ComparisonJupiterHopResponse>?,
    val limits: ComparisonLimitsResponse?,
)

/** One hop of Jupiter's route, in Jupiter's order; [bps] is the share of the step's input. */
@JsonPropertyOrder("dex", "pool", "input", "output", "inAmount", "outAmount", "bps")
data class ComparisonJupiterHopResponse(
    val dex: String,
    val pool: String,
    val input: ComparisonTokenResponse,
    val output: ComparisonTokenResponse,
    val inAmount: String,
    val outAmount: String,
    val bps: Int,
)

/** A token of Jupiter's route. `symbol` is `""` and `decimals` is `null` when we do not know the mint (8.5.3). */
@JsonPropertyOrder("mint", "symbol", "decimals")
data class ComparisonTokenResponse(
    val mint: String,
    val symbol: String,
    val decimals: Int?,
)

/** The two limits of PD-24: `"APPLIED"` or `"NOT_APPLIED"` (8.5.1 route checks). */
@JsonPropertyOrder("fr1DexesOnly", "noSplitRoutes")
data class ComparisonLimitsResponse(
    val fr1DexesOnly: String,
    val noSplitRoutes: String,
)
