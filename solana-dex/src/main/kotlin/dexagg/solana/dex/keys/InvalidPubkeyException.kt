package dexagg.solana.dex.keys

/** Thrown when text or bytes are not a valid Solana public key. */
class InvalidPubkeyException(
    message: String,
) : RuntimeException(message)
