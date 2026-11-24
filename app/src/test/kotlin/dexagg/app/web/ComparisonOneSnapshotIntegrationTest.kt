package dexagg.app.web

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import com.github.tomakehurst.wiremock.client.WireMock.get as wireMockGet

/**
 * SOLANADEXA-75, one-snapshot rule (architecture.md 8.3, 8.5.3, ADR-020): `ours.quote` comes only from the
 * route and the snapshot in `Found`. A different snapshot current after our quote does not change it; only the
 * token lookup of Jupiter's route reads the current snapshot.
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
@Import(PublishingTestClockConfiguration::class)
class ComparisonOneSnapshotIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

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

    @Autowired
    lateinit var clock: PublishingTestClock

    lateinit var mockMvc: MockMvc

    private val solJson = """{"mint":"$SOL","symbol":"SOL","decimals":9}"""
    private val usdcJson = """{"mint":"$USDC","symbol":"USDC","decimals":6}"""

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        store.publish(standardQuoteSnapshot())
        jupiter.stubFor(
            wireMockGet(urlPathEqualTo("/swap/v2/build")).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {
                          "inputMint": "$SOL",
                          "outputMint": "$USDC",
                          "inAmount": "1000000",
                          "outAmount": "1485000",
                          "routePlan": [
                            {
                              "bps": 10000,
                              "swapInfo": {
                                "ammKey": "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2",
                                "label": "Raydium",
                                "inputMint": "$SOL",
                                "outputMint": "$USDC",
                                "inAmount": "1000000",
                                "outAmount": "1485000"
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            ),
        )
    }

    @AfterEach
    fun tearDown() {
        clock.later = null
        store.publish(MarketSnapshot.EMPTY)
    }

    @Test
    fun `ADR-020 a snapshot without our route tokens does not change ours quote`() {
        clock.later = MarketSnapshot.EMPTY

        mockMvc
            .perform(get("/api/v1/compare?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(
                content().json(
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
                            "pool": "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2",
                            "input": { "mint": "$SOL", "symbol": "", "decimals": null },
                            "output": { "mint": "$USDC", "symbol": "", "decimals": null },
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
                    JsonCompareMode.STRICT,
                ),
            )
    }
}
