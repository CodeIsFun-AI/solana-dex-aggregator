package dexagg.solana.dex.raydium.clmm

import java.math.BigInteger

/** The amounts of one swap step, from [ClmmSqrtMath.computeSwapStep]. */
internal data class ClmmSwapStep(
    val sqrtPriceNextX64: BigInteger,
    val amountIn: BigInteger,
    val amountOut: BigInteger,
    val feeAmount: BigInteger,
)

/**
 * The integer price math of `raydium-io/raydium-clmm` (`libraries/tick_math.rs`, `sqrt_price_math.rs`,
 * `liquidity_math.rs`, `swap_math.rs`), for an exact-input swap with the fee taken from the input (ADR-017).
 * All numbers are whole numbers (`BigInteger`) with the rounding of the program. A function gives `null` where the
 * program would fail the transaction.
 */
internal object ClmmSqrtMath {
    val MIN_SQRT_PRICE_X64: BigInteger = BigInteger("4295048016")
    val MAX_SQRT_PRICE_X64: BigInteger = BigInteger("79226673521066979257578248091")
    val U64_MAX: BigInteger = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
    val U128_MAX: BigInteger = BigInteger.ONE.shiftLeft(128) - BigInteger.ONE
    private val U256_MAX: BigInteger = BigInteger.ONE.shiftLeft(256) - BigInteger.ONE
    private val FEE_DENOMINATOR: BigInteger = BigInteger.valueOf(1_000_000)

    /** The fee rate denominator of `AmmConfig` rates (parts per million). */
    const val FEE_RATE_DENOMINATOR: Long = 1_000_000L

    // Factor i is 2^64 / 1.0001^(2^(i-1)), as in tick_math.rs; the first one is used when the lowest bit is set.
    private val FIRST_FACTOR = BigInteger("fffcb933bd6fb800", 16)
    private val FACTORS: List<BigInteger> =
        listOf(
            "fff97272373d4000",
            "fff2e50f5f657000",
            "ffe5caca7e10f000",
            "ffcb9843d60f7000",
            "ff973b41fa98e800",
            "ff2ea16466c9b000",
            "fe5dee046a9a3800",
            "fcbe86c7900bb000",
            "f987a7253ac65800",
            "f3392b0822bb6000",
            "e7159475a2caf000",
            "d097f3bdfd2f2000",
            "a9f746462d9f8000",
            "70d869a156f31c00",
            "31be135f97ed3200",
            "9aa508b5b85a500",
            "5d6af8dedc582c",
            "2216e584f5fa",
        ).map { BigInteger(it, 16) }

    /** `get_sqrt_price_at_tick`: 1.0001^(tick/2) as Q64.64. [tick] must be inside the tick range of the program. */
    fun sqrtPriceAtTick(tick: Int): BigInteger {
        require(tick >= ClmmTickArrays.MIN_TICK && tick <= ClmmTickArrays.MAX_TICK) { "The tick $tick is out of range." }
        val absTick = Math.abs(tick.toLong())
        var ratio = if (absTick and 1L != 0L) FIRST_FACTOR else BigInteger.ONE.shiftLeft(64)
        for ((index, factor) in FACTORS.withIndex()) {
            if (absTick and (2L shl index) != 0L) ratio = ratio.multiply(factor).shiftRight(64)
        }
        if (tick > 0) ratio = U128_MAX.divide(ratio)
        return ratio
    }

    /** The result of [deltaAmounts]. */
    sealed interface Delta {
        /** Both amounts fit in a u64. */
        data class Amounts(
            val amountIn: BigInteger,
            val amountOut: BigInteger,
        ) : Delta

        /** An amount does not fit in a u64 (`MaxTokenOverflow`). */
        data object Overflow : Delta

        /** The program fails with another error. */
        data object Failure : Delta
    }

    /** `get_delta_amounts_for_swap`: the input (rounded up) and output (rounded down) between two prices. */
    fun deltaAmounts(
        sqrtA: BigInteger,
        sqrtB: BigInteger,
        liquidity: BigInteger,
        zeroForOne: Boolean,
    ): Delta {
        val low = sqrtA.min(sqrtB)
        val high = sqrtA.max(sqrtB)
        if (low.signum() <= 0) return Delta.Failure
        val amount1X64 = liquidity.multiply(high - low)
        val product = low.multiply(high)
        val amountIn: BigInteger
        val amountOut: BigInteger
        if (zeroForOne) {
            amountIn = ceilDiv(amount1X64.shiftLeft(64), product)
            amountOut = amount1X64.shiftRight(64)
        } else {
            val sum = amount1X64 + U64_MAX
            if (sum > U256_MAX) return Delta.Failure
            amountIn = sum.shiftRight(64)
            amountOut = amount1X64.shiftLeft(64).divide(product)
        }
        if (amountIn > U64_MAX || amountOut > U64_MAX) return Delta.Overflow
        return Delta.Amounts(amountIn, amountOut)
    }

    /** `get_next_sqrt_price_from_input`: the price after [amountIn] goes in. `null` where the program fails. */
    fun nextSqrtPriceFromInput(
        sqrtPrice: BigInteger,
        liquidity: BigInteger,
        amountIn: BigInteger,
        zeroForOne: Boolean,
    ): BigInteger? {
        if (sqrtPrice < MIN_SQRT_PRICE_X64 || sqrtPrice >= MAX_SQRT_PRICE_X64) return null
        if (liquidity.signum() <= 0) return null
        if (amountIn.signum() == 0) return sqrtPrice
        if (zeroForOne) {
            val numerator = liquidity.shiftLeft(64)
            val denominator = numerator + amountIn.multiply(sqrtPrice)
            return ceilDiv(numerator.multiply(sqrtPrice), denominator)
        }
        val next = sqrtPrice + amountIn.shiftLeft(64).divide(liquidity)
        return next.takeIf { it <= U128_MAX }
    }

    /** `liquidity_math::add_delta`: [liquidity] plus the signed [delta]; `null` where the program fails. */
    fun addDelta(
        liquidity: BigInteger,
        delta: BigInteger,
    ): BigInteger? {
        val result = liquidity + delta
        return result.takeIf { result.signum() >= 0 && it <= U128_MAX && (delta.signum() >= 0 || it < liquidity) }
    }

    /**
     * `compute_swap` for exact input with the fee on the input: one step from [sqrtCurrent] towards [sqrtTarget]
     * with [amountRemaining] (a u64) and the fee rate [feeRate] (parts per million, below 1,000,000).
     * `null` where the program fails.
     */
    fun computeSwapStep(
        sqrtCurrent: BigInteger,
        sqrtTarget: BigInteger,
        liquidity: BigInteger,
        amountRemaining: BigInteger,
        feeRate: Long,
        zeroForOne: Boolean,
    ): ClmmSwapStep? {
        val rate = BigInteger.valueOf(feeRate)
        val amountForPrice = amountRemaining.multiply(FEE_DENOMINATOR - rate).divide(FEE_DENOMINATOR)
        val atTarget =
            when (val delta = deltaAmounts(sqrtTarget, sqrtCurrent, liquidity, zeroForOne)) {
                is Delta.Amounts -> delta.takeIf { amountForPrice >= it.amountIn }
                Delta.Overflow -> null
                Delta.Failure -> return null
            }
        val sqrtNext: BigInteger
        val amountIn: BigInteger
        val amountOut: BigInteger
        if (atTarget != null) {
            sqrtNext = sqrtTarget
            amountIn = atTarget.amountIn
            amountOut = atTarget.amountOut
        } else {
            sqrtNext = nextSqrtPriceFromInput(sqrtCurrent, liquidity, amountForPrice, zeroForOne) ?: return null
            val delta = deltaAmounts(sqrtNext, sqrtCurrent, liquidity, zeroForOne) as? Delta.Amounts ?: return null
            amountIn = delta.amountIn
            amountOut = delta.amountOut
        }
        if (if (zeroForOne) sqrtNext < sqrtTarget else sqrtNext > sqrtTarget) return null
        val fee =
            if (sqrtNext != sqrtTarget) {
                (amountRemaining - amountIn).takeIf { it.signum() >= 0 } ?: return null
            } else {
                ceilDiv(amountIn.multiply(rate), FEE_DENOMINATOR - rate)
            }
        if (fee > U64_MAX) return null
        return ClmmSwapStep(sqrtNext, amountIn, amountOut, fee)
    }

    private fun ceilDiv(
        numerator: BigInteger,
        denominator: BigInteger,
    ): BigInteger {
        val parts = numerator.divideAndRemainder(denominator)
        return if (parts[1].signum() == 0) parts[0] else parts[0] + BigInteger.ONE
    }
}
