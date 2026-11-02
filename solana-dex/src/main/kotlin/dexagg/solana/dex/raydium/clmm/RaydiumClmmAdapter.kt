package dexagg.solana.dex.raydium.clmm

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolDiscovery
import dexagg.solana.dex.pool.PoolKeys
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.PriceFraction
import dexagg.solana.dex.pool.SolanaAccount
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
 *
 * This part decodes the accounts and names the live accounts. The swap math and [buildPool] come with
 * SOLANADEXA-50; until then [buildPool] gives a failure and [spotPrice] gives `null`.
 * Every function gives `null` or a failure for broken data; none of them throws for bad chain data.
 */
class RaydiumClmmAdapter(
    private val nextTickArrays: Int = DEFAULT_NEXT_TICK_ARRAYS,
) : DexAdapter {
    init {
        require(nextTickArrays >= 0) { "The number of next tick arrays cannot be negative: $nextTickArrays." }
    }

    override val dexName: String = "Raydium CLMM"
    override val programId: Pubkey = PROGRAM_ID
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
     * The tick arrays come from the bitmap of the pool account only. The extension is not read yet at this point, so
     * arrays outside the range of the pool bitmap are not named. To name them too, read the extension first and use
     * the overload with the extension account.
     */
    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
    ): List<Pubkey> = liveAccounts(static, poolAccount, null)

    /** Like [liveAccounts], and the arrays outside the pool bitmap are found with [bitmapExtension] (if it is a valid one). */
    fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        bitmapExtension: SolanaAccount?,
    ): List<Pubkey> {
        val fixed =
            listOfNotNull(
                static.vaultA,
                static.vaultB,
                (static as? RaydiumClmmStatic)?.ammConfig,
                ClmmTickArrays.bitmapExtensionAddress(static.address, programId),
            )
        val pool = ClmmDecoder.pool(poolAccount, programId)
        if (pool == null || pool.tickSpacing == 0) return fixed
        val extension = bitmapExtension?.let { ClmmDecoder.bitmapExtension(it, programId) }
        val current = ClmmTickArrays.startIndex(pool.tickCurrent, pool.tickSpacing)

        fun next(up: Boolean) =
            ClmmTickArrays.nextInitialized(current, up, nextTickArrays, pool.tickSpacing, pool.tickArrayBitmap, extension)
        val starts = listOf(current) + next(true) + next(false)
        return fixed + starts.map { ClmmTickArrays.tickArrayAddress(static.address, it, programId) }
    }

    /** Not built yet: the swap math and the pool build come with SOLANADEXA-50. */
    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult = BuildResult.Failed("The Raydium CLMM swap math is not built yet (SOLANADEXA-50).")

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

    /** Not built yet (SOLANADEXA-50). */
    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? = null

    companion object {
        /** How many initialized tick arrays are read in each direction (architecture.md 6.5). */
        const val DEFAULT_NEXT_TICK_ARRAYS = 3

        /** The Raydium CLMM program address. */
        val PROGRAM_ID: Pubkey = Pubkey.fromBase58("CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK")
    }
}
