package dexagg.core.market

import java.math.BigInteger
import java.time.Instant

/** A pool, named by its chain and its address on that chain. */
data class PoolId(
    val chain: String,
    val address: String,
) {
    override fun toString(): String = "$chain:$address"
}

/**
 * A chain-neutral pool between two tokens (architecture.md 5.2).
 *
 * Implementations are immutable and safe to use from many threads at once.
 */
interface Pool {
    /** Chain name and pool address. */
    val id: PoolId

    /** DEX display name, for example `Raydium CLMM`. */
    val dex: String

    /** The first token of the pool. */
    val tokenA: TokenId

    /** The second token of the pool. */
    val tokenB: TokenId

    /** When the pool data was read from the chain (architecture.md 5.4); `null` if the pool has no live data. */
    val dataTime: Instant?

    /**
     * Gives the output for an exact input amount, after every pool fee and every token transfer fee.
     *
     * [input] is [tokenA] or [tokenB], and [amountIn] is above 0. Uses only data inside the object: no I/O,
     * no clock, no shared changing state. Returns [QuoteResult.NotEnoughLiquidity] if [dataTime] is `null`.
     */
    fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult
}

/** The result of [Pool.quote]. */
sealed interface QuoteResult {
    /** The amount the next holder really gets (PD-11). Can be 0 for a tiny input. */
    data class Filled(
        val amountOut: BigInteger,
    ) : QuoteResult

    /** The pool data cannot take the whole input amount (PD-15). */
    data object NotEnoughLiquidity : QuoteResult
}
