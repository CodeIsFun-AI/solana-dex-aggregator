package dexagg.solana.dex.raydium.clmm

import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import java.math.BigInteger

/**
 * The tick arrays a swap in one direction can read, nearest first: the first array the program starts in, then the
 * next initialized arrays by the bitmaps. The list stops at the first array that was not read (ADR-016), so the swap
 * never jumps over it.
 *
 * @property startsInPoolArray true if the first array is the one that holds the current tick of the pool.
 */
class ClmmLadder(
    val startsInPoolArray: Boolean,
    val arrays: List<ClmmTickArray>,
) {
    companion object {
        /** No array could be read in this direction: every swap that way gives `NotEnoughLiquidity`. */
        val EMPTY = ClmmLadder(false, emptyList())
    }
}

/**
 * The exact-input swap of `raydium-io/raydium-clmm` (`swap_internal`) for the plain case of ADR-017: the base trade
 * fee of `AmmConfig` taken from the input, no dynamic fee, no limit orders. Mint A is token 0, so A to B is the
 * direction "zero for one" (the price goes down).
 *
 * The result is `NotEnoughLiquidity` when the input is not used up inside the ladders, when the swap reaches a tick
 * with limit orders, and where the program would fail the transaction. The object is immutable.
 *
 * @property tradeFeeRate the trade fee in parts per million, below 1,000,000.
 */
class RaydiumClmmMath(
    private val sqrtPriceX64: BigInteger,
    private val liquidity: BigInteger,
    private val tickCurrent: Int,
    private val tickSpacing: Int,
    private val tradeFeeRate: Long,
    private val downLadder: ClmmLadder,
    private val upLadder: ClmmLadder,
) : DexMath {
    init {
        require(tickSpacing > 0) { "The tick spacing must be above 0." }
        require(tradeFeeRate in 0 until ClmmSqrtMath.FEE_RATE_DENOMINATOR) { "The trade fee rate is not valid: $tradeFeeRate." }
    }

    override fun swap(
        netAmountIn: BigInteger,
        aToB: Boolean,
    ): DexMathResult {
        val amountOut = exactInput(netAmountIn, aToB)
        return if (amountOut == null) DexMathResult.NotEnoughLiquidity else DexMathResult.Gross(amountOut)
    }

    /** The gross output, or `null` if the swap cannot be done with the arrays that were read. */
    private fun exactInput(
        amountIn: BigInteger,
        zeroForOne: Boolean,
    ): BigInteger? {
        if (amountIn.signum() <= 0 || amountIn > ClmmSqrtMath.U64_MAX) return null
        val ladder = if (zeroForOne) downLadder else upLadder
        if (ladder.arrays.isEmpty()) return null
        val limit =
            if (zeroForOne) {
                ClmmSqrtMath.MIN_SQRT_PRICE_X64 + BigInteger.ONE
            } else {
                ClmmSqrtMath.MAX_SQRT_PRICE_X64 - BigInteger.ONE
            }
        if (if (zeroForOne) sqrtPriceX64 <= limit else sqrtPriceX64 >= limit) return null

        var remaining = amountIn
        var calculated = BigInteger.ZERO
        var sqrtPrice = sqrtPriceX64
        var tick = tickCurrent
        var currentLiquidity = liquidity
        var arrayIndex = 0
        var array = ladder.arrays[0]
        var startsInPoolArray = ladder.startsInPoolArray

        while (remaining.signum() != 0 && sqrtPrice != limit) {
            var nextTick = nextInitializedTick(array, tick, zeroForOne)
            if (nextTick == null) {
                if (!startsInPoolArray) {
                    startsInPoolArray = true
                } else {
                    arrayIndex++
                    if (arrayIndex >= ladder.arrays.size) return null
                    array = ladder.arrays[arrayIndex]
                }
                nextTick = firstInitializedTick(array, zeroForOne) ?: return null
            }
            val tickNext = nextTick.tick.coerceIn(ClmmTickArrays.MIN_TICK, ClmmTickArrays.MAX_TICK)
            val sqrtNext = ClmmSqrtMath.sqrtPriceAtTick(tickNext)
            val target = if (if (zeroForOne) sqrtNext < limit else sqrtNext > limit) limit else sqrtNext
            val directionOk =
                if (zeroForOne) {
                    tick >= tickNext && sqrtPrice >= sqrtNext && sqrtPrice >= target
                } else {
                    tickNext > tick && sqrtNext >= sqrtPrice && target >= sqrtPrice
                }
            if (!directionOk) return null

            val step =
                if (sqrtPrice == target) {
                    ClmmSwapStep(target, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO)
                } else {
                    ClmmSqrtMath.computeSwapStep(sqrtPrice, target, currentLiquidity, remaining, tradeFeeRate, zeroForOne)
                        ?: return null
                }
            remaining -= step.amountIn + step.feeAmount
            if (remaining.signum() < 0) return null
            calculated += step.amountOut
            if (calculated > ClmmSqrtMath.U64_MAX) return null

            if (step.sqrtPriceNextX64 == sqrtNext) {
                // The price reached the tick. With input left, a tick with limit orders ends the swap (ADR-017).
                if (nextTick.hasLimitOrders) {
                    if (remaining.signum() != 0) return null
                } else if (nextTick.initialized) {
                    val net = if (zeroForOne) nextTick.liquidityNet.negate() else nextTick.liquidityNet
                    currentLiquidity = ClmmSqrtMath.addDelta(currentLiquidity, net) ?: return null
                }
                tick = if (zeroForOne && !nextTick.hasLimitOrders) tickNext - 1 else tickNext
            } else if (remaining.signum() != 0) {
                // A step that stops between ticks uses all the input as fee, so this cannot happen.
                return null
            }
            sqrtPrice = step.sqrtPriceNextX64
        }
        return if (remaining.signum() == 0) calculated else null
    }

    /** `TickArrayState::next_initialized_tick`: the next tick of this array in the direction, or `null`. */
    private fun nextInitializedTick(
        array: ClmmTickArray,
        currentTick: Int,
        zeroForOne: Boolean,
    ): ClmmTick? {
        if (ClmmTickArrays.startIndex(currentTick, tickSpacing) != array.startTickIndex.toLong()) return null
        val offset = (currentTick - array.startTickIndex) / tickSpacing
        val indexes = if (zeroForOne) offset downTo 0 else (offset + 1) until array.ticks.size
        return indexes.firstNotNullOfOrNull { array.ticks[it].takeIf { tick -> tick.isInitialized } }
    }

    /** `TickArrayState::first_initialized_tick`: the last tick for a downward swap, the first for an upward one. */
    private fun firstInitializedTick(
        array: ClmmTickArray,
        zeroForOne: Boolean,
    ): ClmmTick? = (if (zeroForOne) array.ticks.asReversed() else array.ticks).firstOrNull { it.isInitialized }
}
