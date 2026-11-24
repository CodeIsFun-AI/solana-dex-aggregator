package dexagg.solana.dex.orca.whirlpools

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
 * [network] decides the program address and every address derived from it (architecture.md 13.2).
 *
 * It decodes the accounts, names the live accounts, and builds the pool with the exact-input swap of the program
 * (static and adaptive fee, both tick array formats). [spotPrice] gives the price from the square root price.
 * Every function gives `null` or a failure for broken data; none of them throws for bad chain data.
 */
class OrcaWhirlpoolsAdapter(
    private val nextTickArrays: Int = DEFAULT_NEXT_TICK_ARRAYS,
    private val network: Network = Network.MAINNET,
) : DexAdapter {
    init {
        require(nextTickArrays >= 0) { "The number of next tick arrays cannot be negative: $nextTickArrays." }
    }

    override val dexName: String = "Orca Whirlpools"
    override val programId: Pubkey = NetworkAddresses.of(network).orcaWhirlpools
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

    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        val pool =
            WhirlpoolDecoder.pool(poolAccount, programId)
                ?: return BuildResult.Failed("The pool account is not a Whirlpool account.")
        if (pool.tickSpacing == 0) return BuildResult.Failed("The tick spacing of the pool is 0.")
        if (pool.sqrtPrice < WhirlpoolTickMath.MIN_SQRT_PRICE || pool.sqrtPrice > WhirlpoolTickMath.MAX_SQRT_PRICE) {
            return BuildResult.Failed("The square root price of the pool is out of range.")
        }
        if (pool.feeRate >= MAX_FEE_RATE_EXCLUSIVE) return BuildResult.Failed("The fee rate ${pool.feeRate} is not valid.")
        val chainSeconds = context.chainTime.epochSecond
        val adaptive =
            if (pool.usesAdaptiveFee) {
                val oracle =
                    accounts[WhirlpoolTickArrays.oracleAddress(static.address, programId)]
                        ?.let { WhirlpoolDecoder.oracle(it, programId) }
                        ?.takeIf { it.whirlpool == static.address }
                        ?: return BuildResult.Failed("The oracle account of the adaptive fee pool is missing or not valid.")
                if (oracle.tradeEnableTimestamp > BigInteger.valueOf(chainSeconds)) {
                    return BuildResult.Failed("Trading in the pool starts at ${oracle.tradeEnableTimestamp} (seconds) and has not started.")
                }
                WhirlpoolAdaptiveInput(oracle, chainSeconds)
            } else {
                null
            }
        val math =
            OrcaWhirlpoolsMath(
                pool.sqrtPrice,
                pool.liquidity,
                pool.tickCurrentIndex,
                pool.tickSpacing,
                pool.feeRate.toLong(),
                ladder(static.address, pool, accounts, up = false),
                ladder(static.address, pool, accounts, up = true),
                adaptive,
            )
        if (!math.feeReady()) return BuildResult.Failed("The adaptive fee of the pool cannot be computed at the chain time.")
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
     * The tick arrays of one direction in the order of the program: the array of the current tick (for a swap up, of
     * the current tick plus one tick spacing), then the next ones in the direction. It stops at the first array that
     * is missing or is not a tick array of this pool at that start index, so a missing array has no liquidity.
     */
    private fun ladder(
        poolAddress: Pubkey,
        pool: WhirlpoolState,
        accounts: Map<Pubkey, SolanaAccount?>,
        up: Boolean,
    ): List<WhirlpoolTickArray> {
        val span = WhirlpoolTickArrays.ticksPerArray(pool.tickSpacing)
        var start = WhirlpoolTickArrays.startIndex(pool.tickCurrentIndex + if (up) pool.tickSpacing else 0, pool.tickSpacing)
        val arrays = mutableListOf<WhirlpoolTickArray>()
        while (WhirlpoolTickArrays.isValidStart(start, pool.tickSpacing)) {
            val account = accounts[WhirlpoolTickArrays.tickArrayAddress(poolAddress, start, programId)] ?: break
            val array = WhirlpoolDecoder.tickArray(account, programId) ?: break
            if (array.whirlpool != poolAddress || array.startTickIndex.toLong() != start) break
            arrays += array
            start += if (up) span else -span
        }
        return arrays
    }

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

    /**
     * The price from the square root price of the pool account: `sqrtPrice² / 2^128` (the vault amounts are not used,
     * because they are wrong for a concentrated pool). `null` if the account is not a Whirlpool or the square root
     * price is zero. For USD prices only, never for swap math.
     */
    override fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction? {
        val sqrt = WhirlpoolDecoder.pool(poolAccount, programId)?.sqrtPrice ?: return null
        if (sqrt.signum() <= 0) return null
        return PriceFraction(sqrt * sqrt, BigInteger.ONE.shiftLeft(2 * Q64_BITS))
    }

    companion object {
        private const val Q64_BITS = 64

        /** How many tick arrays are read in each direction after the current one (architecture.md 6.5). */
        const val DEFAULT_NEXT_TICK_ARRAYS = 3

        /** The fee rate is in parts per million and must be below this (the program allows at most 60,000). */
        private const val MAX_FEE_RATE_EXCLUSIVE = 1_000_000
    }
}
