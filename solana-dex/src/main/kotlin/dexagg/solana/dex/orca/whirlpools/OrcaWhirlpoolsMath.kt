package dexagg.solana.dex.orca.whirlpools

import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import java.math.BigInteger

/**
 * The adaptive fee data for one swap: the oracle and the chain time (seconds) of the build context.
 */
internal class WhirlpoolAdaptiveInput(
    val oracle: WhirlpoolOracle,
    val timestamp: Long,
)

/**
 * The exact-input swap of `orca-so/whirlpools` (`manager/swap_manager.rs`, with `util/swap_tick_sequence.rs`), with the
 * static and the adaptive fee. Mint A is token A, so A to B is the direction "a to b" (the price goes down).
 *
 * [downArrays] are the tick arrays of an A to B swap and [upArrays] of a B to A swap, nearest first, as the program
 * gets them. The swap needs the next array for every step; where it is not in the list, the result is
 * `NotEnoughLiquidity`, also where the program would fail the transaction. The object is immutable.
 */
internal class OrcaWhirlpoolsMath(
    private val sqrtPrice: BigInteger,
    private val liquidity: BigInteger,
    private val tickCurrentIndex: Int,
    private val tickSpacing: Int,
    private val feeRate: Long,
    private val downArrays: List<WhirlpoolTickArray>,
    private val upArrays: List<WhirlpoolTickArray>,
    private val adaptive: WhirlpoolAdaptiveInput?,
) : DexMath {
    init {
        require(tickSpacing > 0) { "The tick spacing must be above 0." }
    }

    override fun swap(
        netAmountIn: BigInteger,
        aToB: Boolean,
    ): DexMathResult {
        val out = exactInput(netAmountIn, aToB)
        return if (out == null) DexMathResult.NotEnoughLiquidity else DexMathResult.Gross(out)
    }

    /** True if the fee rate can be made now (an adaptive pool needs a valid time and oracle). */
    fun feeReady(): Boolean = newFeeRate(true) != null

    private fun newFeeRate(aToB: Boolean): WhirlpoolFeeRate? =
        if (adaptive == null) {
            WhirlpoolFeeRate.Static(feeRate)
        } else {
            WhirlpoolFeeRate.Adaptive.create(aToB, tickCurrentIndex, adaptive.timestamp, feeRate, adaptive.oracle)
        }

    private fun exactInput(
        amount: BigInteger,
        aToB: Boolean,
    ): BigInteger? {
        if (amount.signum() <= 0 || amount > WhirlpoolSwapMath.U64_MAX) return null
        val arrays = if (aToB) downArrays else upArrays
        if (arrays.isEmpty()) return null
        val limit = if (aToB) WhirlpoolTickMath.MIN_SQRT_PRICE else WhirlpoolTickMath.MAX_SQRT_PRICE
        if (if (aToB) limit >= sqrtPrice else limit <= sqrtPrice) return null
        val fee = newFeeRate(aToB) ?: return null

        var remaining = amount
        var calculated = BigInteger.ZERO
        var currentPrice = sqrtPrice
        var currentTick = tickCurrentIndex
        var currentLiquidity = liquidity
        var arrayIndex = 0
        var guard = 0
        while (remaining.signum() > 0 && limit != currentPrice) {
            val (nextArrayIndex, nextTickIndex) = nextInitializedTick(arrays, currentTick, aToB, arrayIndex) ?: return null
            val nextTickPrice = WhirlpoolTickMath.sqrtPriceAtTick(nextTickIndex)
            val target = if (aToB) limit.max(nextTickPrice) else limit.min(nextTickPrice)
            do {
                if (++guard > MAX_STEPS) return null
                fee.updateVolatilityAccumulator()
                val (boundedTarget, skipped) = fee.boundedTarget(target, currentLiquidity)
                val step =
                    WhirlpoolSwapMath.computeSwap(remaining, fee.totalFeeRate(), currentLiquidity, currentPrice, boundedTarget, aToB)
                        ?: return null
                remaining = remaining - step.amountIn - step.feeAmount
                if (remaining.signum() < 0) return null
                calculated += step.amountOut
                if (calculated > WhirlpoolSwapMath.U64_MAX) return null

                if (step.nextPrice == nextTickPrice) {
                    val array = arrays[nextArrayIndex]
                    val tick = tickAt(array, nextTickIndex)
                    if (tick != null && tick.initialized) {
                        val delta = if (aToB) tick.liquidityNet.negate() else tick.liquidityNet
                        currentLiquidity =
                            (currentLiquidity + delta).takeIf { it.signum() >= 0 && it <= WhirlpoolSwapMath.U128_MAX } ?: return null
                    }
                    val offset = tickOffset(array.startTickIndex, nextTickIndex)
                    arrayIndex =
                        if ((aToB && offset == 0) || (!aToB && offset == WhirlpoolLayout.TICKS_PER_ARRAY - 1)) {
                            nextArrayIndex + 1
                        } else {
                            nextArrayIndex
                        }
                    currentTick = if (aToB) nextTickIndex - 1 else nextTickIndex
                } else if (step.nextPrice != currentPrice) {
                    currentTick = WhirlpoolTickMath.tickAtSqrtPrice(step.nextPrice)
                }
                currentPrice = step.nextPrice
                if (!skipped) {
                    fee.advanceTickGroup()
                } else {
                    fee.advanceTickGroupAfterSkip(currentPrice, nextTickPrice, nextTickIndex)
                }
            } while (remaining.signum() != 0 && currentPrice != target)
        }
        return if (remaining.signum() > 0) null else calculated
    }

    /** `SwapTickSequence::get_next_initialized_tick_index`: the array index and the tick, or `null` where it fails. */
    private fun nextInitializedTick(
        arrays: List<WhirlpoolTickArray>,
        tickIndex: Int,
        aToB: Boolean,
        startArrayIndex: Int,
    ): Pair<Int, Int>? {
        val ticksInArray = WhirlpoolLayout.TICKS_PER_ARRAY * tickSpacing
        var searchIndex = tickIndex
        var arrayIndex = startArrayIndex
        while (true) {
            val array = arrays.getOrNull(arrayIndex) ?: return null
            val start = array.startTickIndex
            val shift = if (aToB) 0 else tickSpacing
            if (searchIndex < start - shift || searchIndex >= start + ticksInArray - shift) return null
            var offset = tickOffset(start, searchIndex)
            if (!aToB) offset += 1
            while (offset in 0 until WhirlpoolLayout.TICKS_PER_ARRAY) {
                if (array.ticks[offset].initialized) return arrayIndex to (offset * tickSpacing + start)
                offset += if (aToB) -1 else 1
            }
            if (aToB && start <= WhirlpoolTickArrays.MIN_TICK_INDEX) return arrayIndex to WhirlpoolTickArrays.MIN_TICK_INDEX
            if (!aToB && start + ticksInArray > WhirlpoolTickArrays.MAX_TICK_INDEX) {
                return arrayIndex to WhirlpoolTickArrays.MAX_TICK_INDEX
            }
            if (arrayIndex + 1 == arrays.size) {
                return arrayIndex to (if (aToB) start else start + ticksInArray - 1)
            }
            searchIndex = if (aToB) start - 1 else start + ticksInArray - 1
            arrayIndex += 1
        }
    }

    /** The offset of [tickIndex] in the array that starts at [start] (`get_offset`: rounds down). */
    private fun tickOffset(
        start: Int,
        tickIndex: Int,
    ): Int = Math.floorDiv(tickIndex - start, tickSpacing)

    /** `get_tick`: the tick, or `null` if [tickIndex] is not a usable tick of the array. */
    private fun tickAt(
        array: WhirlpoolTickArray,
        tickIndex: Int,
    ): WhirlpoolTick? {
        val start = array.startTickIndex
        val usable =
            tickIndex >= start && tickIndex < start + WhirlpoolLayout.TICKS_PER_ARRAY * tickSpacing &&
                tickIndex % tickSpacing == 0 &&
                tickIndex >= WhirlpoolTickArrays.MIN_TICK_INDEX && tickIndex <= WhirlpoolTickArrays.MAX_TICK_INDEX
        return if (usable) array.ticks[tickOffset(start, tickIndex)] else null
    }

    private companion object {
        /** A safety limit for the number of steps; a real swap needs far fewer. */
        const val MAX_STEPS = 100_000
    }
}
