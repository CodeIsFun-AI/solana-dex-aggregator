package dexagg.solana.dex.raydium.cpmm

import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import java.math.BigInteger

/** Which token the creator fee is taken in (`CreatorFeeOn` of the program). */
enum class CreatorFeeOn {
    /** Both tokens: the fee is taken from the input token. */
    BOTH_TOKEN,

    /** Only token 0: from the input when token 0 goes in, else from the output. */
    ONLY_TOKEN_0,

    /** Only token 1: from the input when token 1 goes in, else from the output. */
    ONLY_TOKEN_1,
}

/**
 * "Swap base input" of `raydium-io/raydium-cp-swap` (`CurveCalculator::swap_base_input`). Mint A is token 0.
 * Reserves are the vault amounts minus the fees owed (protocol, fund, creator). Rates are in 1/1,000,000.
 * The trade fee is rounded up, the output is rounded down; the creator fee is rounded up. A constant-product pool
 * takes any amount, so the result is never "not enough liquidity".
 */
class RaydiumCpmmMath(
    private val reserve0: BigInteger,
    private val reserve1: BigInteger,
    private val tradeFeeRate: BigInteger,
    creatorFeeRate: BigInteger,
    private val creatorFeeOn: CreatorFeeOn,
    enableCreatorFee: Boolean,
) : DexMath {
    private val creatorFeeRate: BigInteger = if (enableCreatorFee) creatorFeeRate else BigInteger.ZERO

    init {
        require(reserve0.signum() > 0 && reserve1.signum() > 0) { "Reserves must be above 0." }
        require(tradeFeeRate.signum() >= 0 && creatorFeeRate.signum() >= 0) { "Fee rates must not be negative." }
        require(tradeFeeRate + this.creatorFeeRate <= DENOMINATOR) { "The fees must not be above 100 %." }
    }

    override fun swap(
        netAmountIn: BigInteger,
        aToB: Boolean,
    ): DexMathResult {
        val creatorFeeOnInput =
            when (creatorFeeOn) {
                CreatorFeeOn.BOTH_TOKEN -> true
                CreatorFeeOn.ONLY_TOKEN_0 -> aToB
                CreatorFeeOn.ONLY_TOKEN_1 -> !aToB
            }
        val reserveIn = if (aToB) reserve0 else reserve1
        val reserveOut = if (aToB) reserve1 else reserve0
        val inputLessFees =
            if (creatorFeeOnInput) {
                netAmountIn - ceilFee(netAmountIn, tradeFeeRate + creatorFeeRate)
            } else {
                netAmountIn - ceilFee(netAmountIn, tradeFeeRate)
            }
        val swapped = inputLessFees * reserveOut / (reserveIn + inputLessFees)
        val out = if (creatorFeeOnInput) swapped else swapped - ceilFee(swapped, creatorFeeRate)
        return DexMathResult.Gross(out)
    }

    private fun ceilFee(
        amount: BigInteger,
        rate: BigInteger,
    ): BigInteger = (amount * rate + DENOMINATOR - BigInteger.ONE) / DENOMINATOR

    private companion object {
        val DENOMINATOR: BigInteger = BigInteger.valueOf(1_000_000)
    }
}
