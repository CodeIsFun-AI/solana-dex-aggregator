package dexagg.core.market

import java.math.BigInteger

/** A token, named by its chain and its address on that chain (architecture.md 5.1). */
data class TokenId(
    val chain: String,
    val address: String,
) {
    override fun toString(): String = "$chain:$address"
}

/**
 * A token with its chain data (architecture.md 5.1).
 *
 * @property symbol the symbol from the chain data; empty when the chain data has none (PD-13).
 * @property decimals the number of decimal places, 0 to 255.
 */
data class Token(
    val id: TokenId,
    val symbol: String,
    val decimals: Int,
) {
    init {
        if (decimals !in MIN_DECIMALS..MAX_DECIMALS) {
            throw InvalidMarketDataException("Token $id has $decimals decimals; allowed: $MIN_DECIMALS to $MAX_DECIMALS.")
        }
    }

    private companion object {
        const val MIN_DECIMALS = 0
        const val MAX_DECIMALS = 255
    }
}

/** The rules of one chain that the core needs; the chain module gives them (architecture.md 5.1). */
interface ChainRules {
    /** The chain name, for example `solana`. */
    val chain: String

    /** The largest token amount, in the smallest unit, that a token on this chain can hold. */
    val maxTokenAmount: BigInteger

    /** True if [text] has the form of an address on this chain. */
    fun looksLikeAddress(text: String): Boolean
}
