package dexagg.solana.dex.orca.whirlpools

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

/** The fixed data of a Whirlpool: the common keys, the config address, the tick spacing, and the fee tier index. */
data class OrcaWhirlpoolsStatic(
    override val address: Pubkey,
    override val mintA: Pubkey,
    override val mintB: Pubkey,
    override val vaultA: Pubkey,
    override val vaultB: Pubkey,
    val config: Pubkey,
    val tickSpacing: Int,
    val feeTierIndex: Int,
) : PoolStatic {
    /** True if the pool has an adaptive fee tier, so it has an oracle account. */
    val usesAdaptiveFee: Boolean get() = feeTierIndex != tickSpacing
}

/**
 * The adapter of Orca Whirlpools (architecture.md 6.4 and 6.5). Mint A is `token_mint_a`, mint B is `token_mint_b`.
 * [nextTickArrays] is how many tick arrays [liveAccounts] names in each direction after the current one (default 3).
 *
 * This part decodes the accounts and names the live accounts. The swap math and [buildPool] come with
 * SOLANADEXA-52; until then [buildPool] gives a failure and [spotPrice] gives `null`.
 * Every function gives `null` or a failure for broken data; none of them throws for bad chain data.
 */
class OrcaWhirlpoolsAdapter(
    private val nextTickArrays: Int = DEFAULT_NEXT_TICK_ARRAYS,
) : DexAdapter {
    init {
        require(nextTickArrays >= 0) { "The number of next tick arrays cannot be negative: $nextTickArrays." }
    }

    override val dexName: String = "Orca Whirlpools"
    override val programId: Pubkey = PROGRAM_ID
    override val discovery: PoolDiscovery =
        PoolDiscovery(
            WhirlpoolLayout.POOL_SIZE,
            WhirlpoolLayout.POOL_TAG,
            WhirlpoolLayout.KEYS_OFFSET,
            WhirlpoolLayout.KEYS_LENGTH,
        )

    override fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic? {
        val pool = WhirlpoolDecoder.pool(account, programId) ?: return null
        return OrcaWhirlpoolsStatic(
            address,
            pool.mintA,
            pool.mintB,
            pool.vaultA,
            pool.vaultB,
            pool.config,
            pool.tickSpacing,
            pool.feeTierIndex,
        )
    }

    /**
     * The live accounts, in this order: vault A, vault B, the tick array at the current start index, the next
     * [nextTickArrays] start indexes upwards, the next ones downwards, and the oracle if the pool has an adaptive
     * fee. Arrays outside the tick range of the program are left out. An array that does not exist has no
     * liquidity; the indexer reads it as missing. [lastAccounts] is not needed here.
     */
    override fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey> {
        val fixed = listOf(static.vaultA, static.vaultB)
        val pool = WhirlpoolDecoder.pool(poolAccount, programId)
        if (pool == null || pool.tickSpacing == 0) return fixed
        val arrays =
            WhirlpoolTickArrays
                .startIndexes(pool.tickCurrentIndex, pool.tickSpacing, nextTickArrays)
                .map { WhirlpoolTickArrays.tickArrayAddress(static.address, it, programId) }
        val oracle = if (pool.usesAdaptiveFee) listOf(WhirlpoolTickArrays.oracleAddress(static.address, programId)) else emptyList()
        return fixed + arrays + oracle
    }

    /** Not built yet (SOLANADEXA-52). */
    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult = BuildResult.Failed("The Orca Whirlpools swap math is not built yet (SOLANADEXA-52).")

    override fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys? {
        if (slice.size < WhirlpoolLayout.KEYS_LENGTH) return null

        fun at(offset: Int) = WhirlpoolLayout.key(slice, offset - WhirlpoolLayout.KEYS_OFFSET)
        return PoolKeys(
            address,
            dexName,
            at(WhirlpoolLayout.POOL_MINT_A),
            at(WhirlpoolLayout.POOL_MINT_B),
            at(WhirlpoolLayout.POOL_VAULT_A),
            at(WhirlpoolLayout.POOL_VAULT_B),
        )
    }

    /** Not built yet (SOLANADEXA-63). */
    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? = null

    companion object {
        /** How many tick arrays are read in each direction after the current one (architecture.md 6.5). */
        const val DEFAULT_NEXT_TICK_ARRAYS = 3

        /** The Orca Whirlpools program address. */
        val PROGRAM_ID: Pubkey = Pubkey.fromBase58("whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc")
    }
}
