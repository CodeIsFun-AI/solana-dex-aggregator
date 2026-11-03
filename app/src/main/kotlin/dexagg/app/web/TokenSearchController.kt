package dexagg.app.web

import com.fasterxml.jackson.annotation.JsonPropertyOrder
import dexagg.core.market.MarketStore
import dexagg.core.market.Token
import dexagg.core.search.TokenSearch
import dexagg.core.search.TokenSearchResult
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * `GET /api/v1/tokens?query={text}` (architecture.md 8.2, F-03): token search on the current market snapshot.
 *
 * `query` is optional text (8.1): a missing `query` gives an empty list; a `query` given more than once arrives as
 * one text, joined with `,` by Spring, and is checked as one text.
 */
@RestController
@RequestMapping("/api/v1")
class TokenSearchController(
    private val marketStore: MarketStore,
    private val tokenSearch: TokenSearch,
) {
    @GetMapping("/tokens")
    fun search(
        @RequestParam(name = "query", required = false) query: String?,
    ): ResponseEntity<*> {
        if (query == null) {
            return ResponseEntity.ok(TokenSearchResponse(emptyList()))
        }
        return when (val result = tokenSearch.search(marketStore.current(), query)) {
            is TokenSearchResult.SymbolResult -> ResponseEntity.ok(TokenSearchResponse(result.tokens.map { it.toResponse() }))
            is TokenSearchResult.AddressResult -> ResponseEntity.ok(TokenSearchResponse(listOf(result.token.toResponse())))
            TokenSearchResult.TokenNotFound -> ApiErrorCode.TOKEN_NOT_FOUND.toResponse()
        }
    }

    private fun Token.toResponse() = TokenResponse(mint = id.address, symbol = symbol, decimals = decimals)
}

/** The body of `GET /api/v1/tokens` (architecture.md 8.2). */
data class TokenSearchResponse(
    val tokens: List<TokenResponse>,
)

/** One token in the answer. `symbol` is `""` when the token has none (PD-13). There is no price (FX-5). */
@JsonPropertyOrder("mint", "symbol", "decimals")
data class TokenResponse(
    val mint: String,
    val symbol: String,
    val decimals: Int,
)
