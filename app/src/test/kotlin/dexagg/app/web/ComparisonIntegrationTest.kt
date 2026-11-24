package dexagg.app.web

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.jayway.jsonpath.JsonPath
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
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
import kotlin.test.assertEquals
import com.github.tomakehurst.wiremock.client.WireMock.get as wireMockGet

/**
 * SOLANADEXA-75: `GET /api/v1/compare` (architecture.md 8.5.3) with a test snapshot published into the
 * `MarketStore` bean, a fixed `Clock`, and WireMock as Jupiter.
 *
 * SOLANADEXA-15 AC 2, 3, 4, 5, 6, 7 and AC 8: Jupiter's answers are faked with WireMock, never the real API.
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
class ComparisonIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        /** The fake Jupiter of every comparison test (SOLANADEXA-15 AC 8). */
        @JvmStatic
        val jupiter = WireMockServer(wireMockConfig().dynamicPort())

        @JvmStatic
        @DynamicPropertySource
        fun jupiterAddress(registry: DynamicPropertyRegistry) {
            jupiter.start()
            registry.add("dexagg.jupiter.base-url") { jupiter.baseUrl() }
        }

        @JvmStatic
        @AfterAll
        fun stopJupiter() {
            jupiter.stop()
        }
    }

    @Autowired
    lateinit var context: WebApplicationContext

    @Autowired
    lateinit var store: MarketStore

    lateinit var mockMvc: MockMvc

    private val solJson = """{"mint":"$SOL","symbol":"SOL","decimals":9}"""
    private val usdcJson = """{"mint":"$USDC","symbol":"USDC","decimals":6}"""
    private val jupiterPool = "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2"

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        store.publish(standardQuoteSnapshot())
        jupiter.resetAll()
    }

    @AfterEach
    fun tearDown() {
        store.publish(MarketSnapshot.EMPTY)
    }

    private fun step(
        label: String,
        pool: String,
        inputMint: String,
        outputMint: String,
        inAmount: String,
        outAmount: String,
        bps: Int,
    ): String =
        """
        {
          "bps": $bps,
          "swapInfo": {
            "ammKey": "$pool",
            "label": "$label",
            "inputMint": "$inputMint",
            "outputMint": "$outputMint",
            "inAmount": "$inAmount",
            "outAmount": "$outAmount"
          }
        }
        """.trimIndent()

    private fun body(
        inputMint: String = SOL,
        outputMint: String = USDC,
        inAmount: String = "1000000",
        outAmount: String = "1485000",
        steps: List<String> =
            listOf(
                step("Raydium", jupiterPool, inputMint, outputMint, inAmount, outAmount, 10_000),
            ),
    ): String =
        """
        {
          "inputMint": "$inputMint",
          "outputMint": "$outputMint",
          "inAmount": "$inAmount",
          "outAmount": "$outAmount",
          "routePlan": [ ${steps.joinToString(", ")} ]
        }
        """.trimIndent()

    private fun serve(
        status: Int = 200,
        body: String = body(),
        delayMs: Int = 0,
    ) {
        val response = aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)
        if (delayMs > 0) response.withFixedDelay(delayMs)
        jupiter.stubFor(wireMockGet(urlPathEqualTo("/swap/v2/build")).willReturn(response))
    }

    private fun assertComparison(
        query: String,
        expected: String,
    ) {
        mockMvc
            .perform(get("/api/v1/compare$query"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(expected, JsonCompareMode.STRICT))
    }

    private fun assertError(
        query: String,
        code: String,
        message: String,
    ) {
        mockMvc
            .perform(get("/api/v1/compare$query"))
            .andExpect(status().isBadRequest)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json("""{"error":{"code":"$code","message":"$message"}}""", JsonCompareMode.STRICT))
    }

    private fun noJupiterRequest() {
        jupiter.verify(0, getRequestedFor(urlPathEqualTo("/swap/v2/build")))
    }

    @Test
    fun `F-15 AC 2 AC 3 AC 7 a comparison has both routes with their hops, both outputs, the name and the difference`() {
        serve()

        assertComparison(
            "?inputMint=$SOL&outputMint=$USDC&amount=1000000",
            """
            {
              "ours": {
                "quote": {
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
                },
                "error": null
              },
              "jupiter": {
                "name": "Jupiter Metis",
                "available": true,
                "message": null,
                "inAmount": "1000000",
                "outAmount": "1485000",
                "route": [
                  {
                    "dex": "Raydium",
                    "pool": "$jupiterPool",
                    "input": $solJson,
                    "output": $usdcJson,
                    "inAmount": "1000000",
                    "outAmount": "1485000",
                    "bps": 10000
                  }
                ],
                "limits": { "fr1DexesOnly": "APPLIED", "noSplitRoutes": "APPLIED" }
              },
              "difference": "+1.01 %"
            }
            """,
        )
        // The technical rule: with no key, no x-api-key header is sent.
        jupiter.verify(1, getRequestedFor(urlPathEqualTo("/swap/v2/build")).withoutHeader("x-api-key"))
    }

    @Test
    fun `F-15 AC 2 a two-hop Jupiter route keeps the hops in Jupiter's order`() {
        serve(
            body =
                body(
                    outputMint = USDC,
                    outAmount = "1485000",
                    steps =
                        listOf(
                            step("Raydium", jupiterPool, SOL, USDC, "1000000", "1485000", 5000),
                            step("Whirlpool", "jup-pool-2", SOL, USDC, "1000000", "1485000", 5000),
                        ),
                ),
        )

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jupiter.route.length()").value(2))
            .andExpect(jsonPath("$.jupiter.route[0].dex").value("Raydium"))
            .andExpect(jsonPath("$.jupiter.route[1].dex").value("Whirlpool"))
            .andExpect(jsonPath("$.jupiter.outAmount").value("1485000"))
            .andExpect(jsonPath("$.difference").value("+1.01 %"))
    }

    @Test
    fun `F-15 AC 3 a route that breaks both limits gives NOT_APPLIED and the quote is still in the body`() {
        serve(
            body =
                body(
                    steps =
                        listOf(
                            step("Raydium", jupiterPool, SOL, USDC, "1000000", "1485000", 5000),
                            step("GoonFi V2", "jup-pool-2", SOL, USDC, "1000000", "1485000", 5000),
                        ),
                ),
        )

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.jupiter.limits.fr1DexesOnly").value("NOT_APPLIED"))
            .andExpect(jsonPath("$.jupiter.limits.noSplitRoutes").value("NOT_APPLIED"))
            .andExpect(jsonPath("$.jupiter.outAmount").value("1485000"))
            .andExpect(jsonPath("$.ours.quote.outAmount").value("1500000"))
    }

    @Test
    fun `F-15 AC 3 AC 4 a not available Jupiter gives null limits, amounts and route, and there is no verdict`() {
        serve(status = 500, body = """{"error":"boom"}""")

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ours.quote.outAmount").value("1500000"))
            .andExpect(jsonPath("$.jupiter.name").value("Jupiter Metis"))
            .andExpect(jsonPath("$.jupiter.available").value(false))
            .andExpect(jsonPath("$.jupiter.message").value("Jupiter quote not available."))
            .andExpect(jsonPath("$.jupiter.inAmount").doesNotExist())
            .andExpect(jsonPath("$.jupiter.outAmount").doesNotExist())
            .andExpect(jsonPath("$.jupiter.route").doesNotExist())
            .andExpect(jsonPath("$.jupiter.limits").doesNotExist())
            .andExpect(jsonPath("$.difference").doesNotExist())
            .andExpect(jsonPath("$.verdict").doesNotExist())
            .andExpect(jsonPath("$.pass").doesNotExist())
            .andExpect(jsonPath("$.fail").doesNotExist())
    }

    @Test
    fun `F-15 AC 4 the answer has no pass or fail field anywhere`() {
        serve()

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.verdict").doesNotExist())
            .andExpect(jsonPath("$.pass").doesNotExist())
            .andExpect(jsonPath("$.fail").doesNotExist())
            .andExpect(jsonPath("$.ours.verdict").doesNotExist())
            .andExpect(jsonPath("$.ours.pass").doesNotExist())
            .andExpect(jsonPath("$.jupiter.verdict").doesNotExist())
            .andExpect(jsonPath("$.jupiter.pass").doesNotExist())
    }

    @Test
    fun `F-15 AC 5 too many requests gives our quote and the one message`() {
        serve(status = 429, body = """{"error":"too many requests"}""")

        assertJupiterNotAvailable("?inputMint=$SOL&outputMint=$USDC&amount=1000000")
    }

    @Test
    fun `F-15 AC 5 an answer the tool cannot read gives our quote and the one message`() {
        serve(status = 200, body = "<html>not json</html>")

        assertJupiterNotAvailable("?inputMint=$SOL&outputMint=$USDC&amount=1000000")
    }

    @Test
    fun `F-15 AC 5 no answer within 5 seconds gives our quote and the one message`() {
        // The one slow test: a WireMock delay of 6 s against the 5 s limit of PD-25.
        serve(delayMs = 6_000)

        assertJupiterNotAvailable("?inputMint=$SOL&outputMint=$USDC&amount=1000000")
    }

    private fun assertJupiterNotAvailable(query: String) {
        mockMvc
            .perform(get("/api/v1/compare$query"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ours.quote.outAmount").value("1500000"))
            .andExpect(jsonPath("$.jupiter.name").value("Jupiter Metis"))
            .andExpect(jsonPath("$.jupiter.available").value(false))
            .andExpect(jsonPath("$.jupiter.message").value("Jupiter quote not available."))
            .andExpect(jsonPath("$.difference").doesNotExist())
    }

    @Test
    fun `F-15 AC 6 8_1 an amount that is not a number gives 400 AMOUNT_NOT_VALID and Jupiter is not asked`() {
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=abc", "AMOUNT_NOT_VALID", "Amount not valid.")
        noJupiterRequest()
    }

    @Test
    fun `F-15 AC 6 8_1 a missing amount gives 400 AMOUNT_NOT_VALID and Jupiter is not asked`() {
        assertError("?inputMint=$SOL&outputMint=$USDC", "AMOUNT_NOT_VALID", "Amount not valid.")
        noJupiterRequest()
    }

    @Test
    fun `F-15 AC 6 PD-27 an amount that our quote refuses gives 400 AMOUNT_NOT_VALID and Jupiter is not asked`() {
        assertError("?inputMint=$SOL&outputMint=$USDC&amount=0", "AMOUNT_NOT_VALID", "Amount not valid.")
        noJupiterRequest()
    }

    @Test
    fun `F-15 AC 6 PD-27 the same token gives 400 SAME_TOKEN and Jupiter is not asked`() {
        assertError("?inputMint=$SOL&outputMint=$SOL&amount=1000", "SAME_TOKEN", "Input and output token are the same.")
        noJupiterRequest()
    }

    @Test
    fun `F-15 AC 6 a token not found shows our error with Jupiter's quote`() {
        serve(
            body =
                body(
                    outputMint = UNKNOWN_MINT,
                    inAmount = "1000",
                    outAmount = "1485",
                    steps = listOf(step("Raydium", jupiterPool, SOL, UNKNOWN_MINT, "1000", "1485", 10_000)),
                ),
        )

        assertComparison(
            "?inputMint=$SOL&outputMint=$UNKNOWN_MINT&amount=1000",
            """
            {
              "ours": {
                "quote": null,
                "error": { "code": "TOKEN_NOT_FOUND", "message": "Token not found." }
              },
              "jupiter": {
                "name": "Jupiter Metis",
                "available": true,
                "message": null,
                "inAmount": "1000",
                "outAmount": "1485",
                "route": [
                  {
                    "dex": "Raydium",
                    "pool": "$jupiterPool",
                    "input": $solJson,
                    "output": { "mint": "$UNKNOWN_MINT", "symbol": "", "decimals": null },
                    "inAmount": "1000",
                    "outAmount": "1485",
                    "bps": 10000
                  }
                ],
                "limits": { "fr1DexesOnly": "APPLIED", "noSplitRoutes": "APPLIED" }
              },
              "difference": null
            }
            """,
        )
    }

    @Test
    fun `F-15 AC 6 no route found shows our error with Jupiter's quote and no difference`() {
        serve(
            body =
                body(
                    outputMint = JUP,
                    outAmount = "2000",
                    steps = listOf(step("Whirlpool", "jup-pool-3", SOL, JUP, "1000000", "2000", 10_000)),
                ),
        )

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$JUP&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ours.quote").doesNotExist())
            .andExpect(jsonPath("$.ours.error.code").value("NO_ROUTE_FOUND"))
            .andExpect(jsonPath("$.ours.error.message").value("No route found between these tokens."))
            .andExpect(jsonPath("$.jupiter.available").value(true))
            .andExpect(jsonPath("$.jupiter.outAmount").value("2000"))
            .andExpect(jsonPath("$.difference").doesNotExist())
    }

    @Test
    fun `F-15 AC 6 old data shows our error with Jupiter's quote`() {
        val sol = quoteToken(SOL, "SOL", 9)
        val usdc = quoteToken(USDC, "USDC", 6)
        store.publish(
            snapshotOf(quotePool("pool-old", sol, usdc, reserveA = 1_000_000, reserveB = 3_000_000, dataTime = QUOTE_NOW.minusSeconds(60))),
        )
        serve()

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ours.error.code").value("DATA_TOO_OLD"))
            .andExpect(jsonPath("$.jupiter.available").value(true))
            .andExpect(jsonPath("$.difference").doesNotExist())
    }

    @Test
    fun `F-15 AC 6 not enough liquidity shows our error with Jupiter's quote`() {
        val sol = quoteToken(SOL, "SOL", 9)
        val usdc = quoteToken(USDC, "USDC", 6)
        store.publish(
            snapshotOf(quotePool("pool-small", sol, usdc, reserveA = 1_000_000, reserveB = 3_000_000, maxAmountIn = 500)),
        )
        serve(body = body(inAmount = "1000", outAmount = "1485"))

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ours.error.code").value("NOT_ENOUGH_LIQUIDITY"))
            .andExpect(jsonPath("$.jupiter.available").value(true))
            .andExpect(jsonPath("$.difference").doesNotExist())
    }

    @Test
    fun `8_5_2 a missing mint gives our TOKEN_NOT_FOUND and a not available Jupiter with no call`() {
        assertComparison(
            "?outputMint=$USDC&amount=1000",
            """
            {
              "ours": {
                "quote": null,
                "error": { "code": "TOKEN_NOT_FOUND", "message": "Token not found." }
              },
              "jupiter": {
                "name": "Jupiter Metis",
                "available": false,
                "message": "Jupiter quote not available.",
                "inAmount": null,
                "outAmount": null,
                "route": null,
                "limits": null
              },
              "difference": null
            }
            """,
        )
        noJupiterRequest()
    }

    @Test
    fun `8_5_2 an invalid mint gives our TOKEN_NOT_FOUND and a not available Jupiter with no call`() {
        mockMvc
            .perform(get("/api/v1/compare?inputMint=not-a-mint&outputMint=$USDC&amount=1000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.ours.error.code").value("TOKEN_NOT_FOUND"))
            .andExpect(jsonPath("$.jupiter.available").value(false))
            .andExpect(jsonPath("$.jupiter.message").value("Jupiter quote not available."))
        noJupiterRequest()
    }

    @Test
    fun `CN-12 a comparison writes no log line at INFO or higher`() {
        serve()
        val logger = LoggerFactory.getLogger("dexagg.app") as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        try {
            mockMvc
                .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.difference").value("+1.01 %"))
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        assertEquals(emptyList(), appender.list.filter { it.level.isGreaterOrEqual(Level.INFO) }.map { it.formattedMessage })
    }

    @Test
    fun `F-15 AC 7 the API gives no quick-search line and the same quote as the quote endpoint`() {
        serve()

        val quoteBody =
            mockMvc
                .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
                .andExpect(status().isOk)
                .andReturn()
                .response
                .getContentAsString()

        val comparison =
            mockMvc
                .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.quickSearchLine").doesNotExist())
                .andReturn()
                .response
                .getContentAsString()

        // The `ours.quote` part is exactly the 8.3 body of the same request.
        assertEquals(JsonPath.read<Any>(quoteBody, "$"), JsonPath.read<Any>(comparison, "$.ours.quote"))
    }
}
