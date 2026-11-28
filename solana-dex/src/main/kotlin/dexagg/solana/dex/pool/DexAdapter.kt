package dexagg.solana.dex.pool

import dexagg.solana.dex.keys.Network
import dexagg.solana.dex.keys.NetworkAddresses
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.meteora.dlmm.MeteoraDlmmAdapter
import dexagg.solana.dex.orca.whirlpools.OrcaWhirlpoolsAdapter
import dexagg.solana.dex.raydium.amm.RaydiumAmmNetworkAdapter
import dexagg.solana.dex.raydium.clmm.RaydiumClmmAdapter
import dexagg.solana.dex.raydium.cpmm.RaydiumCpmmNetworkAdapter
import dexagg.solana.dex.token.MintData
import java.math.BigInteger
import java.time.Instant

/** A Solana account as the adapters see it. The indexer reads it; the adapters only decode it. */
class SolanaAccount(
    val owner: Pubkey,
    val data: ByteArray,
)

/** The fixed data of a pool (architecture.md 6.4). Each DEX adds its own fixed data in its implementation. */
interface PoolStatic {
    val address: Pubkey
    val mintA: Pubkey
    val mintB: Pubkey
    val vaultA: Pubkey
    val vaultB: Pubkey
}

/** What the indexer gives to [DexAdapter.buildPool] (architecture.md 6.4). */
data class BuildContext(
    val epoch: Long,
    val chainTime: Instant,
    val dataTime: Instant,
    val mintDataA: MintData,
    val mintDataB: MintData,
    /** The slot of the Clock sysvar of the same call. `null` only when a caller has no slot (tests); see 6.4. */
    val slot: Long? = null,
)

/** The result of [DexAdapter.buildPool]. */
sealed interface BuildResult {
    /** The pool was built. */
    data class Built(
        val pool: SolanaPool,
    ) : BuildResult

    /** The pool cannot swap now or its data is not usable. It is not published. */
    data class Failed(
        val reason: String,
    ) : BuildResult
}

/** The pool account filter of a DEX scan: data size, type tag (8 bytes, or `null`), and the slice of the pool keys. */
class PoolDiscovery(
    val dataSize: Int,
    val typeTag: ByteArray?,
    val sliceOffset: Int,
    val sliceLength: Int,
)

/** The keys of a pool, as found by a scan (architecture.md 6.4). */
data class PoolKeys(
    val address: Pubkey,
    val dex: String,
    val mintA: Pubkey,
    val mintB: Pubkey,
    val vaultA: Pubkey,
    val vaultB: Pubkey,
)

/** An exact price fraction: [numerator] / [denominator]. */
data class PriceFraction(
    val numerator: BigInteger,
    val denominator: BigInteger,
)

/** The contract of one DEX (architecture.md 6.4). The core knows no adapter; the indexer uses [DexAdapters]. */
interface DexAdapter {
    /** The display name (architecture.md 6.5). */
    val dexName: String

    /** The DEX program address. */
    val programId: Pubkey

    /** The pool account filter of this DEX (architecture.md 6.7). */
    val discovery: PoolDiscovery

    /** The fixed data of the pool, or `null` if [account] is not a pool of this DEX (wrong owner, size, or type tag). */
    fun decodePool(
        address: Pubkey,
        account: SolanaAccount,
    ): PoolStatic?

    /**
     * The other accounts to read in this refresh, from the current [poolAccount]. [lastAccounts] is the map of the
     * live accounts of the last read of this pool (empty if none); CLMM takes the bitmap extension from it to name the
     * arrays beyond the pool bitmap (ADR-016). Adapters that do not need it ignore it.
     */
    fun liveAccounts(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        lastAccounts: Map<Pubkey, SolanaAccount?>,
    ): List<Pubkey>

    /** Builds the pool; [accounts] maps each address of [liveAccounts] to its account, or `null` if it is missing. */
    fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult

    /** The pool keys from the [slice] bytes of a scan, or `null` if the slice is too short. */
    fun decodeKeys(
        address: Pubkey,
        slice: ByteArray,
    ): PoolKeys?

    /** The price of one smallest unit of mint A in smallest units of mint B, before fees; `null` if there is none now. */
    fun spotPrice(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        vaultAmounts: Pair<BigInteger, BigInteger>,
    ): PriceFraction?
}

/**
 * The one list of the five FR-1 DEX adapters in product code (architecture.md 13.2). [of] gives the adapters of one
 * network, each with the program address of that network. To add a DEX: write its adapter and add one line to [of].
 * Nothing in `core` changes.
 */
object DexAdapters {
    /** The five FR-1 adapters of [network] (architecture.md 6.5, 13.2). */
    fun of(network: Network): List<DexAdapter> {
        val addresses = NetworkAddresses.of(network)
        return listOf(
            RaydiumAmmNetworkAdapter(addresses),
            RaydiumCpmmNetworkAdapter(addresses),
            RaydiumClmmAdapter(network = network),
            OrcaWhirlpoolsAdapter(network = network),
            MeteoraDlmmAdapter(network = network),
        )
    }
}
