package dexagg.solana.dex.pool

import java.math.BigInteger

/** The result of [DexMath.swap]. */
sealed interface DexMathResult {
    /** The pool can take the amount and gives [grossOut], before the output transfer fee. */
    data class Gross(
        val grossOut: BigInteger,
    ) : DexMathResult

    /** The pool data cannot take the whole amount (PD-15). */
    data object NotEnoughLiquidity : DexMathResult
}

/**
 * The swap math of one DEX pool (architecture.md 6.3, step 2). Each DEX gives one.
 *
 * It gets the amount after the input transfer fee and must not take a transfer fee again. Implementations are
 * immutable and safe for many threads.
 */
interface DexMath {
    /** The gross output for [netAmountIn] (above 0): from mint A to mint B if [aToB], else from B to A. */
    fun swap(
        netAmountIn: BigInteger,
        aToB: Boolean,
    ): DexMathResult
}
