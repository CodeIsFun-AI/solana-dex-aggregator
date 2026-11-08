package dexagg.app.web

import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * SOLANADEXA-43: `GET /api/v1/quote` (architecture.md 8.3) with a test snapshot published into the
 * `MarketStore` bean and a fixed `Clock`.
 *
 * SOLANADEXA-13 AC 5, 6, 7 and 12 through the API; the hop limit is 3 here, its 1-hop case is in
 * [QuoteHopLimitIntegrationTest].
 */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
        "dexagg.routing.hop-limit=3",
        "dexagg.indexing.freshness-limit=10s",
    ],
)
@Testcontainers
@Import(QuoteTestClockConfiguration::class)
class QuoteIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")
    }

    @Autowired
    lateinit var context: WebApplicationContext

    @Autowired
    lateinit var store: MarketStore

    lateinit var mockMvc: MockMvc

    private val solJson = """{"mint":"$SOL","symbol":"SOL","decimals":9}"""
    private val usdcJson = """{"mint":"$USDC","symbol":"USDC","decimals":6}"""
    private val bonkJson = """{"mint":"$BONK","symbol":"BONK","decimals":5}"""

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        store.publish(standardQuoteSnapshot())
    }

    @AfterEach
    fun tearDown() {
        store.publish(MarketSnapshot.EMPTY)
    }

    private fun assertQuote(
        query: String,
        expected: String,
    ) {
        mockMvc
            .perform(get("/api/v1/quote$query"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(expected, JsonCompareMode.STRICT))
    }

    private fun assertError(
        query: String,
        code: String,
        message: String,
        httpStatus: Int,
    ) {
        mockMvc
            .perform(get("/api/v1/quote$query"))
            .andExpect(status().`is`(httpStatus))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json("""{"error":{"code":"$code","message":"$message"}}""", JsonCompareMode.STRICT))
    }

    @Test
    fun `SOLANADEXA-13 AC 5 AC 6 a one-hop quote has exactly the 8_3 form and its data age`() {
        assertQuote(
            "?inputMint=$SOL&outputMint=$USDC&amount=1000000",
            """
            {
              "inputToken": $solJson,
              "outputToken": $usdcJson,
              "inAmount": "1000000",
              "outAmount": "1500000",
              "dataAgeMs": 2000,
              "route": [
                {
                  "dex": "Raydium AMM v4",
                  "pool": "pool-sol-usdc",
                  "input": $solJson,
                  "output": $usdcJson,
                  "inAmount": "1000000",
                  "outAmount": "1500000"
                }
              ]
            }
            """,
        )
    }

    @Test
    fun `SOLANADEXA-13 AC 3 AC 5 a two-hop quote with the default hop limit of 3 gives the whole route`() {
        assertQuote(
            "?inputMint=$SOL&outputMint=$BONK&amount=1000000",
            """
            {
              "inputToken": $solJson,
              "outputToken": $bonkJson,
              "inAmount": "1000000",
              "outAmount": "1714285",
              "dataAgeMs": 2000,
              "route": [
                {
                  "dex": "Raydium AMM v4",
                  "pool": "pool-sol-usdc",
                  "input": $solJson,
                  "output": $usdcJson,
                  "inAmount": "1000000",
                  "outAmount": "1500000"
                },
                {
                  "dex": "Orca Whirlpools",
                  "pool": "pool-usdc-bonk",
                  "input": $usdcJson,
                  "output": $bonkJson,
                  "inAmount": "1500000",
                  "outAmount": "1714285"
                }
              ]
            }
            """,
        )
    }

    @Test
    fun `SOLANADEXA-13 AC 5 every success answer has dataAgeMs within the freshness limit`() {
        mockMvc
            .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$BONK&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dataAgeMs").value(2000))
            .andExpect(jsonPath("$.dataAgeMs").value(org.hamcrest.Matchers.lessThanOrEqualTo(10_000)))
    }

    @Test
    fun `SOLANADEXA-13 AC 7 there is no exact output parameter and swapMode is ignored`() {
        // Unknown parameters are ignored: the answer is the exact input quote of the same request.
        mockMvc
            .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000&swapMode=ExactOut"))
            .andExpect(status().isOk)
            .andExpect(
                content().json(
                    """
                    {
                      "inputToken": $solJson,
                      "outputToken": $usdcJson,
                      "inAmount": "1000000",
                      "outAmount": "1500000",
                      "dataAgeMs": 2000,
                      "route": [
                        {
                          "dex": "Raydium AMM v4",
                          "pool": "pool-sol-usdc",
                          "input": $solJson,
                          "output": $usdcJson,
                          "inAmount": "1000000",
                          "outAmount": "1500000"
                        }
                      ]
                    }
                    """,
                    JsonCompareMode.STRICT,
                ),
            )
    }

    @Test
    fun `SOLANADEXA-13 AC 6 routes exist but all are old give DATA_TOO_OLD`() {
        val sol = quoteToken(SOL, "SOL", 9)
        val usdc = quoteToken(USDC, "USDC", 6)
        store.publish(
            snapshotOf(
                quotePool("pool-old", sol, usdc, reserveA = 1_000_000, reserveB = 3_000_000, dataTime = QUOTE_NOW.minusSeconds(60)),
            ),
        )
        assertError(
            "?inputMint=$SOL&outputMint=$USDC&amount=1000000",
            "DATA_TOO_OLD",
            "Pool data is too old. Try again in a few seconds.",
            503,
        )
    }

    @Test
    fun `SOLANADEXA-13 AC 6 no route within the hop limit gives NO_ROUTE_FOUND`() {
        assertError(
            "?inputMint=$SOL&outputMint=$JUP&amount=1000000",
            "NO_ROUTE_FOUND",
            "No route found between these tokens.",
            422,
        )
    }

    @Test
    fun `SOLANADEXA-13 AC 6 a fresh route that cannot take the amount gives NOT_ENOUGH_LIQUIDITY`() {
        val sol = quoteToken(SOL, "SOL", 9)
        val usdc = quoteToken(USDC, "USDC", 6)
        store.publish(
            snapshotOf(
                quotePool("pool-small", sol, usdc, reserveA = 1_000_000, reserveB = 3_000_000, maxAmountIn = 500),
            ),
        )
        assertError(
            "?inputMint=$SOL&outputMint=$USDC&amount=1000",
            "NOT_ENOUGH_LIQUIDITY",
            "Not enough liquidity for this amount. A smaller amount may work.",
            422,
        )
    }

    @Test
    fun `SOLANADEXA-13 AC 6 amount 0 gives AMOUNT_NOT_VALID`() {
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=0", "AMOUNT_NOT_VALID", "Amount not valid.", 400)
    }

    @Test
    fun `SOLANADEXA-13 AC 6 a negative amount gives AMOUNT_NOT_VALID`() {
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=-5", "AMOUNT_NOT_VALID", "Amount not valid.", 400)
    }

    @Test
    fun `SOLANADEXA-13 AC 6 an amount that is not a number gives AMOUNT_NOT_VALID`() {
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=abc", "AMOUNT_NOT_VALID", "Amount not valid.", 400)
    }

    @Test
    fun `SOLANADEXA-13 AC 6 PD-14 an amount with decimal places gives AMOUNT_NOT_VALID`() {
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=1.5", "AMOUNT_NOT_VALID", "Amount not valid.", 400)
    }

    @Test
    fun `SOLANADEXA-13 AC 6 PD-14 an amount above the largest token amount gives AMOUNT_NOT_VALID`() {
        // 18,446,744,073,709,551,616 is one above the largest unsigned 64-bit number.
        assertError(
            "?inputMint=$SOL&outputMint=$USDC&amount=18446744073709551616",
            "AMOUNT_NOT_VALID",
            "Amount not valid.",
            400,
        )
    }

    @Test
    fun `SOLANADEXA-13 AC 6 an amount of more than 30 digits gives AMOUNT_NOT_VALID`() {
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=1234567890123456789012345678901", "AMOUNT_NOT_VALID", "Amount not valid.", 400)
    }

    @Test
    fun `SOLANADEXA-13 AC 6 the same input and output token gives SAME_TOKEN`() {
        assertError(
            "?inputMint=$SOL&outputMint=$SOL&amount=1000",
            "SAME_TOKEN",
            "Input and output token are the same.",
            400,
        )
    }

    @Test
    fun `SOLANADEXA-13 AC 6 a token that is not in the snapshot gives TOKEN_NOT_FOUND`() {
        assertError(
            "?inputMint=$SOL&outputMint=$UNKNOWN_MINT&amount=1000",
            "TOKEN_NOT_FOUND",
            "Token not found.",
            404,
        )
    }

    @Test
    fun `8_3 a missing mint gives TOKEN_NOT_FOUND`() {
        assertError("?outputMint=$USDC&amount=1000", "TOKEN_NOT_FOUND", "Token not found.", 404)
        assertError("?inputMint=$SOL&amount=1000", "TOKEN_NOT_FOUND", "Token not found.", 404)
    }

    @Test
    fun `8_1 a missing amount gives AMOUNT_NOT_VALID and not REQUEST_NOT_VALID`() {
        assertError("?inputMint=$SOL&outputMint=$USDC", "AMOUNT_NOT_VALID", "Amount not valid.", 400)
    }

    @Test
    fun `8_1 amount given twice is one text and gives AMOUNT_NOT_VALID`() {
        // Spring joins the values with a comma: "1,2" is not a number.
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=1&amount=2", "AMOUNT_NOT_VALID", "Amount not valid.", 400)
    }

    @Test
    fun `FX-5 the answer has no price field`() {
        mockMvc
            .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.price").doesNotExist())
            .andExpect(jsonPath("$.route[0].price").doesNotExist())
    }
}
