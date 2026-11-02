package dexagg.app.settings

import dexagg.solana.dex.keys.SolanaChainRules
import org.springframework.boot.context.properties.ConfigurationProperties

/** Settings `dexagg.pricing.*` (architecture.md 3.1), checked at start by architecture.md 3.2. */
@ConfigurationProperties("dexagg.pricing")
data class PricingProperties(
    val usdAnchorMints: List<String> = listOf(USDC_MINT, USDT_MINT),
) {
    init {
        usdAnchorMints.forEachIndexed { index, mint ->
            if (!SOLANA_RULES.looksLikeAddress(mint)) {
                throw SettingsException(
                    "dexagg.pricing.usd-anchor-mints[$index]",
                    "'${mint.take(MAX_SHOWN_LENGTH)}' is not a valid Solana address.",
                )
            }
        }
    }

    companion object {
        const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        const val USDT_MINT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
        private const val MAX_SHOWN_LENGTH = 60
        private val SOLANA_RULES = SolanaChainRules()
    }
}
