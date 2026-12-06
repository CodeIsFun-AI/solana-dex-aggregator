package dexagg.app.store

import dexagg.solana.dex.keys.Network
import dexagg.solana.indexer.store.IndexStateKeys
import dexagg.solana.indexer.store.IndexStore
import org.springframework.stereotype.Component

/**
 * The network guard at start (architecture.md 13.6): the saved data must belong to the network that
 * `dexagg.network` chooses, because a scan of the other network would remove the saved pools (7.3).
 *
 * The guard reads and writes the `network` key straight through the [IndexStore]: it runs before the indexer, so the
 * saver does not run yet. `app` calls it after the database setup and before the indexer starts (see
 * `DexAggApplication`).
 */
@Component
class SavedDataNetworkGuard(
    private val store: IndexStore,
) {
    /**
     * Checks the saved data and the chosen [selected] network, by the table of architecture.md 13.6:
     *
     * * the same value: the start goes on;
     * * another value: this throws [SavedDataNetworkException], and the store does not change;
     * * no key, but saved data: the data counts as `mainnet`, and the key is written when that is the chosen network;
     * * no key and no saved data: the key is written with the chosen network.
     */
    fun check(selected: Network) {
        val chosen = valueOf(selected)
        val saved = store.getState(IndexStateKeys.NETWORK)?.lowercase()
        if (saved != null) {
            if (saved != chosen) throw SavedDataNetworkException(saved, chosen)
            return
        }
        if (store.isEmpty()) {
            store.setState(IndexStateKeys.NETWORK, chosen)
            return
        }
        // Saved data from before the network setting comes from step 1, so it counts as mainnet (13.6).
        val savedFromStepOne = valueOf(Network.MAINNET)
        if (chosen != savedFromStepOne) throw SavedDataNetworkException(savedFromStepOne, chosen)
        store.setState(IndexStateKeys.NETWORK, savedFromStepOne)
    }

    /** The `index_state` value of a network: its name in lower case (architecture.md 13.6). */
    private fun valueOf(network: Network): String = network.name.lowercase()
}

/**
 * The saved data belongs to another network than `dexagg.network`, so the service stops at start
 * (architecture.md 13.6). The message is plain (3.2): it holds no database address, user, or password.
 */
class SavedDataNetworkException(
    savedNetwork: String,
    chosenNetwork: String,
) : RuntimeException(
        "The saved data belongs to $savedNetwork, but dexagg.network is $chosenNetwork. " +
            "Each network needs its own database.",
    ) {
    /** The message for the owner (architecture.md 3.2). */
    val description: String
        get() = message.orEmpty()

    /** What the owner must check. */
    val action: String =
        "Check dexagg.network and spring.datasource.url so that both name the database of the same network, " +
            "then start again."
}
