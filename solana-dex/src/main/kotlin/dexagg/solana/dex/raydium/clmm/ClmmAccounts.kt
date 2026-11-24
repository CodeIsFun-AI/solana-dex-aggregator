package dexagg.solana.dex.raydium.clmm

import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.SolanaAccount
import java.math.BigInteger

/** The fields of a Raydium CLMM `PoolState` that the swap needs. */
data class ClmmPoolState(
    val ammConfig: Pubkey,
    val mintA: Pubkey,
    val mintB: Pubkey,
    val vaultA: Pubkey,
    val vaultB: Pubkey,
    val mintDecimalsA: Int,
    val mintDecimalsB: Int,
    val tickSpacing: Int,
    /** The liquidity now in range (u128). */
    val liquidity: BigInteger,
    /** The square root of the price, Q64.64 (u128). */
    val sqrtPriceX64: BigInteger,
    val tickCurrent: Int,
    /** The status bit mask; bit 4 switches swaps off. */
    val status: Int,
    /** The time (seconds) the pool opens. */
    val openTime: BigInteger,
    /** The 1024-bit tick array bitmap of the pool, as a number (bit 0 is the lowest bit of the first word). */
    val tickArrayBitmap: BigInteger,
    /** Which token pays the fee (0 = the input token, 1 = token 0 only, 2 = token 1 only). */
    val feeOn: Int = 0,
    /** True if the dynamic fee data of the pool is not all zero (the dynamic fee is on). */
    val dynamicFeeOn: Boolean = false,
)

/** The fields of a Raydium CLMM `AmmConfig`. Rates are in parts per million. */
data class ClmmAmmConfig(
    val index: Int,
    val protocolFeeRate: Long,
    val tradeFeeRate: Long,
    val tickSpacing: Int,
    val fundFeeRate: Long,
)

/** One tick of a tick array. */
data class ClmmTick(
    val tick: Int,
    /** The liquidity added (or removed, if negative) when the price crosses this tick upwards (i128). */
    val liquidityNet: BigInteger,
    /** True if any position uses this tick (its gross liquidity is not zero). */
    val initialized: Boolean,
    /** True if limit orders sit on this tick (`orders_amount` or `part_filled_orders_remaining` is not zero). */
    val hasLimitOrders: Boolean = false,
) {
    /** The program's `is_initialized`: the tick has liquidity or limit orders. */
    val isInitialized: Boolean get() = initialized || hasLimitOrders
}

/** A decoded `TickArrayState`: 60 ticks from [startTickIndex]. */
data class ClmmTickArray(
    val poolId: Pubkey,
    val startTickIndex: Int,
    val ticks: List<ClmmTick>,
    val initializedTickCount: Int,
)

/**
 * A decoded `TickArrayBitmapExtension`. The two lists have 14 groups of 512 bits each, as numbers (bit 0 is the
 * lowest bit of the first word of the group).
 */
class ClmmBitmapExtension(
    val poolId: Pubkey,
    val positive: List<BigInteger>,
    val negative: List<BigInteger>,
)

/**
 * Decoders of the Raydium CLMM accounts. Each checks the owner, the data size, and the Anchor discriminator first,
 * and gives `null` for any account that fails a check. None of them throws for bad chain data.
 */
object ClmmDecoder {
    private fun checked(
        account: SolanaAccount,
        owner: Pubkey,
        size: Int,
        tag: ByteArray,
    ): ByteArray? = account.data.takeIf { account.owner == owner && it.size == size && ClmmLayout.hasTag(it, tag) }

    /** The pool state, or `null` if [account] is not a CLMM `PoolState` of [owner]. */
    fun pool(
        account: SolanaAccount,
        owner: Pubkey = NetworkAddresses.MAINNET.raydiumClmm,
    ): ClmmPoolState? {
        val d = checked(account, owner, ClmmLayout.POOL_SIZE, ClmmLayout.POOL_TAG) ?: return null
        return ClmmPoolState(
            ammConfig = ClmmLayout.key(d, ClmmLayout.POOL_AMM_CONFIG),
            mintA = ClmmLayout.key(d, ClmmLayout.POOL_MINT_0),
            mintB = ClmmLayout.key(d, ClmmLayout.POOL_MINT_1),
            vaultA = ClmmLayout.key(d, ClmmLayout.POOL_VAULT_0),
            vaultB = ClmmLayout.key(d, ClmmLayout.POOL_VAULT_1),
            mintDecimalsA = d[ClmmLayout.POOL_DECIMALS_0].toInt() and 0xff,
            mintDecimalsB = d[ClmmLayout.POOL_DECIMALS_1].toInt() and 0xff,
            tickSpacing = ClmmLayout.u16(d, ClmmLayout.POOL_TICK_SPACING),
            liquidity = ClmmLayout.u128(d, ClmmLayout.POOL_LIQUIDITY),
            sqrtPriceX64 = ClmmLayout.u128(d, ClmmLayout.POOL_SQRT_PRICE),
            tickCurrent = ClmmLayout.i32(d, ClmmLayout.POOL_TICK_CURRENT),
            status = d[ClmmLayout.POOL_STATUS].toInt() and 0xff,
            openTime = ClmmLayout.u64(d, ClmmLayout.POOL_OPEN_TIME),
            tickArrayBitmap = ClmmLayout.leUnsigned(d, ClmmLayout.POOL_TICK_ARRAY_BITMAP, ClmmLayout.POOL_BITMAP_BYTES),
            feeOn = d[ClmmLayout.POOL_FEE_ON].toInt() and 0xff,
            dynamicFeeOn =
                (ClmmLayout.POOL_DYNAMIC_FEE_INFO until ClmmLayout.POOL_DYNAMIC_FEE_INFO + ClmmLayout.POOL_DYNAMIC_FEE_INFO_BYTES)
                    .any { d[it].toInt() != 0 },
        )
    }

    /** The `AmmConfig`, or `null` if [account] is not one of [owner]. */
    fun config(
        account: SolanaAccount,
        owner: Pubkey = NetworkAddresses.MAINNET.raydiumClmm,
    ): ClmmAmmConfig? {
        val d = checked(account, owner, ClmmLayout.CONFIG_SIZE, ClmmLayout.CONFIG_TAG) ?: return null
        return ClmmAmmConfig(
            index = ClmmLayout.u16(d, ClmmLayout.CONFIG_INDEX),
            protocolFeeRate = ClmmLayout.u32(d, ClmmLayout.CONFIG_PROTOCOL_FEE_RATE),
            tradeFeeRate = ClmmLayout.u32(d, ClmmLayout.CONFIG_TRADE_FEE_RATE),
            tickSpacing = ClmmLayout.u16(d, ClmmLayout.CONFIG_TICK_SPACING),
            fundFeeRate = ClmmLayout.u32(d, ClmmLayout.CONFIG_FUND_FEE_RATE),
        )
    }

    /** The tick array, or `null` if [account] is not a `TickArrayState` of [owner]. */
    fun tickArray(
        account: SolanaAccount,
        owner: Pubkey = NetworkAddresses.MAINNET.raydiumClmm,
    ): ClmmTickArray? {
        val d = checked(account, owner, ClmmLayout.TICK_ARRAY_SIZE, ClmmLayout.TICK_ARRAY_TAG) ?: return null
        val ticks =
            List(ClmmLayout.TICKS_PER_ARRAY) {
                val base = ClmmLayout.TICK_ARRAY_TICKS + it * ClmmLayout.TICK_STATE_SIZE
                ClmmTick(
                    tick = ClmmLayout.i32(d, base + ClmmLayout.TICK_INDEX),
                    liquidityNet = ClmmLayout.i128(d, base + ClmmLayout.TICK_LIQUIDITY_NET),
                    initialized = ClmmLayout.u128(d, base + ClmmLayout.TICK_LIQUIDITY_GROSS).signum() != 0,
                    hasLimitOrders =
                        ClmmLayout.u64(d, base + ClmmLayout.TICK_ORDERS_AMOUNT).signum() != 0 ||
                            ClmmLayout.u64(d, base + ClmmLayout.TICK_PART_FILLED_ORDERS_REMAINING).signum() != 0,
                )
            }
        return ClmmTickArray(
            poolId = ClmmLayout.key(d, ClmmLayout.TICK_ARRAY_POOL),
            startTickIndex = ClmmLayout.i32(d, ClmmLayout.TICK_ARRAY_START_INDEX),
            ticks = ticks,
            initializedTickCount = d[ClmmLayout.TICK_ARRAY_INITIALIZED_COUNT].toInt() and 0xff,
        )
    }

    /** The tick array bitmap extension, or `null` if [account] is not one of [owner]. */
    fun bitmapExtension(
        account: SolanaAccount,
        owner: Pubkey = NetworkAddresses.MAINNET.raydiumClmm,
    ): ClmmBitmapExtension? {
        val d = checked(account, owner, ClmmLayout.EXTENSION_SIZE, ClmmLayout.EXTENSION_TAG) ?: return null

        fun groups(start: Int) =
            List(ClmmLayout.EXTENSION_GROUPS) {
                ClmmLayout.leUnsigned(d, start + it * ClmmLayout.EXTENSION_GROUP_BYTES, ClmmLayout.EXTENSION_GROUP_BYTES)
            }
        return ClmmBitmapExtension(
            poolId = ClmmLayout.key(d, ClmmLayout.EXTENSION_POOL),
            positive = groups(ClmmLayout.EXTENSION_BITMAPS),
            negative = groups(ClmmLayout.EXTENSION_BITMAPS + ClmmLayout.EXTENSION_GROUPS * ClmmLayout.EXTENSION_GROUP_BYTES),
        )
    }
}
