package dexagg.solana.dex.meteora.dlmm

import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import java.math.BigInteger

/** What the swap knows about the bitmap extension of the pair in this read. */
internal sealed interface DlmmExtensionState {
    /** The account does not exist: no bin array lies beyond the pair bitmap. */
    data object Absent : DlmmExtensionState

    /** The account was not read, or is not valid: nothing is known beyond the pair bitmap. */
    data object Unknown : DlmmExtensionState

    /** The account was read. */
    data class Present(
        val extension: DlmmBitmapExtension,
    ) : DlmmExtensionState
}

/**
 * The exact-input swap of the DLMM program (`MeteoraAg/dlmm-sdk`, `programs/lb_clmm`: `instructions/swap.rs`,
 * `state/bin.rs`, `state/lb_pair.rs`, and the SDK `swapQuote`), with the base fee and the variable fee. Token X is
 * token A, so A to B is the swap for Y.
 *
 * [volatilityReference] and [indexReference] are the values after the program's update at the start of a swap, made
 * for the chain time of the build (architecture.md 6.5). The next bin array with liquidity comes from the pair
 * bitmap and the extension; if that array is not in [arrays], the swap stops there with `NotEnoughLiquidity` and
 * never jumps over it (architecture.md 6.4). With [feeOnOutputWhenXtoY] the pair has fee mode 1 ("only Y"), so X to Y
 * takes the fee from the output and Y to X from the input. The object is immutable.
 */
internal class MeteoraDlmmMath(
    private val parameters: DlmmStaticParameters,
    private val volatilityReference: Long,
    private val indexReference: Int,
    private val activeId: Int,
    private val binStep: Int,
    private val pairBitmap: BigInteger,
    private val extension: DlmmExtensionState,
    private val arrays: Map<Long, DlmmBinArray>,
    private val supportLimitOrder: Boolean,
    private val feeOnOutputWhenXtoY: Boolean,
) : DexMath {
    override fun swap(
        netAmountIn: BigInteger,
        aToB: Boolean,
    ): DexMathResult {
        val out = exactInput(netAmountIn, aToB)
        return if (out == null) DexMathResult.NotEnoughLiquidity else DexMathResult.Gross(out)
    }

    /** The next bin array index with liquidity from [from] (included) in the direction, or `null`. */
    private fun nextIndex(
        from: Long,
        up: Boolean,
    ): Long? {
        var index = from
        while (index in DlmmBinArrays.MIN_INDEX..DlmmBinArrays.MAX_INDEX) {
            val inside = index in -DlmmBinArrays.INTERNAL_BITMAP_SIZE..(DlmmBinArrays.INTERNAL_BITMAP_SIZE - 1)
            val state = extension
            val flagged =
                when {
                    inside -> DlmmBinArrays.hasLiquidity(index, pairBitmap, null)
                    state is DlmmExtensionState.Present -> DlmmBinArrays.hasLiquidity(index, pairBitmap, state.extension)
                    state is DlmmExtensionState.Absent -> false
                    else -> return null
                }
            if (flagged) return index
            index += if (up) 1 else -1
        }
        return null
    }

    private fun totalFeeRate(id: Long): BigInteger {
        val base =
            BigInteger
                .valueOf(parameters.baseFactor.toLong())
                .multiply(BigInteger.valueOf(binStep.toLong()))
                .multiply(BigInteger.TEN)
                .multiply(BigInteger.TEN.pow(parameters.baseFeePowerFactor))
        var variable = BigInteger.ZERO
        if (parameters.variableFeeControl > 0) {
            val delta = Math.abs(indexReference.toLong() - id)
            val accumulator = minOf(volatilityReference + delta * BASIS_POINT_MAX, parameters.maxVolatilityAccumulator)
            val square = BigInteger.valueOf(accumulator).multiply(BigInteger.valueOf(binStep.toLong())).pow(2)
            variable =
                BigInteger
                    .valueOf(parameters.variableFeeControl)
                    .multiply(square)
                    .add(VARIABLE_FEE_ROUNDING)
                    .divide(VARIABLE_FEE_SCALE)
        }
        return base.add(variable).min(MAX_FEE_RATE)
    }

    private fun exactInput(
        amount: BigInteger,
        aToB: Boolean,
    ): BigInteger? {
        if (amount.signum() <= 0 || amount > U64_MAX) return null
        val step = if (aToB) -1 else 1
        var left = amount
        var out = BigInteger.ZERO
        var id = activeId.toLong()
        while (left.signum() > 0) {
            if (id < parameters.minBinId || id > parameters.maxBinId) return null
            val own = Math.floorDiv(id, DlmmLayout.BINS_PER_ARRAY.toLong())
            val index = nextIndex(own, up = !aToB) ?: return null
            val array = arrays[index] ?: return null
            if (index !=
                own
            ) {
                id = if (aToB) index * DlmmLayout.BINS_PER_ARRAY + DlmmLayout.BINS_PER_ARRAY - 1 else index * DlmmLayout.BINS_PER_ARRAY
            }
            if (id < parameters.minBinId || id > parameters.maxBinId) return null
            while (left.signum() > 0 && id >= array.startBinId && id < array.startBinId + DlmmLayout.BINS_PER_ARRAY) {
                val bin = array.bins[(id - array.startBinId).toInt()]
                if (outputLiquidity(bin, aToB).signum() > 0) {
                    if (bin.price.signum() == 0) return null
                    val result = swapInBin(bin, left, aToB, totalFeeRate(id), feeOnInput = !(feeOnOutputWhenXtoY && aToB))
                    left = left.subtract(result.first)
                    out = out.add(result.second)
                }
                if (left.signum() > 0) id += step
            }
        }
        return out
    }

    /** The output liquidity a bin offers for this direction: market making plus, in a limit order pair, the orders. */
    private fun outputLiquidity(
        bin: DlmmBin,
        aToB: Boolean,
    ): BigInteger {
        val marketMaking = if (aToB) bin.amountY else bin.amountX
        if (!supportLimitOrder) return marketMaking
        val orders = orderAmounts(bin, aToB)
        return marketMaking.add(orders.open).add(orders.processed)
    }

    /**
     * The order liquidity of a bin that counts for this direction (SDK 1.9.14
     * `getLimitOrderAmountsBySwapDirection`): orders that sell token Y count for X to Y, and orders that sell token X
     * count for Y to X.
     */
    private fun orderAmounts(
        bin: DlmmBin,
        aToB: Boolean,
    ): Orders {
        val askSide = bin.limitOrderAskSide != 0
        val counts = if (aToB) !askSide else askSide
        return if (counts) Orders(bin.openOrderAmount, bin.processedOrderRemainingAmount) else NO_ORDERS
    }

    /**
     * One bin of the program (SDK 1.9.14 `swapExactInQuoteAtBin`): the input used with its fee, and the output. With
     * [feeOnInput] the fee comes from the input (fee mode 0, and fee mode 1 when Y is swapped for X); otherwise it
     * comes from the output (fee mode 1 when X is swapped for Y, architecture.md 6.5). The input fills the market
     * making amount first, then the processed orders, then the open orders. If the input is larger than the bin can
     * take, the bin uses only the part that fits.
     */
    private fun swapInBin(
        bin: DlmmBin,
        amountIn: BigInteger,
        aToB: Boolean,
        feeRate: BigInteger,
        feeOnInput: Boolean,
    ): Pair<BigInteger, BigInteger> {
        if (!feeOnInput) {
            val fill = fillAll(bin, amountIn, aToB)
            val usedIn = if (fill.amountLeft.signum() == 0) amountIn else amountIn.subtract(fill.amountLeft)
            // `getExcludedFeeAmount` on the output: the fee from the output, rounded up.
            return usedIn to fill.amountOut.subtract(feeAmount(fill.amountOut, feeRate))
        }
        // `getExcludedFeeAmount`: the fee from the input, rounded up.
        val excludedIn = amountIn.subtract(feeAmount(amountIn, feeRate))
        val fill = fillAll(bin, excludedIn, aToB)
        // If the input is not used up, the fee is taken again on the used part only (`getIncludedFeeAmount`).
        return if (fill.amountLeft.signum() == 0) {
            amountIn to fill.amountOut
        } else {
            includedFee(excludedIn.subtract(fill.amountLeft), feeRate) to fill.amountOut
        }
    }

    /** Fills [amount] against the market making amount and the orders of one bin; the input used, left, and output. */
    private fun fillAll(
        bin: DlmmBin,
        amount: BigInteger,
        aToB: Boolean,
    ): Fill {
        val marketMaking = if (aToB) bin.amountY else bin.amountX
        var usedIn = BigInteger.ZERO
        var out = BigInteger.ZERO
        var left = amount

        val mmFill = fill(left, marketMaking, bin.price, aToB)
        usedIn = usedIn.add(mmFill.amountIn)
        out = out.add(mmFill.amountOut)
        left = mmFill.amountLeft

        if (supportLimitOrder && left.signum() > 0) {
            val orders = orderAmounts(bin, aToB)
            val processed = fill(left, orders.processed, bin.price, aToB)
            usedIn = usedIn.add(processed.amountIn)
            out = out.add(processed.amountOut)
            left = processed.amountLeft
            if (left.signum() > 0) {
                val open = fill(left, orders.open, bin.price, aToB)
                usedIn = usedIn.add(open.amountIn)
                out = out.add(open.amountOut)
                left = open.amountLeft
            }
        }

        return Fill(usedIn, left, out)
    }

    /** The fee on [amount] at [feeRate], rounded up (`getExcludedFeeAmount`). */
    private fun feeAmount(
        amount: BigInteger,
        feeRate: BigInteger,
    ): BigInteger = amount.multiply(feeRate).add(FEE_PRECISION.subtract(BigInteger.ONE)).divide(FEE_PRECISION)

    /** Fills [amount] against the [capacity] output of one bin: the input used and the output of the part that fits. */
    private fun fill(
        amount: BigInteger,
        capacity: BigInteger,
        price: BigInteger,
        aToB: Boolean,
    ): Fill {
        val maxIn = if (aToB) shlDivUp(capacity, price) else mulShrUp(capacity, price)
        if (amount >= maxIn) return Fill(maxIn, amount.subtract(maxIn), capacity)
        val output = if (aToB) amount.multiply(price).shiftRight(SCALE_OFFSET) else amount.shiftLeft(SCALE_OFFSET).divide(price)
        return Fill(amount, BigInteger.ZERO, output)
    }

    /** The input with its fee for a part of the input (`getIncludedFeeAmount`), rounded up. */
    private fun includedFee(
        excluded: BigInteger,
        feeRate: BigInteger,
    ): BigInteger {
        val denominator = FEE_PRECISION.subtract(feeRate)
        return excluded
            .multiply(FEE_PRECISION)
            .add(denominator)
            .subtract(BigInteger.ONE)
            .divide(denominator)
    }

    private data class Fill(
        val amountIn: BigInteger,
        val amountLeft: BigInteger,
        val amountOut: BigInteger,
    )

    private data class Orders(
        val open: BigInteger,
        val processed: BigInteger,
    )

    private fun shlDivUp(
        x: BigInteger,
        y: BigInteger,
    ): BigInteger =
        x
            .shiftLeft(SCALE_OFFSET)
            .add(y)
            .subtract(BigInteger.ONE)
            .divide(y)

    private fun mulShrUp(
        x: BigInteger,
        y: BigInteger,
    ): BigInteger {
        val product = x.multiply(y)
        val mask = BigInteger.ONE.shiftLeft(SCALE_OFFSET).subtract(BigInteger.ONE)
        val shifted = product.shiftRight(SCALE_OFFSET)
        return if (product.and(mask).signum() == 0) shifted else shifted.add(BigInteger.ONE)
    }

    private companion object {
        const val SCALE_OFFSET = 64
        const val BASIS_POINT_MAX = 10_000L
        val FEE_PRECISION: BigInteger = BigInteger.valueOf(1_000_000_000L)
        val MAX_FEE_RATE: BigInteger = BigInteger.valueOf(100_000_000L)
        val VARIABLE_FEE_SCALE: BigInteger = BigInteger.valueOf(100_000_000_000L)
        val VARIABLE_FEE_ROUNDING: BigInteger = BigInteger.valueOf(99_999_999_999L)
        val U64_MAX: BigInteger = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
        val NO_ORDERS = Orders(BigInteger.ZERO, BigInteger.ZERO)
    }
}
