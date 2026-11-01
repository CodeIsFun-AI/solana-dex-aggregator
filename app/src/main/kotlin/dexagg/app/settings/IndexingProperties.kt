package dexagg.app.settings

import org.springframework.boot.context.properties.ConfigurationProperties
import java.math.BigDecimal
import java.time.Duration

/** Settings `dexagg.indexing.*` (architecture.md 3.1), checked at start by architecture.md 3.2. */
@ConfigurationProperties("dexagg.indexing")
data class IndexingProperties(
    val liquidityLimitUsd: BigDecimal = BigDecimal("10000"),
    val freshnessLimit: Duration = Duration.ofSeconds(10),
    val fullReadTime: Duration = Duration.ofMinutes(20),
    val discoveryInterval: Duration = Duration.ofHours(6),
    val registrySweepTime: Duration = Duration.ofHours(24),
    val priceInterval: Duration = Duration.ofSeconds(60),
    val publishInterval: Duration = Duration.ofSeconds(1),
    val readConcurrency: Int = 6,
) {
    init {
        if (liquidityLimitUsd.signum() < 0) {
            throw SettingsException(
                "dexagg.indexing.liquidity-limit-usd",
                "must be 0 or more (found ${liquidityLimitUsd.toPlainString()}).",
            )
        }
        requireAboveZero("dexagg.indexing.freshness-limit", freshnessLimit)
        requireAboveZero("dexagg.indexing.full-read-time", fullReadTime)
        requireAboveZero("dexagg.indexing.discovery-interval", discoveryInterval)
        requireAboveZero("dexagg.indexing.registry-sweep-time", registrySweepTime)
        requireAboveZero("dexagg.indexing.price-interval", priceInterval)
        requireAboveZero("dexagg.indexing.publish-interval", publishInterval)
        requireAtLeast("dexagg.indexing.read-concurrency", readConcurrency, 1)
    }
}
