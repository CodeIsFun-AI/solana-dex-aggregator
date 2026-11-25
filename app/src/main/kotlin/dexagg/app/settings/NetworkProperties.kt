package dexagg.app.settings

import dexagg.solana.dex.keys.Network
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Setting `dexagg.network` (architecture.md 3.1, 13.6), checked at start by architecture.md 3.2.
 * The value is `mainnet` (the default) or `devnet`; letter case does not count.
 */
@ConfigurationProperties("dexagg")
data class NetworkProperties(
    val network: String = "mainnet",
) {
    /** The [Network] of this setting, given to the adapters, the indexer, and the balance reader. */
    val selected: Network = toNetwork(network)

    private fun toNetwork(value: String): Network =
        when (value.lowercase()) {
            "mainnet" -> {
                Network.MAINNET
            }

            "devnet" -> {
                Network.DEVNET
            }

            else -> {
                throw SettingsException(
                    "dexagg.network",
                    "must be mainnet or devnet (found '$value').",
                )
            }
        }
}
