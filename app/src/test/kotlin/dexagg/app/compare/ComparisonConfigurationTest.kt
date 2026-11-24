package dexagg.app.compare

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import dexagg.app.settings.JupiterProperties
import dexagg.app.web.SOL
import dexagg.app.web.USDC
import dexagg.jupiter.Quote
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * SOLANADEXA-75: the Jupiter wiring of `app`. The settings give the base URL and the key; the time limit is
 * 5 seconds (PD-25); the key goes out only when it is not empty.
 */
class ComparisonConfigurationTest {
    private lateinit var server: WireMockServer
    private val configuration = ComparisonConfiguration()

    @BeforeEach
    fun start() {
        server = WireMockServer(wireMockConfig().dynamicPort())
        server.start()
        server.stubFor(
            get(urlPathEqualTo("/swap/v2/build")).willReturn(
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
    fun stop() {
        server.stop()
    }

    private fun client(apiKey: String) =
        configuration.jupiterClient(
            JupiterProperties(baseUrl = server.baseUrl(), apiKey = apiKey),
            configuration.jupiterHttpClient(),
        )

    @Test
    fun `the Jupiter time limit is 5 seconds`() {
        assertEquals(Duration.ofSeconds(5), ComparisonConfiguration.JUPITER_TIME_LIMIT)
    }

    @Test
    fun `a key in the settings is sent as the x-api-key header`() {
        assertIs<Quote>(client("test-key-75").quote(SOL, USDC, BigInteger("1000000")))

        server.verify(getRequestedFor(urlPathEqualTo("/swap/v2/build")).withHeader("x-api-key", equalTo("test-key-75")))
    }

    @Test
    fun `an empty key sends no x-api-key header`() {
        assertIs<Quote>(client("").quote(SOL, USDC, BigInteger("1000000")))

        server.verify(getRequestedFor(urlPathEqualTo("/swap/v2/build")).withoutHeader("x-api-key"))
    }
}
