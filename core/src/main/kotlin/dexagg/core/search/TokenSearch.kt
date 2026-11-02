package dexagg.core.search

import dexagg.core.market.ChainRules
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import java.util.Locale

/** The outcome of a token search (architecture.md 5.5). */
sealed interface TokenSearchResult {
    /** The tokens whose symbol equals the query, sorted by address; may be empty. */
    data class SymbolResult(
        val tokens: List<Token>,
    ) : TokenSearchResult

    /** The one token whose address equals the query. */
    data class AddressResult(
        val token: Token,
    ) : TokenSearchResult

    /** The query has the form of an address, but no token in the snapshot has it. */
    data object TokenNotFound : TokenSearchResult
}

/**
 * Finds tokens of a market snapshot by symbol or by address (architecture.md 5.5, FR-17).
 *
 * Only tokens in the snapshot can be found, so only tokens with at least one indexed pool.
 */
class TokenSearch(
    private val chainRules: ChainRules,
) {
    /**
     * Searches [snapshot] for [query], by the four steps of architecture.md 5.5.
     * The query is trimmed first.
     */
    fun search(
        snapshot: MarketSnapshot,
        query: String,
    ): TokenSearchResult {
        val text = query.trim()
        if (text.isEmpty() || text.codePointCount(0, text.length) > MAX_QUERY_LENGTH) {
            return TokenSearchResult.SymbolResult(emptyList())
        }
        val byAddress = findByAddress(snapshot, text)
        if (byAddress != null) {
            return TokenSearchResult.AddressResult(byAddress)
        }
        if (chainRules.looksLikeAddress(text)) {
            return TokenSearchResult.TokenNotFound
        }
        val wanted = text.lowercase(Locale.ROOT)
        val matches =
            snapshot.tokens
                .filter { it.id.chain == chainRules.chain }
                .filter { it.symbol.isNotEmpty() && it.symbol.lowercase(Locale.ROOT) == wanted }
                .sortedBy { it.id.address }
        return TokenSearchResult.SymbolResult(matches)
    }

    /** The token in [snapshot] with exactly this [address] (same case), or `null` when there is none. */
    fun findByAddress(
        snapshot: MarketSnapshot,
        address: String,
    ): Token? = snapshot.token(TokenId(chainRules.chain, address))

    private companion object {
        const val MAX_QUERY_LENGTH = 64
    }
}
