package dexagg.core.market

/**
 * An immutable set of indexed pools and their tokens (architecture.md 5.3).
 *
 * Every token of every pool must be in [tokens]; a missing one throws [InvalidMarketDataException].
 * A token of [tokens] with no pool is left out, so the snapshot holds only tokens with a pool (FR-17).
 * Each pool must have two different tokens and its own id.
 */
class MarketSnapshot(
    pools: List<Pool>,
    tokens: Map<TokenId, Token>,
) {
    /** All pools, in the order they were given. */
    val pools: List<Pool> = pools.toList()

    private val poolsByToken: Map<TokenId, List<Pool>>
    private val poolsByPair: Map<TokenId, Map<TokenId, List<Pool>>>
    private val tokensById: Map<TokenId, Token>

    init {
        for ((tokenId, token) in tokens) {
            if (token.id != tokenId) {
                throw InvalidMarketDataException("Token map key $tokenId does not match the token id ${token.id}.")
            }
        }
        val byToken = HashMap<TokenId, MutableList<Pool>>()
        val byPair = HashMap<TokenId, HashMap<TokenId, MutableList<Pool>>>()
        val poolIds = HashSet<PoolId>(this.pools.size * 2)
        for (pool in this.pools) {
            if (!poolIds.add(pool.id)) {
                throw InvalidMarketDataException("Pool ${pool.id} is given more than once.")
            }
            if (pool.tokenA == pool.tokenB) {
                throw InvalidMarketDataException("Pool ${pool.id} has the same token ${pool.tokenA} on both sides.")
            }
            for (tokenId in listOf(pool.tokenA, pool.tokenB)) {
                if (tokenId !in tokens) {
                    throw InvalidMarketDataException("Pool ${pool.id} has the token $tokenId, which is not in the token map.")
                }
                byToken.getOrPut(tokenId) { ArrayList() }.add(pool)
            }
            byPair.getOrPut(pool.tokenA) { HashMap() }.getOrPut(pool.tokenB) { ArrayList() }.add(pool)
            byPair.getOrPut(pool.tokenB) { HashMap() }.getOrPut(pool.tokenA) { ArrayList() }.add(pool)
        }
        poolsByToken = byToken
        poolsByPair = byPair
        tokensById = byToken.keys.associateWith { tokens.getValue(it) }
    }

    /** All tokens that have at least one pool. */
    val tokens: Collection<Token> get() = tokensById.values

    /** The token with this id (chain and address), or `null` if the snapshot has no pool of it. */
    fun token(id: TokenId): Token? = tokensById[id]

    /** The pools that hold this token; empty if none. */
    fun poolsOf(token: TokenId): List<Pool> = poolsByToken[token] ?: emptyList()

    /** The pools between these two tokens, in either token order; empty if none. */
    fun poolsBetween(
        first: TokenId,
        second: TokenId,
    ): List<Pool> = poolsByPair[first]?.get(second) ?: emptyList()

    companion object {
        /** A snapshot with no pool and no token. */
        val EMPTY: MarketSnapshot = MarketSnapshot(emptyList(), emptyMap())
    }
}
