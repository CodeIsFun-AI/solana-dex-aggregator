package dexagg.app.market

import dexagg.core.market.MarketStore
import dexagg.core.search.TokenSearch
import dexagg.solana.dex.keys.SolanaChainRules
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** The market store, the Solana chain rules, and the token search as beans (architecture.md 5.3, 5.5). */
@Configuration(proxyBeanMethods = false)
class MarketConfiguration {
    /** Starts empty; only the indexer publishes into it (tests may publish their own snapshots). */
    @Bean
    fun marketStore(): MarketStore = MarketStore()

    @Bean
    fun solanaChainRules(): SolanaChainRules = SolanaChainRules()

    @Bean
    fun tokenSearch(chainRules: SolanaChainRules): TokenSearch = TokenSearch(chainRules)
}
