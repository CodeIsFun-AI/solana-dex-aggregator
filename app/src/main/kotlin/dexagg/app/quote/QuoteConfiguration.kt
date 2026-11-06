package dexagg.app.quote

import dexagg.app.settings.IndexingProperties
import dexagg.app.settings.RoutingProperties
import dexagg.core.market.MarketStore
import dexagg.core.quote.QuoteService
import dexagg.solana.dex.keys.SolanaChainRules
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * The quote service of the API (architecture.md 2.3, 5.7) and the system clock as a bean.
 *
 * The hop limit comes from `dexagg.routing.hop-limit` and the freshness limit from
 * `dexagg.indexing.freshness-limit` (architecture.md 3.1). Tests replace the clock bean with a fixed one.
 */
@Configuration(proxyBeanMethods = false)
class QuoteConfiguration {
    /** The system clock. Tests give a fixed clock instead. */
    @Bean
    fun clock(): Clock = Clock.systemUTC()

    /** The quote service every quote request uses; it reads the market store and never waits for the chain. */
    @Bean
    fun quoteService(
        routingProperties: RoutingProperties,
        indexingProperties: IndexingProperties,
        chainRules: SolanaChainRules,
        marketStore: MarketStore,
        clock: Clock,
    ): QuoteService =
        QuoteService(
            hopLimit = routingProperties.hopLimit,
            freshnessLimit = indexingProperties.freshnessLimit,
            chainRules = chainRules,
            marketStore = marketStore,
            clock = clock,
        )
}
