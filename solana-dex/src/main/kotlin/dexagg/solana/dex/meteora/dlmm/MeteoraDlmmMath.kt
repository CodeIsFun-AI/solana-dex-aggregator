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
 * never jumps over it (architecture.md 6.4). The object is immutable.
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
                val outputSide = if (aToB) bin.amountY else bin.amountX
                if (outputSide.signum() > 0) {
                    if (bin.price.signum() == 0) return null
                    val result = swapInBin(bin, left, aToB, totalFeeRate(id))
                    left = left.subtract(result.first)
                    out = out.add(result.second)
                }
                if (left.signum() > 0) id += step
            }
        }
        return out
    }

    /** One bin of the program (`Bin::swap`): the input used with the fee, and the output. */
    private fun swapInBin(
        bin: DlmmBin,
        amountIn: BigInteger,
        aToB: Boolean,
        feeRate: BigInteger,
    ): Pair<BigInteger, BigInteger> {
        val maxOut = if (aToB) bin.amountY else bin.amountX
        val maxIn = if (aToB) shlDivUp(maxOut, bin.price) else mulShrUp(maxOut, bin.price)
        val denominator = FEE_PRECISION.subtract(feeRate)
        val maxFee =
            maxIn
                .multiply(feeRate)
                .add(denominator)
                .subtract(BigInteger.ONE)
                .divide(denominator)
        val maxInWithFee = maxIn.add(maxFee)
        if (amountIn > maxInWithFee) return maxInWithFee to maxOut
        val fee = amountIn.multiply(feeRate).add(FEE_PRECISION.subtract(BigInteger.ONE)).divide(FEE_PRECISION)
        val afterFee = amountIn.subtract(fee)
        val computed =
            if (aToB) {
                afterFee.multiply(bin.price).shiftRight(SCALE_OFFSET)
            } else {
                afterFee.shiftLeft(SCALE_OFFSET).divide(bin.price)
            }
        return amountIn to computed.min(maxOut)
    }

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
    }
}
