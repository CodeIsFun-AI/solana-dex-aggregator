package dexagg.app.compare

import dexagg.app.settings.JupiterProperties
import dexagg.core.quote.QuoteService
import dexagg.jupiter.JupiterClient
import dexagg.solana.dex.keys.SolanaChainRules
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.http.HttpClient
import java.time.Duration

/**
 * The Jupiter client and the comparison service of the API (architecture.md 8.5, ADR-013).
 *
 * One `JupiterClient` with the settings of `dexagg.jupiter.*`, the time limit of PD-25, and one HTTP client
 * shared by every call. Nothing is retried, rate limited, or cached.
 */
@Configuration(proxyBeanMethods = false)
class ComparisonConfiguration {
    /** The one HTTP client of the Jupiter calls: it keeps one connection pool for the whole service. */
    @Bean
    fun jupiterHttpClient(): HttpClient = HttpClient.newBuilder().build()

    @Bean
    fun jupiterClient(
        jupiterProperties: JupiterProperties,
        jupiterHttpClient: HttpClient,
    ): JupiterClient =
        JupiterClient(
            baseUrl = jupiterProperties.baseUrl,
            apiKey = jupiterProperties.apiKey,
            taker = jupiterProperties.taker,
            timeLimit = JUPITER_TIME_LIMIT,
            httpClient = jupiterHttpClient,
        )

    @Bean
    fun comparisonService(
        quoteService: QuoteService,
        jupiterClient: JupiterClient,
        chainRules: SolanaChainRules,
    ): ComparisonService = ComparisonService(quoteService, jupiterClient, chainRules)

    companion object {
        /** PD-25: Jupiter must answer within 5 seconds, counted from sending to the end of the body. */
        val JUPITER_TIME_LIMIT: Duration = Duration.ofSeconds(5)
    }
}
