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
     * * another known value: this throws [SavedDataNetworkException], and the store does not change;
     * * an unknown value: this throws [SavedDataNetworkException] too, on either network, and the store does not
     *   change. The guard never writes over it;
     * * no key, but saved data: the data counts as `mainnet`, and the key is written when that is the chosen network;
     * * no key and no saved data: the key is written with the chosen network.
     */
    fun check(selected: Network) {
        val chosen = valueOf(selected)
        val savedValue = store.getState(IndexStateKeys.NETWORK)
        if (savedValue != null) {
            // Letter case does not count; spaces are not removed (13.6, Guard details).
            val saved = savedValue.lowercase()
            if (saved !in KNOWN_VALUES) throw SavedDataNetworkException.unknownValue(chosen)
            if (saved != chosen) throw SavedDataNetworkException.otherValue(saved, chosen)
            return
        }
        if (store.isEmpty()) {
            store.setState(IndexStateKeys.NETWORK, chosen)
            return
        }
        // Saved data from before the network setting comes from step 1, so it counts as mainnet (13.6).
        val savedFromStepOne = valueOf(Network.MAINNET)
        if (chosen != savedFromStepOne) throw SavedDataNetworkException.otherValue(savedFromStepOne, chosen)
        store.setState(IndexStateKeys.NETWORK, savedFromStepOne)
    }

    /** The `index_state` value of a network: its name in lower case (architecture.md 13.6). */
    private fun valueOf(network: Network): String = network.name.lowercase()

    companion object {
        /** The only values a saved network may have (architecture.md 13.6, Guard details). */
        private val KNOWN_VALUES = setOf("mainnet", "devnet")
    }
}

/**
 * The saved data cannot be matched to `dexagg.network`, so the service stops at start (architecture.md 13.6).
 *
 * There are two cases, and each has its own plain message (3.2):
 *
 * * the saved data belongs to the other network: [otherValue];
 * * the saved value is not `mainnet` or `devnet`, so the network of the saved data is unknown: [unknownValue].
 *
 * A message never shows an unknown saved value as it is: it comes from outside the service and may be empty, very
 * long, or hold line breaks. A known saved value is named in lower case.
 */
class SavedDataNetworkException private constructor(
    private val failureMessage: String,
    /** What the owner must check. */
    val action: String,
) : RuntimeException(failureMessage) {
    /** The message for the owner (architecture.md 3.2). */
    val description: String
        get() = message.orEmpty()

    companion object {
        /** The saved data belongs to the other network, named in lower case like [chosenNetwork]. */
        fun otherValue(
            savedNetwork: String,
            chosenNetwork: String,
        ) = SavedDataNetworkException(
            "The saved data belongs to $savedNetwork, but dexagg.network is $chosenNetwork. " +
                "Each network needs its own database.",
            "Check dexagg.network and spring.datasource.url so that both name the database of the same network, " +
                "then start again.",
        )

        /**
         * The saved value is not `mainnet` or `devnet`, so the service cannot tell which network the saved data
         * belongs to. The message never shows the saved value itself.
         */
        fun unknownValue(chosenNetwork: String) =
            SavedDataNetworkException(
                "The saved network value is not mainnet or devnet, so the service cannot tell which network the " +
                    "saved data belongs to. dexagg.network is $chosenNetwork. Each network needs its own database.",
                "Check dexagg.network and spring.datasource.url so that both name the database of the right " +
                    "network. When the database is the right one, the key network of the table dexagg.index_state " +
                    "must hold mainnet or devnet, the network of the saved data, then start again.",
            )
    }
}
