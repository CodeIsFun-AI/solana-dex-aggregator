package dexagg.app.settings

import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

/** Binds the `dexagg.*` settings at start, so a wrong value stops the start (architecture.md 3.2). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(
    RpcProperties::class,
    IndexingProperties::class,
    RoutingProperties::class,
    PricingProperties::class,
    JupiterProperties::class,
)
class SettingsConfiguration(
    rpcProperties: RpcProperties,
) {
    init {
        if (rpcProperties.providers.none { it.wsUrl != null }) {
            log.warn(
                "No provider in dexagg.rpc.providers has a ws-url: the service gets no pool change stream, " +
                    "so quiet pools will get old (PD-21).",
            )
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(SettingsConfiguration::class.java)
    }
}
