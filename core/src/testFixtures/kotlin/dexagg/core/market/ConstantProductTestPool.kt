package dexagg.core.market

import java.math.BigInteger
import java.time.Instant

/**
 * A constant-product test pool (x * y = k) for tests. It is not a real DEX.
 *
 * Output: `reserveOut * inAfterFee / (reserveIn + inAfterFee)`, rounded down, where
 * `inAfterFee = amountIn * (10,000 − feeBps) / 10,000`, rounded down.
 * Returns [QuoteResult.NotEnoughLiquidity] when [dataTime] is `null`, when [maxAmountIn] is set and the
 * input is above it, or when a reserve is 0.
 *
 * @property feeBps the pool fee in basis points, 0 to 10,000.
 * @property maxAmountIn the largest input the pool takes, or `null` for no limit.
 */
data class ConstantProductTestPool(
    override val id: PoolId,
    override val tokenA: TokenId,
    override val tokenB: TokenId,
    val reserveA: BigInteger,
    val reserveB: BigInteger,
    val feeBps: Int = 0,
    override val dataTime: Instant? = null,
    val maxAmountIn: BigInteger? = null,
    override val dex: String = "Test CP",
) : Pool {
    init {
        require(feeBps in 0..BPS_DENOMINATOR) { "feeBps must be 0 to $BPS_DENOMINATOR, not $feeBps." }
        require(reserveA.signum() >= 0 && reserveB.signum() >= 0) { "Reserves must not be below 0." }
    }

    override fun quote(
        input: TokenId,
        amountIn: BigInteger,
    ): QuoteResult {
        require(input == tokenA || input == tokenB) { "Token $input is not in pool $id." }
        require(amountIn.signum() > 0) { "amountIn must be above 0, not $amountIn." }
        if (dataTime == null) return QuoteResult.NotEnoughLiquidity
        if (maxAmountIn != null && amountIn > maxAmountIn) return QuoteResult.NotEnoughLiquidity
        val (reserveIn, reserveOut) = if (input == tokenA) reserveA to reserveB else reserveB to reserveA
        if (reserveIn.signum() == 0 || reserveOut.signum() == 0) return QuoteResult.NotEnoughLiquidity
        val inAfterFee = amountIn * BigInteger.valueOf((BPS_DENOMINATOR - feeBps).toLong()) / BPS
        val amountOut = reserveOut * inAfterFee / (reserveIn + inAfterFee)
        return QuoteResult.Filled(amountOut)
    }

    private companion object {
        const val BPS_DENOMINATOR = 10_000
        val BPS: BigInteger = BigInteger.valueOf(BPS_DENOMINATOR.toLong())
    }
}
