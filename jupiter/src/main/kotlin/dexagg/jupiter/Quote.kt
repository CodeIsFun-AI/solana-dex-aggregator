package dexagg.jupiter

import java.math.BigInteger

/** The answer of [JupiterClient.quote]: a good [Quote] or [NotAvailable] (architecture.md 8.5.1). */
sealed interface JupiterResult

/** Jupiter gave no good quote. The reason is not part of the value (PD-25). */
data object NotAvailable : JupiterResult

/** One step of Jupiter's route. [bps] is the share of the step's input, 0 to 10000. */
data class RouteStep(
    val label: String,
    val pool: String,
    val inputMint: String,
    val outputMint: String,
    val inAmount: BigInteger,
    val outAmount: BigInteger,
    val bps: Int,
)

/** A good quote of Jupiter. [steps] are in Jupiter's order. */
data class Quote(
    val inAmount: BigInteger,
    val outAmount: BigInteger,
    val steps: List<RouteStep>,
) : JupiterResult
