package dexagg.solana.dex.raydium.clmm

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolDiscovery
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.pool.SolanaPool
import java.math.BigInteger

/** The fixed data of a Raydium CLMM pool: the common keys, the `AmmConfig` address, the decimals, and the tick spacing. */
data class RaydiumClmmStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
    val ammConfig: Pubkey,
    val mintDecimalsA: Int,
    val mintDecimalsB: Int,
    val tickSpacing: Int,
) : PoolStatic

/**
 * The adapter of Raydium CLMM (architecture.md 6.4 and 6.5). Mint A is token 0, mint B is token 1.
 * [nextTickArrays] is how many initialized tick arrays [liveAccounts] names in each direction (default 3).
 * [network] decides the program address and every address derived from it (architecture.md 13.2).
 *
 * It decodes the accounts, names the live accounts, and builds the pool with the plain exact-input swap of the
 * program (ADR-017). [spotPrice] gives the price from the square root price.
 * Every function gives `null` or a failure for broken data; none of them throws for bad chain data.
 */
class RaydiumClmmAdapter(
    private val nextTickArrays: Int = DEFAULT_NEXT_TICK_ARRAYS,
    private val network: Network = Network.MAINNET,
) : DexAdapter {
    init {
        require(nextTickArrays >= 0) { "The number of next tick arrays cannot be negative: $nextTickArrays." }
    }

    override val dexName: String = "Raydium CLMM"
    override val programId: Pubkey = NetworkAddresses.of(network).raydiumClmm
    override val discovery: PoolDiscovery =
        PoolDiscovery(ClmmLayout.POOL_SIZE, ClmmLayout.POOL_TAG, ClmmLayout.KEYS_OFFSET, ClmmLayout.KEYS_LENGTH)

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        val pool = ClmmDecoder.pool(account, programId) ?: return null
        return RaydiumClmmStatic(
            address,
            pool.mintA,
            pool.mintB,
            pool.vaultA,
            pool.vaultB,
            pool.ammConfig,
            pool.mintDecimalsA,
            pool.mintDecimalsB,
            pool.tickSpacing,
        )
    }

    /**
     * The live accounts, in this order: vault A, vault B, `AmmConfig`, the bitmap extension, the tick array of the
     * current price, then the next initialized tick arrays above it, then the next ones below it.
     *
     * The tick arrays come from the bitmap of the pool account and, for arrays outside its range, from the bitmap
     * extension in [lastAccounts] (the last read of this pool, ADR-016). Without a valid extension there, only the
     * arrays of the pool bitmap are named.
     */
    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> {
        val extensionAddress = ClmmTickArrays.bitmapExtensionAddress(static.address, programId)
        val fixed =
            listOfNotNull(static.vaultA, static.vaultB, (static as? RaydiumClmmStatic)?.ammConfig, extensionAddress)
        val pool = ClmmDecoder.pool(poolAccount, programId)
        if (pool == null || pool.tickSpacing == 0) return fixed
        val extension = decodeExtension(lastAccounts[extensionAddress], static.address)
        val current = ClmmTickArrays.startIndex(pool.tickCurrent, pool.tickSpacing)

        fun next(up: Boolean) =
            ClmmTickArrays.nextInitialized(current, up, nextTickArrays, pool.tickSpacing, pool.tickArrayBitmap, extension)
        val starts = listOf(current) + next(true) + next(false)
        return fixed + starts.map { ClmmTickArrays.tickArrayAddress(static.address, it, programId) }
    }

    private fun decodeExtension(
        account: SolanaAccount?,
        pool: Pubkey,
    ): ClmmBitmapExtension? = account?.let { ClmmDecoder.bitmapExtension(it, programId) }?.takeIf { it.poolId == pool }

    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        val pool =
            ClmmDecoder.pool(poolAccount, programId) ?: return BuildResult.Failed("The pool account is not a Raydium CLMM pool account.")
        if ((pool.status and SWAP_DISABLED_MASK) != 0) {
            return BuildResult.Failed("Swaps are switched off in the pool status ${pool.status}.")
        }
        if (BigInteger.valueOf(context.chainTime.epochSecond) <= pool.openTime) {
            return BuildResult.Failed("The pool opens at ${pool.openTime} (seconds) and is not open yet.")
        }
        if (pool.feeOn != 0) {
            return BuildResult.Failed("The pool takes the fee from a fixed token (fee_on ${pool.feeOn}); this is not supported (ADR-017).")
        }
        if (pool.dynamicFeeOn) return BuildResult.Failed("The pool uses the dynamic fee; this is not supported (ADR-017).")
        if (pool.tickSpacing == 0) return BuildResult.Failed("The tick spacing of the pool is 0.")
        if (pool.sqrtPriceX64 < ClmmSqrtMath.MIN_SQRT_PRICE_X64 || pool.sqrtPriceX64 >= ClmmSqrtMath.MAX_SQRT_PRICE_X64) {
            return BuildResult.Failed("The square root price of the pool is out of range.")
        }
        val config =
            accounts[pool.ammConfig]?.let { ClmmDecoder.config(it, programId) }
                ?: return BuildResult.Failed("The AmmConfig account is missing or is not a Raydium CLMM AmmConfig.")
        if (config.tradeFeeRate >= ClmmSqrtMath.FEE_RATE_DENOMINATOR) {
            return BuildResult.Failed("The trade fee rate ${config.tradeFeeRate} is not valid.")
        }
        val extension =
            decodeExtension(accounts[ClmmTickArrays.bitmapExtensionAddress(static.address, programId)], static.address)
        val current = ClmmTickArrays.startIndex(pool.tickCurrent, pool.tickSpacing)
        val math =
            RaydiumClmmMath(
                pool.sqrtPriceX64,
                pool.liquidity,
                pool.tickCurrent,
                pool.tickSpacing,
                config.tradeFeeRate,
                ladder(static.address, pool, current, extension, accounts, up = false),
                ladder(static.address, pool, current, extension, accounts, up = true),
            )
        return BuildResult.Built(
            SolanaPool(
                static.address,
                dexName,
                static.mintA,
                static.mintB,
                context.mintDataA,
                context.mintDataB,
                context.dataTime,
                context.epoch,
                math,
            ),
        )
    }

    /**
     * The tick arrays of one direction, in the order of the program: the array of the current price if the bitmap marks
     * it, else the next marked one; then the next marked ones. It stops at the first array that is not in [accounts]
     * (or is not a tick array of this pool at that start index), so the swap never jumps over it (ADR-016).
     */
    private fun ladder(
        poolAddress: Pubkey,
        pool: ClmmPoolState,
        current: Long,
        extension: ClmmBitmapExtension?,
        accounts: Map<Pubkey, SolanaAccount?>,
        up: Boolean,
    ): ClmmLadder {
        fun nextAfter(start: Long) =
            ClmmTickArrays.nextInitialized(start, up, 1, pool.tickSpacing, pool.tickArrayBitmap, extension).firstOrNull()

        val startsInPoolArray = ClmmTickArrays.isInitialized(current, pool.tickSpacing, pool.tickArrayBitmap, extension)
        var start: Long? = if (startsInPoolArray) current else nextAfter(current)
        val arrays = mutableListOf<ClmmTickArray>()
        while (start != null) {
            val account = accounts[ClmmTickArrays.tickArrayAddress(poolAddress, start, programId)] ?: break
            val array = ClmmDecoder.tickArray(account, programId) ?: break
            if (array.poolId != poolAddress || array.startTickIndex.toLong() != start) break
            arrays += array
            start = nextAfter(start)
        }
        return if (arrays.isEmpty()) ClmmLadder.EMPTY else ClmmLadder(startsInPoolArray, arrays)
    }

    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? {
        if (slice.size < ClmmLayout.KEYS_LENGTH) return null

        fun at(offset: Int) = ClmmLayout.key(slice, offset - ClmmLayout.KEYS_OFFSET)
        return PoolKeys(
            address,
            dexName,
            at(ClmmLayout.POOL_MINT_0),
            at(ClmmLayout.POOL_MINT_1),
            at(ClmmLayout.POOL_VAULT_0),
            at(ClmmLayout.POOL_VAULT_1),
        )
    }

    /**
     * The price from the square root price of the pool account: `sqrtPrice² / 2^128` (the vault amounts are not used,
     * because they are wrong for a concentrated pool). `null` if the account is not a pool, swaps are switched off, or
     * the square root price is zero or out of range. For USD prices only, never for swap math.
     */
    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? {
        val pool = ClmmDecoder.pool(poolAccount, programId) ?: return null
        if ((pool.status and SWAP_DISABLED_MASK) != 0) return null
        val sqrt = pool.sqrtPriceX64
        if (sqrt < ClmmSqrtMath.MIN_SQRT_PRICE_X64 || sqrt >= ClmmSqrtMath.MAX_SQRT_PRICE_X64) return null
        return PriceFraction(sqrt * sqrt, BigInteger.ONE.shiftLeft(2 * Q64_BITS))
    }

    companion object {
        private const val Q64_BITS = 64

        /** Bit 4 of the pool status switches swaps off (`PoolStatusBitIndex::Swap`). */
        private const val SWAP_DISABLED_MASK = 1 shl 4

        /** How many initialized tick arrays are read in each direction (architecture.md 6.5). */
        const val DEFAULT_NEXT_TICK_ARRAYS = 3
    }
}
