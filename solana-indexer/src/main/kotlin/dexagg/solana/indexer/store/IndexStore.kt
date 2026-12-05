package dexagg.solana.indexer.store

import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.PriceFraction
import java.math.BigInteger
import java.time.Instant

/**
 * A saved pool: its keys, the last saved vault amounts and spot price, and whether it is indexed (architecture.md 7.10,
 * ADR-024).
 */
data class StoredPool(
    val address: Pubkey,
    val dex: String,
    val mintA: Pubkey,
    val mintB: Pubkey,
    val vaultA: Pubkey,
    val vaultB: Pubkey,
    val amountA: BigInteger? = null,
    val amountB: BigInteger? = null,
    val amountsReadAt: Instant? = null,
    val indexed: Boolean = false,
    /** The spot price of a price source (6.4), or `null` (ADR-024). */
    val spotPrice: PriceFraction? = null,
)

/** A saved token (architecture.md 7.10). */
data class StoredToken(
    val mint: Pubkey,
    val tokenProgram: Pubkey,
    val decimals: Int,
    val symbol: String,
    val readAt: Instant,
)

/** New vault amounts of one pool, with the time they were read, and its spot price (architecture.md 7.10, ADR-024). */
data class AmountUpdate(
    val address: Pubkey,
    val amountA: BigInteger?,
    val amountB: BigInteger?,
    val readAt: Instant?,
    /** The spot price of a price source, or `null` (ADR-024). */
    val spotPrice: PriceFraction? = null,
)

/** The keys of `index_state` (architecture.md 7.10). */
object IndexStateKeys {
    const val FIRST_INDEXING_ENDED_AT = "first_indexing_ended_at"
    const val LAST_DISCOVERY_AT = "last_discovery_at"

    /** The network the saved data belongs to: `mainnet` or `devnet`, in lower case (architecture.md 13.6). */
    const val NETWORK = "network"
}

/** A saved-data failure, for example a database error. The indexer logs it and goes on with its memory data. */
class IndexStoreException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * The saved data of the indexer (architecture.md 7.10). `app` implements it on PostgreSQL; tests use
 * `InMemoryIndexStore`. Every operation may throw [IndexStoreException].
 */
interface IndexStore {
    /** Gives every saved pool to [consumer], one by one. No full list is built. */
    fun loadPools(consumer: (StoredPool) -> Unit)

    /** Every saved token. */
    fun loadTokens(): List<StoredToken>

    /** Inserts new pools and updates known ones (by address), in batches of up to [MAX_BATCH]. */
    fun savePools(pools: Collection<StoredPool>)

    /** Deletes the pools with these addresses. */
    fun removePools(addresses: Collection<Pubkey>)

    /** Updates the amounts, the read time, and the spot price of known pools, in batches. Unknown addresses are ignored. */
    fun saveAmounts(updates: Collection<AmountUpdate>)

    /** Sets the indexed flag of these pools. */
    fun setIndexed(
        addresses: Collection<Pubkey>,
        indexed: Boolean,
    )

    /** Inserts new tokens and updates known ones (by mint). */
    fun saveTokens(tokens: Collection<StoredToken>)

    /** The value of an `index_state` key, or `null`. */
    fun getState(key: String): String?

    /** Writes the value of an `index_state` key. */
    fun setState(
        key: String,
        value: String,
    )

    /**
     * True when the store holds no pool, no token, and no state key (architecture.md 7.10, 13.6).
     *
     * The default checks all three kinds of saved data. A real store overrides it with one query; a test store needs
     * no code for it.
     */
    fun isEmpty(): Boolean {
        var hasPool = false
        loadPools { hasPool = true }
        if (hasPool) return false
        if (loadTokens().isNotEmpty()) return false
        return listOf(
            IndexStateKeys.FIRST_INDEXING_ENDED_AT,
            IndexStateKeys.LAST_DISCOVERY_AT,
            IndexStateKeys.NETWORK,
        ).all { getState(it) == null }
    }

    companion object {
        /** The most rows in one batch write. */
        const val MAX_BATCH = 1_000
    }
}
