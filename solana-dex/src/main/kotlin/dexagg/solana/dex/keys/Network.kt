package dexagg.solana.dex.keys

/** The Solana network the service reads (architecture.md 13.2). One service run uses one of them. */
enum class Network {
    /** Solana mainnet, the default. */
    MAINNET,

    /** Solana devnet, with our test pools. */
    DEVNET,
}
