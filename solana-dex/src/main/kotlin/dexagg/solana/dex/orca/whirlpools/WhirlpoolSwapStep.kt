package dexagg.solana.dex.orca.whirlpools

import java.math.BigInteger

/** One step of the swap: the amounts, the price at its end, and the fee. All amounts are whole numbers (u64). */
internal data class WhirlpoolSwapStep(
    val amountIn: BigInteger,
    val amountOut: BigInteger,
    val nextPrice: BigInteger,
    val feeAmount: BigInteger,
)

/**
 * The swap step math of `orca-so/whirlpools` for an exact input (`math/swap_math.rs` and `math/token_math.rs`), with
 * the same rounding. Where the program returns an error, a function here returns `null`.
 */
internal object WhirlpoolSwapMath {
    val U64_MAX: BigInteger = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
    val U128_MAX: BigInteger = BigInteger.ONE.shiftLeft(128) - BigInteger.ONE
    private val U256_LIMIT: BigInteger = BigInteger.ONE.shiftLeft(256)
    private val Q64_MASK: BigInteger = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
    private val FEE_RATE_MUL_VALUE: BigInteger = BigInteger.valueOf(1_000_000)

    /** An amount delta: a value that fits in 64 bits, or "exceeds the maximum" (the program's `ExceedsMax`). */
    private sealed interface Delta {
        data class Valid(
            val value: BigInteger,
        ) : Delta

        data object Exceeds : Delta
    }

    /**
     * `compute_swap` for an exact input: [amountRemaining] (u64), [feeRate] in parts per million, the liquidity, the
     * current and target square root prices. [aToB] is true if the price goes down. `null` where the program fails.
     */
    fun computeSwap(
        amountRemaining: BigInteger,
        feeRate: Long,
        liquidity: BigInteger,
        sqrtPriceCurrent: BigInteger,
        sqrtPriceTarget: BigInteger,
        aToB: Boolean,
    ): WhirlpoolSwapStep? {
        val rate = BigInteger.valueOf(feeRate)
        if (feeRate < 0 || rate >= FEE_RATE_MUL_VALUE) return null
        val initialFixed =
            if (aToB) {
                deltaA(sqrtPriceCurrent, sqrtPriceTarget, liquidity, true)
            } else {
                deltaB(sqrtPriceCurrent, sqrtPriceTarget, liquidity, true)
            } ?: return null
        val amountCalc = amountRemaining.multiply(FEE_RATE_MUL_VALUE - rate).divide(FEE_RATE_MUL_VALUE)
        val nextSqrtPrice =
            if (initialFixed is Delta.Valid && initialFixed.value <= amountCalc) {
                sqrtPriceTarget
            } else {
                nextSqrtPrice(sqrtPriceCurrent, liquidity, amountCalc, aToB) ?: return null
            }
        val isMaxSwap = nextSqrtPrice == sqrtPriceTarget
        val unfixed =
            validOrNull(
                if (aToB) {
                    deltaB(sqrtPriceCurrent, nextSqrtPrice, liquidity, false)
                } else {
                    deltaA(sqrtPriceCurrent, nextSqrtPrice, liquidity, false)
                },
            ) ?: return null
        val fixed =
            if (!isMaxSwap || initialFixed is Delta.Exceeds) {
                validOrNull(
                    if (aToB) {
                        deltaA(sqrtPriceCurrent, nextSqrtPrice, liquidity, true)
                    } else {
                        deltaB(sqrtPriceCurrent, nextSqrtPrice, liquidity, true)
                    },
                ) ?: return null
            } else {
                (initialFixed as Delta.Valid).value
            }
        val feeAmount =
            if (!isMaxSwap) {
                amountRemaining - fixed
            } else {
                ceilDiv(fixed.multiply(rate), FEE_RATE_MUL_VALUE - rate)
            }
        if (feeAmount.signum() < 0 || feeAmount > U64_MAX) return null
        return WhirlpoolSwapStep(fixed, unfixed, nextSqrtPrice, feeAmount)
    }

    private fun validOrNull(delta: Delta?): BigInteger? = (delta as? Delta.Valid)?.value

    /** `try_get_amount_delta_a`: `null` is an error of the program. */
    private fun deltaA(
        sqrtPrice0: BigInteger,
        sqrtPrice1: BigInteger,
        liquidity: BigInteger,
        roundUp: Boolean,
    ): Delta? {
        val lower = sqrtPrice0.min(sqrtPrice1)
        val upper = sqrtPrice0.max(sqrtPrice1)
        val numerator = liquidity.multiply(upper - lower).shiftLeft(64)
        if (numerator >= U256_LIMIT) return null
        val denominator = upper.multiply(lower)
        if (denominator.signum() == 0) return null
        val parts = numerator.divideAndRemainder(denominator)
        val result = if (roundUp && parts[1].signum() != 0) parts[0] + BigInteger.ONE else parts[0]
        return if (result > U64_MAX) Delta.Exceeds else Delta.Valid(result)
    }

    /** `try_get_amount_delta_b`. */
    private fun deltaB(
        sqrtPrice0: BigInteger,
        sqrtPrice1: BigInteger,
        liquidity: BigInteger,
        roundUp: Boolean,
    ): Delta {
        val diff = sqrtPrice0.max(sqrtPrice1) - sqrtPrice0.min(sqrtPrice1)
        if (liquidity.signum() == 0 || diff.signum() == 0) return Delta.Valid(BigInteger.ZERO)
        val product = liquidity.multiply(diff)
        if (product > U128_MAX) return Delta.Exceeds
        val result = product.shiftRight(64)
        val round = roundUp && product.and(Q64_MASK).signum() > 0
        if (round && result == U64_MAX) return Delta.Exceeds
        return Delta.Valid(if (round) result + BigInteger.ONE else result)
    }

    /** `get_next_sqrt_price` for an exact input. */
    private fun nextSqrtPrice(
        sqrtPrice: BigInteger,
        liquidity: BigInteger,
        amount: BigInteger,
        aToB: Boolean,
    ): BigInteger? {
        if (aToB) {
            if (amount.signum() == 0) return sqrtPrice
            val product = sqrtPrice.multiply(amount)
            val numerator = liquidity.multiply(sqrtPrice).shiftLeft(64)
            if (numerator >= U256_LIMIT) return null
            val denominator = liquidity.shiftLeft(64) + product
            if (denominator >= U256_LIMIT) return null
            val price = ceilDiv(numerator, denominator)
            if (price > U128_MAX) return null
            if (price < WhirlpoolTickMath.MIN_SQRT_PRICE || price > WhirlpoolTickMath.MAX_SQRT_PRICE) return null
            return price
        }
        if (amount.signum() == 0) return sqrtPrice
        if (liquidity.signum() == 0) return null
        val price = sqrtPrice + amount.shiftLeft(64).divide(liquidity)
        return if (price > U128_MAX) null else price
    }

    private fun ceilDiv(
        numerator: BigInteger,
        denominator: BigInteger,
    ): BigInteger {
        val parts = numerator.divideAndRemainder(denominator)
        return if (parts[1].signum() != 0) parts[0] + BigInteger.ONE else parts[0]
    }
}
