package dexagg.app.settings

import org.springframework.boot.context.properties.ConfigurationProperties

/** Settings `dexagg.routing.*` (architecture.md 3.1), checked at start by architecture.md 3.2. */
@ConfigurationProperties("dexagg.routing")
data class RoutingProperties(
    val hopLimit: Int = 3,
) {
    init {
        requireAtLeast("dexagg.routing.hop-limit", hopLimit, 1)
    }
}
