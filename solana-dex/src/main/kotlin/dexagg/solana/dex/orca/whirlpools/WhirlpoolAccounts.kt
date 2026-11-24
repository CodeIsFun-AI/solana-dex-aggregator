package dexagg.solana.dex.orca.whirlpools

import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.SolanaAccount
import java.math.BigInteger

/** The fields of a `Whirlpool` account that the swap needs. */
data class WhirlpoolState(
    val config: Pubkey,
    val tickSpacing: Int,
    /** The seed of the fee tier. It equals [tickSpacing] for a normal fee tier, and differs for an adaptive fee tier. */
    val feeTierIndex: Int,
    /** The base fee, in parts per million. */
    val feeRate: Int,
    /** The part of the fee for the protocol, in parts per 10,000. */
    val protocolFeeRate: Int,
    /** The liquidity now in range (u128). */
    val liquidity: BigInteger,
    /** The square root of the price, Q64.64 (u128). */
    val sqrtPrice: BigInteger,
    val tickCurrentIndex: Int,
    val mintA: Pubkey,
    val vaultA: Pubkey,
    val mintB: Pubkey,
    val vaultB: Pubkey,
) {
    /** True if the pool has an adaptive fee tier, so it has an oracle account (`fee_tier_index != tick_spacing`). */
    val usesAdaptiveFee: Boolean get() = feeTierIndex != tickSpacing
}

/** One tick of a tick array; its index is the start index of the array plus its position times the tick spacing. */
data class WhirlpoolTick(
    /** True if the tick is initialized. */
    val initialized: Boolean,
    /** The liquidity added (or removed, if negative) when the price crosses this tick upwards (i128). */
    val liquidityNet: BigInteger,
)

/** A decoded tick array of either format: 88 ticks from [startTickIndex]. */
data class WhirlpoolTickArray(
    val whirlpool: Pubkey,
    val startTickIndex: Int,
    val ticks: List<WhirlpoolTick>,
    /** True for the dynamic format, false for the fixed format. */
    val dynamic: Boolean,
)

/** The fixed settings of the adaptive fee (`AdaptiveFeeConstants`). */
data class WhirlpoolAdaptiveFeeConstants(
    val filterPeriod: Int,
    val decayPeriod: Int,
    val reductionFactor: Int,
    val adaptiveFeeControlFactor: Long,
    val maxVolatilityAccumulator: Long,
    val tickGroupSize: Int,
    val majorSwapThresholdTicks: Int,
)

/** The changing state of the adaptive fee (`AdaptiveFeeVariables`). */
data class WhirlpoolAdaptiveFeeVariables(
    val lastReferenceUpdateTimestamp: Long,
    val lastMajorSwapTimestamp: Long,
    val volatilityReference: Long,
    val tickGroupIndexReference: Int,
    val volatilityAccumulator: Long,
)

/** A decoded `Oracle` account of an adaptive fee pool. */
data class WhirlpoolOracle(
    val whirlpool: Pubkey,
    /** The time (seconds) trading starts; 0 if there is no start time. */
    val tradeEnableTimestamp: BigInteger,
    val constants: WhirlpoolAdaptiveFeeConstants,
    val variables: WhirlpoolAdaptiveFeeVariables,
)

/**
 * Decoders of the Whirlpools accounts. Each checks the owner, the data size, and the Anchor discriminator first,
 * and gives `null` for any account that fails a check. None of them throws for bad chain data.
 */
object WhirlpoolDecoder {
    /** The pool state, or `null` if [account] is not a `Whirlpool` of [owner]. */
    fun pool(
        account: SolanaAccount,
        owner: Pubkey = NetworkAddresses.MAINNET.orcaWhirlpools,
    ): WhirlpoolState? {
        val d = account.data
        if (account.owner != owner || d.size != WhirlpoolLayout.POOL_SIZE || !WhirlpoolLayout.hasTag(d, WhirlpoolLayout.POOL_TAG)) {
            return null
        }
        return WhirlpoolState(
            config = WhirlpoolLayout.key(d, WhirlpoolLayout.POOL_CONFIG),
            tickSpacing = WhirlpoolLayout.u16(d, WhirlpoolLayout.POOL_TICK_SPACING),
            feeTierIndex = WhirlpoolLayout.u16(d, WhirlpoolLayout.POOL_FEE_TIER_INDEX),
            feeRate = WhirlpoolLayout.u16(d, WhirlpoolLayout.POOL_FEE_RATE),
            protocolFeeRate = WhirlpoolLayout.u16(d, WhirlpoolLayout.POOL_PROTOCOL_FEE_RATE),
            liquidity = WhirlpoolLayout.u128(d, WhirlpoolLayout.POOL_LIQUIDITY),
            sqrtPrice = WhirlpoolLayout.u128(d, WhirlpoolLayout.POOL_SQRT_PRICE),
            tickCurrentIndex = WhirlpoolLayout.i32(d, WhirlpoolLayout.POOL_TICK_CURRENT),
            mintA = WhirlpoolLayout.key(d, WhirlpoolLayout.POOL_MINT_A),
            vaultA = WhirlpoolLayout.key(d, WhirlpoolLayout.POOL_VAULT_A),
            mintB = WhirlpoolLayout.key(d, WhirlpoolLayout.POOL_MINT_B),
            vaultB = WhirlpoolLayout.key(d, WhirlpoolLayout.POOL_VAULT_B),
        )
    }

    /** The tick array (fixed or dynamic format), or `null` if [account] is not a tick array of [owner]. */
    fun tickArray(
        account: SolanaAccount,
        owner: Pubkey = NetworkAddresses.MAINNET.orcaWhirlpools,
    ): WhirlpoolTickArray? {
        if (account.owner != owner) return null
        val d = account.data
        return when {
            WhirlpoolLayout.hasTag(d, WhirlpoolLayout.FIXED_ARRAY_TAG) -> fixedArray(d)
            WhirlpoolLayout.hasTag(d, WhirlpoolLayout.DYNAMIC_ARRAY_TAG) -> dynamicArray(d)
            else -> null
        }
    }

    private fun fixedArray(d: ByteArray): WhirlpoolTickArray? {
        if (d.size != WhirlpoolLayout.FIXED_ARRAY_SIZE) return null
        val ticks =
            List(WhirlpoolLayout.TICKS_PER_ARRAY) {
                val base = WhirlpoolLayout.FIXED_ARRAY_TICKS + it * WhirlpoolLayout.FIXED_TICK_SIZE
                WhirlpoolTick(
                    initialized = d[base + WhirlpoolLayout.FIXED_TICK_INITIALIZED].toInt() != 0,
                    liquidityNet = WhirlpoolLayout.i128(d, base + WhirlpoolLayout.FIXED_TICK_LIQUIDITY_NET),
                )
            }
        return WhirlpoolTickArray(
            whirlpool = WhirlpoolLayout.key(d, WhirlpoolLayout.FIXED_ARRAY_POOL),
            startTickIndex = WhirlpoolLayout.i32(d, WhirlpoolLayout.ARRAY_START_INDEX),
            ticks = ticks,
            dynamic = false,
        )
    }

    private fun dynamicArray(d: ByteArray): WhirlpoolTickArray? {
        if (d.size < WhirlpoolLayout.DYNAMIC_ARRAY_TICKS + WhirlpoolLayout.TICKS_PER_ARRAY) return null
        var position = WhirlpoolLayout.DYNAMIC_ARRAY_TICKS
        val ticks = ArrayList<WhirlpoolTick>(WhirlpoolLayout.TICKS_PER_ARRAY)
        repeat(WhirlpoolLayout.TICKS_PER_ARRAY) {
            when (d.getOrNull(position)?.toInt()) {
                0 -> {
                    ticks += WhirlpoolTick(false, BigInteger.ZERO)
                    position += 1
                }

                1 -> {
                    if (position + WhirlpoolLayout.FIXED_TICK_SIZE > d.size) return null
                    ticks += WhirlpoolTick(true, WhirlpoolLayout.i128(d, position + WhirlpoolLayout.DYNAMIC_TICK_LIQUIDITY_NET))
                    position += WhirlpoolLayout.FIXED_TICK_SIZE
                }

                else -> {
                    return null
                }
            }
        }
        if (position != d.size) return null
        return WhirlpoolTickArray(
            whirlpool = WhirlpoolLayout.key(d, WhirlpoolLayout.DYNAMIC_ARRAY_POOL),
            startTickIndex = WhirlpoolLayout.i32(d, WhirlpoolLayout.ARRAY_START_INDEX),
            ticks = ticks,
            dynamic = true,
        )
    }

    /** The adaptive fee oracle, or `null` if [account] is not an `Oracle` of [owner]. */
    fun oracle(
        account: SolanaAccount,
        owner: Pubkey = NetworkAddresses.MAINNET.orcaWhirlpools,
    ): WhirlpoolOracle? {
        val d = account.data
        if (account.owner != owner || d.size != WhirlpoolLayout.ORACLE_SIZE || !WhirlpoolLayout.hasTag(d, WhirlpoolLayout.ORACLE_TAG)) {
            return null
        }
        val c = WhirlpoolLayout.ORACLE_CONSTANTS
        val v = WhirlpoolLayout.ORACLE_VARIABLES
        return WhirlpoolOracle(
            whirlpool = WhirlpoolLayout.key(d, WhirlpoolLayout.ORACLE_POOL),
            tradeEnableTimestamp = WhirlpoolLayout.u64(d, WhirlpoolLayout.ORACLE_TRADE_ENABLE_TIMESTAMP),
            constants =
                WhirlpoolAdaptiveFeeConstants(
                    filterPeriod = WhirlpoolLayout.u16(d, c),
                    decayPeriod = WhirlpoolLayout.u16(d, c + 2),
                    reductionFactor = WhirlpoolLayout.u16(d, c + 4),
                    adaptiveFeeControlFactor = WhirlpoolLayout.u32(d, c + 6),
                    maxVolatilityAccumulator = WhirlpoolLayout.u32(d, c + 10),
                    tickGroupSize = WhirlpoolLayout.u16(d, c + 14),
                    majorSwapThresholdTicks = WhirlpoolLayout.u16(d, c + 16),
                ),
            variables =
                WhirlpoolAdaptiveFeeVariables(
                    lastReferenceUpdateTimestamp = WhirlpoolLayout.i64(d, v),
                    lastMajorSwapTimestamp = WhirlpoolLayout.i64(d, v + 8),
                    volatilityReference = WhirlpoolLayout.u32(d, v + 16),
                    tickGroupIndexReference = WhirlpoolLayout.i32(d, v + 20),
                    volatilityAccumulator = WhirlpoolLayout.u32(d, v + 24),
                ),
        )
    }
}
