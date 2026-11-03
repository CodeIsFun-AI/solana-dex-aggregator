package dexagg.jupiter

/** The DEX labels of the five FR-1 DEXes, as Jupiter names them (architecture.md 8.5.1). */
val FR1_LABELS: List<String> = listOf("Raydium", "Raydium CP", "Raydium CLMM", "Whirlpool", "Meteora DLMM")

/** The full share of a step's input, in basis points. */
const val FULL_SHARE_BPS: Int = 10_000

/** Limit `FR1_DEXES_ONLY` is applied when every step's label is in [FR1_LABELS]. */
fun Quote.fr1DexesOnlyApplied(): Boolean = steps.all { it.label in FR1_LABELS }

/** Limit `NO_SPLIT_ROUTES` is applied when every step takes 10000 bps of its input. */
fun Quote.noSplitRoutesApplied(): Boolean = steps.all { it.bps == FULL_SHARE_BPS }
