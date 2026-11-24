package dexagg.app.compare

import dexagg.core.market.ChainRules
import dexagg.core.quote.QuoteOutcome
import dexagg.core.quote.QuoteService
import dexagg.jupiter.JupiterClient
import dexagg.jupiter.JupiterResult
import dexagg.jupiter.NotAvailable
import dexagg.jupiter.Quote
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/** The outcome of one comparison (architecture.md 8.5.2, 8.5.3). */
sealed interface ComparisonOutcome {
    /** The amount text is not 1 to 30 digits `0-9`, or our quote refuses the amount. Jupiter is not asked. */
    data object AmountNotValid : ComparisonOutcome

    /** Our quote refuses the pair: input and output token are the same. Jupiter is not asked (PD-27). */
    data object SameToken : ComparisonOutcome

    /**
     * Our quote and Jupiter's part, with the difference text when it is shown.
     *
     * [ours] is never [QuoteOutcome.AmountNotValid] or [QuoteOutcome.SameToken]: those stop before Jupiter.
     * [difference] is `null` when it is not shown (8.5.2 rule 4).
     */
    data class Compared(
        val ours: QuoteOutcome,
        val jupiter: JupiterResult,
        val difference: String?,
    ) : ComparisonOutcome
}

/**
 * Compares our quote with Jupiter's for one pair and one amount (architecture.md 8.5.2).
 *
 * The steps, in this order: the amount text check of 8.3; our quote (5.7); Jupiter's call, or "not available"
 * with no call for a mint that is missing or not a valid Solana address; the difference text (PD-26).
 * Our quote and Jupiter run one after the other, ours first. Nothing is saved, counted, or logged (CN-12).
 */
class ComparisonService(
    private val quoteService: QuoteService,
    private val jupiterClient: JupiterClient,
    private val chainRules: ChainRules,
) {
    /** Compares the quote of [amountText] from [inputMint] to [outputMint]; a missing text is passed as `null`. */
    fun compare(
        inputMint: String?,
        outputMint: String?,
        amountText: String?,
    ): ComparisonOutcome {
        val amount = parseAmountText(amountText) ?: return ComparisonOutcome.AmountNotValid
        val input = inputMint.orEmpty()
        val output = outputMint.orEmpty()
        val ours = quoteService.quote(input, output, amount)
        when (ours) {
            QuoteOutcome.AmountNotValid -> {
                return ComparisonOutcome.AmountNotValid
            }

            QuoteOutcome.SameToken -> {
                return ComparisonOutcome.SameToken
            }

            else -> {}
        }
        val jupiter = jupiterQuote(input, output, amount)
        return ComparisonOutcome.Compared(ours, jupiter, differenceOf(ours, jupiter))
    }

    /** The amount text of 8.3: 1 to 30 digits `0-9`. `null` when it is missing or has another form. */
    private fun parseAmountText(text: String?): BigInteger? = if (text != null && AMOUNT_TEXT.matches(text)) BigInteger(text) else null

    /**
     * Jupiter's part: no call when a mint is missing or is not a valid Solana address, because Jupiter cannot
     * answer that either (8.5.2 rule 3).
     */
    private fun jupiterQuote(
        input: String,
        output: String,
        amount: BigInteger,
    ): JupiterResult =
        if (!chainRules.looksLikeAddress(input) || !chainRules.looksLikeAddress(output)) {
            NotAvailable
        } else {
            jupiterClient.quote(input, output, amount)
        }

    /**
     * The difference text of PD-26: `(ours - jupiter) x 100 / jupiter`, exact, then 2 decimal places with
     * `HALF_UP` away from zero. Shown only when our quote was found and Jupiter's output is above 0.
     * Examples: `+0.01 %`, `-1.00 %`, `0.00 %`.
     */
    private fun differenceOf(
        ours: QuoteOutcome,
        jupiter: JupiterResult,
    ): String? {
        if (ours !is QuoteOutcome.Found || jupiter !is Quote) return null
        if (jupiter.outAmount.signum() <= 0) return null
        val percent =
            BigDecimal(ours.route.amountOut.subtract(jupiter.outAmount))
                .multiply(HUNDRED)
                .divide(BigDecimal(jupiter.outAmount), DIFFERENCE_SCALE, RoundingMode.HALF_UP)
        return when (percent.signum()) {
            1 -> "+" + percent.toPlainString() + " %"
            -1 -> percent.toPlainString() + " %"
            else -> "0.00 %"
        }
    }

    private companion object {
        val AMOUNT_TEXT = Regex("[0-9]{1,30}")
        val HUNDRED: BigDecimal = BigDecimal(100)
        const val DIFFERENCE_SCALE = 2
    }
}
