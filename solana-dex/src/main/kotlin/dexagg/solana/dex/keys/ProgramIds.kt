package dexagg.solana.dex.keys

/** Addresses of the Solana programs and accounts the service uses (architecture.md 6.1). */
object ProgramIds {
    /** The SPL Token program. */
    val SPL_TOKEN: Pubkey = Pubkey.fromBase58("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")

    /** The Token-2022 program. */
    val TOKEN_2022: Pubkey = Pubkey.fromBase58("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")

    /** The Metaplex Token Metadata program. */
    val METAPLEX_TOKEN_METADATA: Pubkey = Pubkey.fromBase58("metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s")

    /** The Clock sysvar account. */
    val CLOCK_SYSVAR: Pubkey = Pubkey.fromBase58("SysvarC1ock11111111111111111111111111111111")
}
