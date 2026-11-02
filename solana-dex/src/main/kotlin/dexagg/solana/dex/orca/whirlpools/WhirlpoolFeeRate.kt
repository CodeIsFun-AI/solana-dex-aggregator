package dexagg.solana.dex.orca.whirlpools

import java.math.BigInteger

/**
 * The fee rate of one swap (`manager/fee_rate_manager.rs`). A swap makes one manager from the pool's fee data, so the
 * object holds state that changes during the swap and must not be shared. [Static] is the fixed fee; [Adaptive] adds
 * the fee that grows with the volatility.
 */
internal sealed interface WhirlpoolFeeRate {
    /** Called at the start of each step of the swap loop. */
    fun updateVolatilityAccumulator()

    /** The fee rate in parts per million. */
    fun totalFeeRate(): Long

    /** The target price for the next step, and `true` if the step by step adaptive fee is skipped. */
    fun boundedTarget(
        sqrtPrice: BigInteger,
        liquidity: BigInteger,
    ): Pair<BigInteger, Boolean>

    /** Called after a step when the skip was not used. */
    fun advanceTickGroup()

    /** Called after a step when the skip was used. */
    fun advanceTickGroupAfterSkip(
        sqrtPrice: BigInteger,
        nextTickSqrtPrice: BigInteger,
        nextTickIndex: Int,
    )

    /** The fixed fee of the pool. */
    class Static(
        private val feeRate: Long,
    ) : WhirlpoolFeeRate {
        override fun updateVolatilityAccumulator() = Unit

        override fun totalFeeRate(): Long = feeRate

        override fun boundedTarget(
            sqrtPrice: BigInteger,
            liquidity: BigInteger,
        ): Pair<BigInteger, Boolean> = sqrtPrice to false

        override fun advanceTickGroup() = Unit

        override fun advanceTickGroupAfterSkip(
            sqrtPrice: BigInteger,
            nextTickSqrtPrice: BigInteger,
            nextTickIndex: Int,
        ) = Unit
    }

    /** The static fee plus the adaptive fee of the oracle. Make it with [create]. */
    class Adaptive private constructor(
        private val aToB: Boolean,
        private var tickGroupIndex: Long,
        private val staticFeeRate: Long,
        private val constants: WhirlpoolAdaptiveFeeConstants,
        private var variables: Variables,
        private val lowerBound: Pair<Long, BigInteger>?,
        private val upperBound: Pair<Long, BigInteger>?,
    ) : WhirlpoolFeeRate {
        /** The changing state, with the types of the program. */
        private data class Variables(
            val lastReferenceUpdateTimestamp: Long,
            val volatilityReference: Long,
            val tickGroupIndexReference: Long,
            val volatilityAccumulator: Long,
        )

        private val groupSize = constants.tickGroupSize.toLong()

        override fun updateVolatilityAccumulator() {
            updateAccumulator(tickGroupIndex)
        }

        private fun updateAccumulator(index: Long) {
            val indexDelta = Math.abs(variables.tickGroupIndexReference - index)
            val accumulator = variables.volatilityReference + indexDelta * SCALE_FACTOR
            variables = variables.copy(volatilityAccumulator = Math.min(accumulator, constants.maxVolatilityAccumulator))
        }

        override fun totalFeeRate(): Long = Math.min(staticFeeRate + adaptiveFeeRate(), FEE_RATE_HARD_LIMIT)

        private fun adaptiveFeeRate(): Long {
            val crossed = BigInteger.valueOf(variables.volatilityAccumulator * groupSize)
            val squared = crossed.multiply(crossed)
            val numerator = BigInteger.valueOf(constants.adaptiveFeeControlFactor).multiply(squared)
            val denominator = BigInteger.valueOf(CONTROL_FACTOR_DENOMINATOR * SCALE_FACTOR * SCALE_FACTOR)
            val parts = numerator.divideAndRemainder(denominator)
            val rate = if (parts[1].signum() != 0) parts[0] + BigInteger.ONE else parts[0]
            return if (rate > BigInteger.valueOf(FEE_RATE_HARD_LIMIT)) FEE_RATE_HARD_LIMIT else rate.toLong()
        }

        override fun boundedTarget(
            sqrtPrice: BigInteger,
            liquidity: BigInteger,
        ): Pair<BigInteger, Boolean> {
            if (constants.adaptiveFeeControlFactor == 0L || liquidity.signum() == 0) return sqrtPrice to true
            if (lowerBound != null && tickGroupIndex < lowerBound.first) {
                return if (aToB) sqrtPrice to true else sqrtPrice.min(lowerBound.second) to true
            }
            if (upperBound != null && tickGroupIndex > upperBound.first) {
                return if (aToB) sqrtPrice.max(upperBound.second) to true else sqrtPrice to true
            }
            val boundaryTick = if (aToB) tickGroupIndex * groupSize else tickGroupIndex * groupSize + groupSize
            val boundary =
                WhirlpoolTickMath.sqrtPriceAtTick(
                    boundaryTick.coerceIn(WhirlpoolTickArrays.MIN_TICK_INDEX.toLong(), WhirlpoolTickArrays.MAX_TICK_INDEX.toLong()).toInt(),
                )
            return (if (aToB) sqrtPrice.max(boundary) else sqrtPrice.min(boundary)) to false
        }

        override fun advanceTickGroup() {
            tickGroupIndex += if (aToB) -1 else 1
        }

        override fun advanceTickGroupAfterSkip(
            sqrtPrice: BigInteger,
            nextTickSqrtPrice: BigInteger,
            nextTickIndex: Int,
        ) {
            val tickIndex: Long
            val onBoundary: Boolean
            if (sqrtPrice == nextTickSqrtPrice) {
                tickIndex = nextTickIndex.toLong()
                onBoundary = tickIndex % groupSize == 0L
            } else {
                tickIndex = WhirlpoolTickMath.tickAtSqrtPrice(sqrtPrice).toLong()
                onBoundary = tickIndex % groupSize == 0L && sqrtPrice == WhirlpoolTickMath.sqrtPriceAtTick(tickIndex.toInt())
            }
            val lastTraversed = if (onBoundary && !aToB) tickIndex / groupSize - 1 else Math.floorDiv(tickIndex, groupSize)
            if ((aToB && lastTraversed < tickGroupIndex) || (!aToB && lastTraversed > tickGroupIndex)) {
                tickGroupIndex = lastTraversed
                updateAccumulator(tickGroupIndex)
            }
            tickGroupIndex += if (aToB) -1 else 1
        }

        companion object {
            private const val SCALE_FACTOR = 10_000L
            private const val REDUCTION_FACTOR_DENOMINATOR = 10_000L
            private const val CONTROL_FACTOR_DENOMINATOR = 100_000L
            private const val MAX_REFERENCE_AGE = 3_600L

            /** The highest fee rate of the program, 10 %. */
            const val FEE_RATE_HARD_LIMIT = 100_000L

            /**
             * `FeeRateManager::new` for a swap at [timestamp] (chain time, seconds), or `null` where the program fails
             * (the time is before the last update, or the oracle data is not valid).
             */
            fun create(
                aToB: Boolean,
                currentTickIndex: Int,
                timestamp: Long,
                staticFeeRate: Long,
                oracle: WhirlpoolOracle,
            ): Adaptive? {
                val constants = oracle.constants
                if (constants.tickGroupSize <= 0) return null
                val groupSize = constants.tickGroupSize.toLong()
                val tickGroupIndex = Math.floorDiv(currentTickIndex.toLong(), groupSize)
                val variables = updateReference(oracle.variables, tickGroupIndex, timestamp, constants) ?: return null
                if (variables.volatilityReference > constants.maxVolatilityAccumulator) return null
                val delta = (constants.maxVolatilityAccumulator - variables.volatilityReference + SCALE_FACTOR - 1) / SCALE_FACTOR
                val lowerIndex = variables.tickGroupIndexReference - delta
                val upperIndex = variables.tickGroupIndexReference + delta
                val lowerTick = lowerIndex * groupSize
                val upperTick = upperIndex * groupSize + groupSize
                val lower =
                    if (lowerTick > WhirlpoolTickArrays.MIN_TICK_INDEX) {
                        lowerIndex to WhirlpoolTickMath.sqrtPriceAtTick(lowerTick.toInt())
                    } else {
                        null
                    }
                val upper =
                    if (upperTick < WhirlpoolTickArrays.MAX_TICK_INDEX) {
                        upperIndex to WhirlpoolTickMath.sqrtPriceAtTick(upperTick.toInt())
                    } else {
                        null
                    }
                return Adaptive(aToB, tickGroupIndex, staticFeeRate, constants, variables, lower, upper)
            }

            /** `AdaptiveFeeVariables::update_reference`. */
            private fun updateReference(
                v: WhirlpoolAdaptiveFeeVariables,
                tickGroupIndex: Long,
                timestamp: Long,
                constants: WhirlpoolAdaptiveFeeConstants,
            ): Variables? {
                val maxTimestamp = Math.max(v.lastReferenceUpdateTimestamp, v.lastMajorSwapTimestamp)
                if (timestamp < maxTimestamp) return null
                val reset = Variables(timestamp, 0, tickGroupIndex, v.volatilityAccumulator)
                val unchanged =
                    Variables(
                        v.lastReferenceUpdateTimestamp,
                        v.volatilityReference,
                        v.tickGroupIndexReference.toLong(),
                        v.volatilityAccumulator,
                    )
                if (timestamp - v.lastReferenceUpdateTimestamp > MAX_REFERENCE_AGE) return reset
                val elapsed = timestamp - maxTimestamp
                return when {
                    elapsed < constants.filterPeriod -> {
                        unchanged
                    }

                    elapsed < constants.decayPeriod -> {
                        reset.copy(volatilityReference = v.volatilityAccumulator * constants.reductionFactor / REDUCTION_FACTOR_DENOMINATOR)
                    }

                    else -> {
                        reset
                    }
                }
            }
        }
    }
}
