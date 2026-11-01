package dexagg.app.settings

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** Kind of an RPC provider: the service uses free providers first, and a paid one only as backup. */
enum class ProviderKind { FREE, PAID }

/**
 * One RPC provider of `dexagg.rpc.providers` (architecture.md 3.1).
 * [url] and [wsUrl] hold API keys: they are secrets and are never logged; [toString] hides them.
 */
data class ProviderProperties(
    val name: String,
    val kind: ProviderKind,
    val url: String = "",
    val wsUrl: String? = null,
    val maxAccounts: Int = DEFAULT_MAX_ACCOUNTS,
) {
    override fun toString(): String =
        "ProviderProperties(name=$name, kind=$kind, url=<hidden>, " +
            "wsUrl=${if (wsUrl == null) "none" else "<hidden>"}, maxAccounts=$maxAccounts)"

    companion object {
        const val DEFAULT_MAX_ACCOUNTS = 100
    }
}

/** Settings `dexagg.rpc.*` (architecture.md 3.1), checked at start by architecture.md 3.2. */
@ConfigurationProperties("dexagg.rpc")
data class RpcProperties(
    val providers: List<ProviderProperties> = emptyList(),
    val requestTimeout: Duration = Duration.ofSeconds(3),
    val scanTimeout: Duration = Duration.ofMinutes(5),
    val probeInterval: Duration = Duration.ofSeconds(5),
    val streamSilenceLimit: Duration = Duration.ofSeconds(2),
) {
    init {
        if (providers.isEmpty()) {
            throw SettingsException(
                "dexagg.rpc.providers",
                "the provider list is empty. Set at least one provider (see application-test.example.yml).",
            )
        }
        providers.forEachIndexed { index, provider -> checkProvider("dexagg.rpc.providers[$index]", provider) }
        val seenNames = mutableSetOf<String>()
        providers.forEachIndexed { index, provider ->
            if (!seenNames.add(provider.name)) {
                throw SettingsException(
                    "dexagg.rpc.providers[$index].name",
                    "two providers have the same name '${provider.name}'.",
                )
            }
        }
        requireAboveZero("dexagg.rpc.request-timeout", requestTimeout)
        requireAboveZero("dexagg.rpc.scan-timeout", scanTimeout)
        requireAboveZero("dexagg.rpc.probe-interval", probeInterval)
        requireAboveZero("dexagg.rpc.stream-silence-limit", streamSilenceLimit)
    }

    private fun checkProvider(
        key: String,
        provider: ProviderProperties,
    ) {
        if (!hasSchemeAndHost(provider.url, HTTP_SCHEMES)) {
            throw SettingsException("$key.url", "the url of provider '${provider.name}' is not an http or https address.")
        }
        if (provider.wsUrl != null && !hasSchemeAndHost(provider.wsUrl, WS_SCHEMES)) {
            throw SettingsException("$key.ws-url", "the ws-url of provider '${provider.name}' is not a ws or wss address.")
        }
        if (provider.maxAccounts !in 1..ProviderProperties.DEFAULT_MAX_ACCOUNTS) {
            throw SettingsException(
                "$key.max-accounts",
                "must be 1 to ${ProviderProperties.DEFAULT_MAX_ACCOUNTS} (found ${provider.maxAccounts}).",
            )
        }
    }

    private companion object {
        val HTTP_SCHEMES = setOf("http", "https")
        val WS_SCHEMES = setOf("ws", "wss")
    }
}
