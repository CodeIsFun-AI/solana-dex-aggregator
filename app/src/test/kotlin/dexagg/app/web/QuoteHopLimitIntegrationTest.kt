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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * SOLANADEXA-43: SOLANADEXA-13 AC 3 through the API. The owner sets `dexagg.routing.hop-limit` to 1 with no
 * code change (PD-9), so a two-hop-only pair has no route, while a direct pair still has one.
 *
 * The same two-hop pair gives a route with the default limit of 3 in [QuoteIntegrationTest].
 */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
        "dexagg.routing.hop-limit=1",
    ],
)
@Testcontainers
@Import(QuoteTestClockConfiguration::class)
class QuoteHopLimitIntegrationTest {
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

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        store.publish(standardQuoteSnapshot())
    }

    @AfterEach
    fun tearDown() {
        store.publish(MarketSnapshot.EMPTY)
    }

    @Test
    fun `SOLANADEXA-13 AC 3 with hop limit 1 a two-hop-only pair gives NO_ROUTE_FOUND`() {
        mockMvc
            .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$BONK&amount=1000000"))
            .andExpect(status().`is`(422))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(
                content().json(
                    """{"error":{"code":"NO_ROUTE_FOUND","message":"No route found between these tokens."}}""",
                    JsonCompareMode.STRICT,
                ),
            )
    }

    @Test
    fun `SOLANADEXA-13 AC 3 with hop limit 1 a direct pair still gives a route`() {
        mockMvc
            .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(
                content().json(
                    """
                    {
                      "inputToken": {"mint":"$SOL","symbol":"SOL","decimals":9},
                      "outputToken": {"mint":"$USDC","symbol":"USDC","decimals":6},
                      "inAmount": "1000000",
                      "outAmount": "1500000",
                      "dataAgeMs": 2000,
                      "route": [
                        {
                          "dex": "Raydium AMM v4",
                          "pool": "pool-sol-usdc",
                          "input": {"mint":"$SOL","symbol":"SOL","decimals":9},
                          "output": {"mint":"$USDC","symbol":"USDC","decimals":6},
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
}
