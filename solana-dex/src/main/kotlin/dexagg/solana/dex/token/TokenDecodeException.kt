package dexagg.solana.dex.token

/** Thrown when a mint account or a metadata account has a wrong owner, a wrong size, or broken data. */
class TokenDecodeException(
    message: String,
) : RuntimeException(message)
