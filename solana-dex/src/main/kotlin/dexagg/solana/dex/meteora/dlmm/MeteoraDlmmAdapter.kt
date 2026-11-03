package dexagg.solana.dex.meteora.dlmm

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

/** The fixed data of a DLMM pair: the common keys (token X is mint A, reserve X is vault A) and the bin step. */
data class MeteoraDlmmStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
    val binStep: Int,
) : PoolStatic

/**
 * The adapter of Meteora DLMM (architecture.md 6.4 and 6.5). Mint A is `token_x_mint`, mint B is `token_y_mint`.
 * [nextBinArrays] is how many bin arrays with liquidity [liveAccounts] names in each direction after the active one
 * (default 3).
 *
 * This part decodes the accounts and names the live accounts. The swap math and [buildPool] come with
 * SOLANADEXA-54; until then [buildPool] gives a failure and [spotPrice] gives `null`.
 * Every function gives `null` or a failure for broken data; none of them throws for bad chain data.
 */
class MeteoraDlmmAdapter(
    private val nextBinArrays: Int = DEFAULT_NEXT_BIN_ARRAYS,
) : DexAdapter {
    init {
        require(nextBinArrays >= 0) { "The number of next bin arrays cannot be negative: $nextBinArrays." }
    }

    override val dexName: String = "Meteora DLMM"
    override val programId: Pubkey = PROGRAM_ID
    override val discovery: PoolDiscovery =
        PoolDiscovery(DlmmLayout.PAIR_SIZE, DlmmLayout.PAIR_TAG, DlmmLayout.KEYS_OFFSET, DlmmLayout.KEYS_LENGTH)

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        val pair = DlmmDecoder.pair(account, programId) ?: return null
        return MeteoraDlmmStatic(address, pair.mintX, pair.mintY, pair.reserveX, pair.reserveY, pair.binStep)
    }

    /**
     * The live accounts, in this order: reserve X, reserve Y, the bitmap extension address, the bin array of the
     * active bin, the next [nextBinArrays] bin arrays with liquidity upwards, then the next ones downwards. The
     * bitmap extension exists only for some pairs; the indexer reads a missing one as missing. The next arrays come
     * from the pair bitmap, and from the extension in [lastAccounts] (the last read of this pair, ADR-016) if it is
     * there and is valid. Without it, only arrays inside the pair bitmap are named.
     */
    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> {
        val extensionAddress = DlmmBinArrays.bitmapExtensionAddress(static.address, programId)
        val fixed = listOf(static.vaultA, static.vaultB, extensionAddress)
        val pair = DlmmDecoder.pair(poolAccount, programId) ?: return fixed
        val active = DlmmBinArrays.indexOfBin(pair.activeId)
        if (active < DlmmBinArrays.MIN_INDEX || active > DlmmBinArrays.MAX_INDEX) return fixed
        val extension =
            lastAccounts[extensionAddress]
                ?.let { DlmmDecoder.bitmapExtension(it, programId) }
                ?.takeIf { it.lbPair == static.address }

        fun next(up: Boolean) = DlmmBinArrays.nextWithLiquidity(active, up, nextBinArrays, pair.binArrayBitmap, extension)
        val indexes = listOf(active) + next(true) + next(false)
        return fixed + indexes.map { DlmmBinArrays.binArrayAddress(static.address, it, programId) }
    }

    /** Not built yet (SOLANADEXA-54). */
    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult = BuildResult.Failed("The Meteora DLMM swap math is not built yet (SOLANADEXA-54).")

    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? {
        if (slice.size < DlmmLayout.KEYS_LENGTH) return null

        fun at(offset: Int) = DlmmLayout.key(slice, offset - DlmmLayout.KEYS_OFFSET)
        return PoolKeys(
            address,
            dexName,
            at(DlmmLayout.PAIR_MINT_X),
            at(DlmmLayout.PAIR_MINT_Y),
            at(DlmmLayout.PAIR_RESERVE_X),
            at(DlmmLayout.PAIR_RESERVE_Y),
        )
    }

    /** Not built yet (a later task). */
    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? = null

    companion object {
        /** How many bin arrays with liquidity are read in each direction after the active one (architecture.md 6.5). */
        const val DEFAULT_NEXT_BIN_ARRAYS = 3

        /** The Meteora DLMM program address. */
        val PROGRAM_ID: Pubkey = Pubkey.fromBase58("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo")
    }
}
