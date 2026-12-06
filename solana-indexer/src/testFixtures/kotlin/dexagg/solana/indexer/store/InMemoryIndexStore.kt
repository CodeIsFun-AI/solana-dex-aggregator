package dexagg.solana.indexer.store

import dexagg.solana.dex.keys.Pubkey
import java.util.concurrent.ConcurrentHashMap

/**
 * An [IndexStore] in memory, for tests. [failWith], when set, makes every operation throw it,
 * to test a database error.
 */
class InMemoryIndexStore : IndexStore {
    private val pools = ConcurrentHashMap<Pubkey, StoredPool>()
    private val tokens = ConcurrentHashMap<Pubkey, StoredToken>()
    private val state = ConcurrentHashMap<String, String>()

    @Volatile
    var failWith: IndexStoreException? = null

    private fun check() {
        failWith?.let { throw it }
    }

    override fun loadPools(consumer: (StoredPool) -> Unit) {
        check()
        pools.values.toList().forEach(consumer)
    }

    override fun loadTokens(): List<StoredToken> {
        check()
        return tokens.values.toList()
    }

    override fun savePools(pools: Collection<StoredPool>) {
        check()
        pools.forEach { this.pools[it.address] = it }
    }

    override fun removePools(addresses: Collection<Pubkey>) {
        check()
        addresses.forEach { pools.remove(it) }
    }

    override fun saveAmounts(updates: Collection<AmountUpdate>) {
        check()
        updates.forEach { u ->
            pools.computeIfPresent(u.address) { _, p ->
                p.copy(amountA = u.amountA, amountB = u.amountB, amountsReadAt = u.readAt, spotPrice = u.spotPrice)
            }
        }
    }

    override fun setIndexed(
        addresses: Collection<Pubkey>,
        indexed: Boolean,
    ) {
        check()
        addresses.forEach { a -> pools.computeIfPresent(a) { _, p -> p.copy(indexed = indexed) } }
    }

    override fun saveTokens(tokens: Collection<StoredToken>) {
        check()
        tokens.forEach { this.tokens[it.mint] = it }
    }

    override fun getState(key: String): String? {
        check()
        return state[key]
    }

    override fun setState(
        key: String,
        value: String,
    ) {
        check()
        state[key] = value
    }

    override fun isEmpty(): Boolean {
        check()
        return pools.isEmpty() && tokens.isEmpty() && state.isEmpty()
    }
}
