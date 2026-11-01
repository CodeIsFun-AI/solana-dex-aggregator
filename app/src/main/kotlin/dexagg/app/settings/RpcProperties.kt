package dexagg.app.settings

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration
import java.util.Locale

/** Kind of an RPC provider: the service uses free providers first, and a paid one only as backup. */
enum class ProviderKind { FREE, PAID }

/**
 * One checked RPC provider of `dexagg.rpc.providers` (architecture.md 3.1).
 * [url] and [wsUrl] hold API keys: they are secrets and are never logged; [toString] hides them.
 */
data class ProviderProperties(
    val name: String,
    val kind: ProviderKind,
    val url: String,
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

/**
 * One provider as written in the settings, before the checks of architecture.md 3.2.
 * Every field may be missing, so that [RpcProperties] can name the wrong key with its place in the list.
 * [url] and [wsUrl] are secrets; [toString] hides them.
 */
class ProviderSettings(
    val name: String? = null,
    val kind: String? = null,
    val url: String? = null,
    val wsUrl: String? = null,
    val maxAccounts: Int = ProviderProperties.DEFAULT_MAX_ACCOUNTS,
) {
    override fun toString(): String =
        "ProviderSettings(name=$name, kind=$kind, url=${if (url == null) "none" else "<hidden>"}, " +
            "wsUrl=${if (wsUrl == null) "none" else "<hidden>"}, maxAccounts=$maxAccounts)"
}

/** Settings `dexagg.rpc.*` (architecture.md 3.1), checked at start by architecture.md 3.2. */
@ConfigurationProperties("dexagg.rpc")
class RpcProperties(
    providers: List<ProviderSettings> = emptyList(),
    val requestTimeout: Duration = Duration.ofSeconds(3),
    val scanTimeout: Duration = Duration.ofMinutes(5),
    val probeInterval: Duration = Duration.ofSeconds(5),
    val streamSilenceLimit: Duration = Duration.ofSeconds(2),
) {
    /** The checked providers, in the order of the settings. */
    val providers: List<ProviderProperties>

    init {
        if (providers.isEmpty()) {
            throw SettingsException(
                "dexagg.rpc.providers",
                "the provider list is empty. Set at least one provider (see application-test.example.yml).",
            )
        }
        this.providers = providers.mapIndexed { index, provider -> checkProvider("dexagg.rpc.providers[$index]", provider) }
        val seenNames = mutableSetOf<String>()
        this.providers.forEachIndexed { index, provider ->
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

    override fun toString(): String =
        "RpcProperties(providers=$providers, requestTimeout=$requestTimeout, scanTimeout=$scanTimeout, " +
            "probeInterval=$probeInterval, streamSilenceLimit=$streamSilenceLimit)"

    private fun checkProvider(
        key: String,
        provider: ProviderSettings,
    ): ProviderProperties {
        val name = provider.name
        if (name.isNullOrBlank()) {
            throw SettingsException("$key.name", "the provider has no name. Give each provider a name.")
        }
        val kindText = provider.kind
        if (kindText.isNullOrBlank()) {
            throw SettingsException("$key.kind", "provider '$name' has no kind. Set FREE or PAID.")
        }
        val kind =
            ProviderKind.entries.firstOrNull { it.name == kindText.uppercase(Locale.ROOT) }
                ?: throw SettingsException("$key.kind", "the kind of provider '$name' is not FREE or PAID.")
        val url = provider.url
        if (url.isNullOrBlank()) {
            throw SettingsException("$key.url", "provider '$name' has no url. Set its http or https address.")
        }
        if (!hasSchemeAndHost(url, HTTP_SCHEMES)) {
            throw SettingsException("$key.url", "the url of provider '$name' is not an http or https address.")
        }
        if (provider.wsUrl != null && !hasSchemeAndHost(provider.wsUrl, WS_SCHEMES)) {
            throw SettingsException("$key.ws-url", "the ws-url of provider '$name' is not a ws or wss address.")
        }
        if (provider.maxAccounts !in 1..ProviderProperties.DEFAULT_MAX_ACCOUNTS) {
            throw SettingsException(
                "$key.max-accounts",
                "must be 1 to ${ProviderProperties.DEFAULT_MAX_ACCOUNTS} (found ${provider.maxAccounts}).",
            )
        }
        return ProviderProperties(name, kind, url, provider.wsUrl, provider.maxAccounts)
    }

    private companion object {
        val HTTP_SCHEMES = setOf("http", "https")
        val WS_SCHEMES = setOf("ws", "wss")
    }
}
