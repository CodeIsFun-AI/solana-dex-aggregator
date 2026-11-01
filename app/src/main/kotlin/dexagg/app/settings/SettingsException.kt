package dexagg.app.settings

/**
 * A setting has a value that the service cannot start with (architecture.md 3.2).
 * The message names the setting [key]. It never holds a provider `url` or `ws-url`.
 */
class SettingsException(
    val key: String,
    reason: String,
) : RuntimeException("Setting $key: $reason")
