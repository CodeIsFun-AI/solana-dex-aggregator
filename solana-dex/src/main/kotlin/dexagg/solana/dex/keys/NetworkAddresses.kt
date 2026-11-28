package dexagg.solana.dex.keys

/**
 * The program addresses and vault authorities of one network (architecture.md 13.2).
 *
 * This is the only place in product code that holds a mainnet or devnet address. Each adapter and the balance
 * reader take their addresses from the table of the network they work on; no code path falls back to a mainnet
 * value (SOLANADEXA-88).
 */
class NetworkAddresses(
    val network: Network,
    /** The Raydium AMM v4 program (architecture.md 6.5). */
    val raydiumAmmV4: Pubkey,
    /** The Raydium CPMM program (architecture.md 6.5). */
    val raydiumCpmm: Pubkey,
    /** The Raydium CLMM program (architecture.md 6.5). */
    val raydiumClmm: Pubkey,
    /** The Orca Whirlpools program (architecture.md 6.5). */
    val orcaWhirlpools: Pubkey,
    /** The Meteora DLMM program (architecture.md 6.5). */
    val meteoraDlmm: Pubkey,
    /** The AMM v4 vault authority: the PDA of the program with the seed `amm authority` (architecture.md 7.5, 13.2). */
    val raydiumAmmVaultAuthority: Pubkey,
    /** The CPMM vault authority: the PDA of the program with the seed `vault_and_lp_mint_auth_seed` (13.2). */
    val raydiumCpmmVaultAuthority: Pubkey,
) {
    companion object {
        /** The mainnet addresses of architecture.md 6.5 and 7.5. */
        val MAINNET: NetworkAddresses =
            NetworkAddresses(
                network = Network.MAINNET,
                raydiumAmmV4 = Pubkey.fromBase58("675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8"),
                raydiumCpmm = Pubkey.fromBase58("CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C"),
                raydiumClmm = Pubkey.fromBase58("CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK"),
                orcaWhirlpools = Pubkey.fromBase58("whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc"),
                meteoraDlmm = Pubkey.fromBase58("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo"),
                raydiumAmmVaultAuthority = Pubkey.fromBase58("5Q544fKrFoe6tsEbD7S8EmxGTJYAKtTVhAW5Q5pge4j1"),
                raydiumCpmmVaultAuthority = Pubkey.fromBase58("GpMZbSM2GgvTKHJirzeGfMFoaZ8UR2X7F4v8vHTvxFbL"),
            )

        /** The devnet addresses of architecture.md 13.2; Orca and Meteora use the mainnet address on devnet too. */
        val DEVNET: NetworkAddresses =
            NetworkAddresses(
                network = Network.DEVNET,
                raydiumAmmV4 = Pubkey.fromBase58("DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav"),
                raydiumCpmm = Pubkey.fromBase58("DRaycpLY18LhpbydsBWbVJtxpNv9oXPgjRSfpF2bWpYb"),
                raydiumClmm = Pubkey.fromBase58("DRayAUgENGQBKVaX8owNhgzkEDyoHTGVEGHVJT1E9pfH"),
                orcaWhirlpools = Pubkey.fromBase58("whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc"),
                meteoraDlmm = Pubkey.fromBase58("LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo"),
                raydiumAmmVaultAuthority = Pubkey.fromBase58("AhSQwzpJMskCCQ3GkWDZSA69xS5qK5s7jLejhK6sgYf1"),
                raydiumCpmmVaultAuthority = Pubkey.fromBase58("CXniRufdq5xL8t8jZAPxsPZDpuudwuJSPWnbcD5Y5Nxq"),
            )

        /** The table entry of [network]. */
        fun of(network: Network): NetworkAddresses =
            when (network) {
                Network.MAINNET -> MAINNET
                Network.DEVNET -> DEVNET
            }
    }
}
