package dexagg.app.settings

import java.net.URI
import java.net.URISyntaxException
import java.time.Duration

/** True when [address] is an absolute address with one of [schemes] and a host. */
internal fun hasSchemeAndHost(
    address: String,
    schemes: Set<String>,
): Boolean {
    val uri =
        try {
            URI(address)
        } catch (_: URISyntaxException) {
            // Not an address at all. The exception text holds the address (a secret), so it is not kept.
            return false
        }
    return uri.scheme?.lowercase() in schemes && !uri.host.isNullOrEmpty()
}

internal fun requireAboveZero(
    key: String,
    value: Duration,
) {
    if (value.isZero || value.isNegative) {
        throw SettingsException(key, "must be above 0 (found $value).")
    }
}

internal fun requireAtLeast(
    key: String,
    value: Int,
    minimum: Int,
) {
    if (value < minimum) {
        throw SettingsException(key, "must be $minimum or more (found $value).")
    }
}
