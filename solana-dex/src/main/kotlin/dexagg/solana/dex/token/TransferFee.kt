package dexagg.solana.dex.token

import java.math.BigInteger

private val BASIS_POINT_DIVISOR: BigInteger = BigInteger.valueOf(10_000)

/** One fee of a Token-2022 `TransferFeeConfig`: it starts at [epoch], takes [basisPoints], and at most [maximumFee]. */
data class TransferFee(
    val epoch: BigInteger,
    val maximumFee: BigInteger,
    val basisPoints: Int,
) {
    /** The fee for moving [amount] tokens: `ceil(amount × basisPoints / 10,000)`, but not more than [maximumFee]. */
    fun feeFor(amount: BigInteger): BigInteger {
        require(amount.signum() >= 0) { "The amount must not be negative: $amount" }
        val scaled = amount.multiply(BigInteger.valueOf(basisPoints.toLong()))
        val ceil = scaled.add(BASIS_POINT_DIVISOR).subtract(BigInteger.ONE).divide(BASIS_POINT_DIVISOR)
        return ceil.min(maximumFee)
    }
}

/** The `TransferFeeConfig` extension: an [older] and a [newer] fee (architecture.md 6.2). */
data class TransferFeeConfig(
    val older: TransferFee,
    val newer: TransferFee,
) {
    /** The fee that applies in [epoch]: the newer one when [epoch] is at least its epoch, else the older one. */
    fun feeInEpoch(epoch: Long): TransferFee = if (BigInteger.valueOf(epoch) >= newer.epoch) newer else older

    /** The fee for moving [amount] tokens in [epoch], by the rule of architecture.md 6.2. */
    fun fee(
        amount: BigInteger,
        epoch: Long,
    ): BigInteger = feeInEpoch(epoch).feeFor(amount)
}
