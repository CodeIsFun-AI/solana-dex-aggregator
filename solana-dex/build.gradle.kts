// Solana keys, program addresses, and chain rules (architecture.md 6.1). Uses only `core` (architecture.md 2.2).
dependencies {
    // `api`: SolanaChainRules implements the core ChainRules, so users of this module see core types.
    api(project(":core"))
    implementation(libs.bouncycastle.bcprov)
}
