package dexagg.solana.dex.raydium.amm

import dexagg.solana.dex.pool.DexMath
import dexagg.solana.dex.pool.DexMathResult
import java.math.BigInteger

/**
 * "Swap base in" of `raydium-io/raydium-amm` (`Calculator::swap_base_in`): the swap fee is rounded up, the output
 * is rounded down. Mint A is the coin, mint B is the pc. Reserves are vault amounts minus `need_take_pnl`.
 * A constant-product pool takes any amount, so the result is never "not enough liquidity".
 */
class RaydiumAmmMath(
    private val coinReserve: BigInteger,
    private val pcReserve: BigInteger,
    private val feeNumerator: BigInteger,
    private val feeDenominator: BigInteger,
) : DexMath {
    init {
        require(coinReserve.signum() > 0 && pcReserve.signum() > 0) { "Reserves must be above 0." }
        require(feeDenominator.signum() > 0 && feeNumerator.signum() >= 0 && feeNumerator < feeDenominator) {
            "The swap fee must be a fraction below 1."
        }
    }

    override fun swap(
        netAmountIn: BigInteger,
        aToB: Boolean,
    ): DexMathResult {
        val fee = (netAmountIn * feeNumerator + feeDenominator - BigInteger.ONE) / feeDenominator
        val afterFee = netAmountIn - fee
        val reserveIn = if (aToB) coinReserve else pcReserve
        val reserveOut = if (aToB) pcReserve else coinReserve
        return DexMathResult.Gross(reserveOut * afterFee / (reserveIn + afterFee))
    }
}
