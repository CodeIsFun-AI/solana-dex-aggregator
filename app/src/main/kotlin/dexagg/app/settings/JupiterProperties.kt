package dexagg.app.settings

import dexagg.solana.dex.keys.SolanaChainRules
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Settings `dexagg.jupiter.*` (architecture.md 3.1), checked at start by architecture.md 3.2.
 *
 * [apiKey] is a secret: [toString] hides it, so it can never reach a log line.
 */
@ConfigurationProperties("dexagg.jupiter")
data class JupiterProperties(
    val baseUrl: String = "https://api.jup.ag",
    val apiKey: String = "",
    val taker: String = DEFAULT_TAKER,
) {
    init {
        if (!hasSchemeAndHost(baseUrl, HTTP_SCHEMES)) {
            throw SettingsException("dexagg.jupiter.base-url", "is not an http or https address.")
        }
        if (!SOLANA_RULES.looksLikeAddress(taker)) {
            throw SettingsException("dexagg.jupiter.taker", "is not a valid Solana address.")
        }
    }

    /** The settings with the key hidden: it is a secret and is never logged. */
    override fun toString(): String =
        "JupiterProperties(baseUrl=$baseUrl, apiKey=${if (apiKey.isEmpty()) "none" else "<hidden>"}, taker=$taker)"

    companion object {
        /** The public taker address of architecture.md 3.1: no key, no signature, no money (ADR-013). */
        const val DEFAULT_TAKER = "GkwFnmMDvn3HGMpJpWBg8tgJxr3NxNvg3AXxvXVPbRGJ"

        private val HTTP_SCHEMES = setOf("http", "https")
        private val SOLANA_RULES = SolanaChainRules()
    }
}
