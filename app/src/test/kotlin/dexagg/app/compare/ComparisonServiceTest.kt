package dexagg.app.compare

import dexagg.app.web.SOL
import dexagg.app.web.USDC
import dexagg.app.web.standardQuoteSnapshot
import dexagg.core.market.Pool
import dexagg.core.market.TokenId
import dexagg.core.quote.QuoteOutcome
import dexagg.core.quote.QuoteService
import dexagg.core.search.Route
import dexagg.core.search.RouteHop
import dexagg.jupiter.JupiterClient
import dexagg.jupiter.JupiterResult
import dexagg.jupiter.NotAvailable
import dexagg.jupiter.Quote
import dexagg.jupiter.RouteStep
import dexagg.solana.dex.keys.SolanaChainRules
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.math.BigInteger
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * SOLANADEXA-75: the steps of `ComparisonService` (architecture.md 8.5.2) with a faked quote service and a
 * faked Jupiter client. The difference cases are those of SOLANADEXA-15 AC 2 (PD-26).
 */
class ComparisonServiceTest {
    private val quoteService = mockk<QuoteService>()
    private val jupiterClient = mockk<JupiterClient>()
    private val service = ComparisonService(quoteService, jupiterClient, SolanaChainRules())

    private val sol = TokenId(SolanaChainRules.CHAIN, SOL)
    private val usdc = TokenId(SolanaChainRules.CHAIN, USDC)

    private fun found(
        outAmount: Long,
        amountIn: Long = AMOUNT,
    ): QuoteOutcome.Found {
        val snapshot = standardQuoteSnapshot()
        val pool: Pool = snapshot.pools.first { it.id.address == "pool-sol-usdc" }
        val hop = RouteHop(pool, sol, usdc, BigInteger.valueOf(amountIn), BigInteger.valueOf(outAmount))
        return QuoteOutcome.Found(
            Route(listOf(hop), BigInteger.valueOf(amountIn), BigInteger.valueOf(outAmount), Duration.ofSeconds(2)),
            snapshot,
        )
    }

    private fun jupiterQuote(
        outAmount: Long,
        amountIn: Long = AMOUNT,
    ): Quote =
        Quote(
            inAmount = BigInteger.valueOf(amountIn),
            outAmount = BigInteger.valueOf(outAmount),
            steps =
                listOf(
                    RouteStep(
                        label = "Raydium",
                        pool = "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2",
                        inputMint = SOL,
                        outputMint = USDC,
                        inAmount = BigInteger.valueOf(amountIn),
                        outAmount = BigInteger.valueOf(outAmount),
                        bps = 10_000,
                    ),
                ),
        )

    private fun compareWith(
        ours: QuoteOutcome,
        jupiter: JupiterResult,
        amountText: String? = AMOUNT.toString(),
        input: String? = SOL,
        output: String? = USDC,
    ): ComparisonOutcome {
        every { quoteService.quote(any(), any(), any()) } returns ours
        if (ours !is QuoteOutcome.AmountNotValid && ours !is QuoteOutcome.SameToken) {
            every { jupiterClient.quote(any(), any(), any()) } returns jupiter
        }
        return service.compare(input, output, amountText)
    }

    @ParameterizedTest(name = "ours {0} and Jupiter {1} give {2}")
    @CsvSource(
        value = [
            "99,      100,     -1.00 %",
            "100005,  100000,  +0.01 %",
            "100000,  100000,  0.00 %",
            "1000050, 1000000, +0.01 %",
            "999950,  1000000, -0.01 %",
            "1000049, 1000000, 0.00 %",
        ],
    )
    fun `F-15 AC 2 PD-26 the difference has 2 decimal places with the sign of PD-26`(
        oursOut: Long,
        jupiterOut: Long,
        expected: String,
    ) {
        val outcome = compareWith(found(oursOut), jupiterQuote(jupiterOut))

        assertEquals(expected, assertIs<ComparisonOutcome.Compared>(outcome).difference)
    }

    @Test
    fun `F-15 AC 2 the difference is exactly 0 point 00 when it rounds to zero`() {
        // 99999 and 100000 give -0.001: it rounds to zero, so the text is "0.00 %", never "-0.00 %".
        val outcome = compareWith(found(99_999), jupiterQuote(100_000))

        assertEquals("0.00 %", assertIs<ComparisonOutcome.Compared>(outcome).difference)
    }

    @Test
    fun `F-15 AC 2 no difference when our quote is refused`() {
        val outcome = compareWith(QuoteOutcome.NoRouteFound, jupiterQuote(100_000))

        val compared = assertIs<ComparisonOutcome.Compared>(outcome)
        assertEquals(QuoteOutcome.NoRouteFound, compared.ours)
        assertIs<Quote>(compared.jupiter)
        assertNull(compared.difference)
    }

    @Test
    fun `F-15 AC 2 AC 5 no difference and Jupiter is not available`() {
        val outcome = compareWith(found(99), NotAvailable)

        val compared = assertIs<ComparisonOutcome.Compared>(outcome)
        assertEquals(NotAvailable, compared.jupiter)
        assertNull(compared.difference)
    }

    @Test
    fun `F-15 AC 2 PD-26 no difference when Jupiter's output is 0`() {
        val outcome = compareWith(found(99), jupiterQuote(0))

        assertNull(assertIs<ComparisonOutcome.Compared>(outcome).difference)
    }

    @Test
    fun `8_3 8_1 an amount text that is not 1 to 30 digits gives AMOUNT_NOT_VALID and Jupiter is not asked`() {
        for (text in listOf("abc", "", "0x10", "1.5", "-5", " 1", "1234567890123456789012345678901")) {
            assertEquals(ComparisonOutcome.AmountNotValid, service.compare(SOL, USDC, text), text)
        }
        assertEquals(ComparisonOutcome.AmountNotValid, service.compare(SOL, USDC, null))
        verify(exactly = 0) { quoteService.quote(any(), any(), any()) }
        verify(exactly = 0) { jupiterClient.quote(any(), any(), any()) }
    }

    @Test
    fun `F-15 AC 6 PD-27 our AmountNotValid gives AMOUNT_NOT_VALID and Jupiter is not asked`() {
        // 19 digits pass the text check but are above the largest 64-bit unsigned number.
        val outcome = compareWith(QuoteOutcome.AmountNotValid, jupiterQuote(100), amountText = "18446744073709551616")

        assertEquals(ComparisonOutcome.AmountNotValid, outcome)
        verify(exactly = 0) { jupiterClient.quote(any(), any(), any()) }
    }

    @Test
    fun `F-15 AC 6 PD-27 SameToken gives SAME_TOKEN and Jupiter is not asked`() {
        val outcome = compareWith(QuoteOutcome.SameToken, jupiterQuote(100), output = SOL)

        assertEquals(ComparisonOutcome.SameToken, outcome)
        verify(exactly = 0) { jupiterClient.quote(any(), any(), any()) }
    }

    @Test
    fun `F-15 AC 6 every other outcome goes on to Jupiter`() {
        for (ours in listOf(
            QuoteOutcome.TokenNotFound,
            QuoteOutcome.NoRouteFound,
            QuoteOutcome.DataTooOld,
            QuoteOutcome.NotEnoughLiquidity,
        )) {
            val compared = assertIs<ComparisonOutcome.Compared>(compareWith(ours, jupiterQuote(100)))
            assertEquals(ours, compared.ours)
            assertEquals(jupiterQuote(100), compared.jupiter)
        }
        verify(exactly = 4) { jupiterClient.quote(SOL, USDC, BigInteger.valueOf(AMOUNT)) }
    }

    @Test
    fun `8_5_2 a missing or invalid mint makes Jupiter not available with no call`() {
        for ((input, output) in listOf(null to USDC, SOL to null, "" to USDC, "not-a-mint" to USDC, SOL to "123")) {
            every { quoteService.quote(any(), any(), any()) } returns QuoteOutcome.TokenNotFound
            val compared =
                assertIs<ComparisonOutcome.Compared>(
                    service.compare(input, output, AMOUNT.toString()),
                )
            assertEquals(QuoteOutcome.TokenNotFound, compared.ours)
            assertEquals(NotAvailable, compared.jupiter)
        }
        verify(exactly = 0) { jupiterClient.quote(any(), any(), any()) }
    }

    @Test
    fun `8_5_2 a missing mint reaches our quote as an empty text`() {
        every { quoteService.quote("", USDC, any()) } returns QuoteOutcome.TokenNotFound
        service.compare(null, USDC, AMOUNT.toString())

        verify(exactly = 1) { quoteService.quote("", USDC, BigInteger.valueOf(AMOUNT)) }
    }

    @Test
    fun `8_5_2 our quote runs before Jupiter's call`() {
        every { quoteService.quote(SOL, USDC, any()) } returns found(100)
        every { jupiterClient.quote(SOL, USDC, any()) } returns jupiterQuote(100)

        service.compare(SOL, USDC, AMOUNT.toString())

        verifyOrder {
            quoteService.quote(SOL, USDC, BigInteger.valueOf(AMOUNT))
            jupiterClient.quote(SOL, USDC, BigInteger.valueOf(AMOUNT))
        }
    }

    private companion object {
        const val AMOUNT = 1_000_000L
    }
}
