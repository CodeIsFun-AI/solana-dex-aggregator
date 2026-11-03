package dexagg.app.web

import dexagg.core.market.ConstantProductTestPool
import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import dexagg.core.market.PoolId
import dexagg.core.market.Token
import dexagg.core.market.TokenId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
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
import java.math.BigInteger

/**
 * SOLANADEXA-39: `GET /api/v1/tokens` (architecture.md 8.2) with a test snapshot published into the `MarketStore` bean.
 * SOLANADEXA-12 AC 1 to 7 through the API; AC 9 is these tests.
 */
@SpringBootTest(
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
    ],
)
@Testcontainers
class TokenSearchIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        const val SOL = "So11111111111111111111111111111111111111112"
        const val USDC_A = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        const val USDC_B = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
        const val NO_SYMBOL = "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263"
        const val NO_POOL = "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN"
        const val UNKNOWN = "11111111111111111111111111111111"
    }

    @Autowired
    lateinit var context: WebApplicationContext

    @Autowired
    lateinit var store: MarketStore

    lateinit var mockMvc: MockMvc

    private fun token(
        address: String,
        symbol: String,
        decimals: Int = 6,
    ) = Token(TokenId("solana", address), symbol, decimals)

    private fun pool(
        id: String,
        a: Token,
        b: Token,
    ) = ConstantProductTestPool(PoolId("solana", id), a.id, b.id, BigInteger.valueOf(1_000), BigInteger.valueOf(1_000))

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        val sol = token(SOL, "SOL", 9)
        val usdcA = token(USDC_A, "USDC")
        val usdcB = token(USDC_B, "usdc")
        val noSymbol = token(NO_SYMBOL, "")
        val noPool = token(NO_POOL, "LONE")
        val all = listOf(sol, usdcA, usdcB, noSymbol, noPool)
        store.publish(
            MarketSnapshot(
                listOf(pool("p1", usdcA, sol), pool("p2", usdcB, sol), pool("p3", noSymbol, sol)),
                all.associateBy { it.id },
            ),
        )
    }

    @AfterEach
    fun tearDown() {
        store.publish(MarketSnapshot.EMPTY)
    }

    private fun assertJson(
        query: String,
        expected: String,
        httpStatus: Int = 200,
    ) {
        mockMvc
            .perform(get("/api/v1/tokens$query"))
            .andExpect(status().`is`(httpStatus))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(expected, JsonCompareMode.STRICT))
    }

    @Test
    fun `SOLANADEXA-12 AC 1 AC 6 symbol result lists every token with the symbol, ignoring case, sorted by mint`() {
        assertJson(
            "?query=USDC",
            """{"tokens":[{"mint":"$USDC_A","symbol":"USDC","decimals":6},{"mint":"$USDC_B","symbol":"usdc","decimals":6}]}""",
        )
        assertJson(
            "?query=uSdC",
            """{"tokens":[{"mint":"$USDC_A","symbol":"USDC","decimals":6},{"mint":"$USDC_B","symbol":"usdc","decimals":6}]}""",
        )
    }

    @Test
    fun `SOLANADEXA-12 AC 6 a symbol prefix finds nothing`() {
        assertJson("?query=USD", """{"tokens":[]}""")
    }

    @Test
    fun `SOLANADEXA-12 AC 3 address result gives exactly that token`() {
        assertJson("?query=$SOL", """{"tokens":[{"mint":"$SOL","symbol":"SOL","decimals":9}]}""")
    }

    @Test
    fun `SOLANADEXA-12 AC 2 a token with no indexed pool is not found by symbol or by address`() {
        assertJson("?query=LONE", """{"tokens":[]}""")
        assertJson("?query=$NO_POOL", """{"error":{"code":"TOKEN_NOT_FOUND","message":"Token not found."}}""", 404)
    }

    @Test
    fun `SOLANADEXA-12 AC 4 an unknown address gives 404 TOKEN_NOT_FOUND`() {
        assertJson("?query=$UNKNOWN", """{"error":{"code":"TOKEN_NOT_FOUND","message":"Token not found."}}""", 404)
    }

    @Test
    fun `SOLANADEXA-12 AC 7 a token with no symbol has an empty symbol and is found only by address`() {
        assertJson("?query=$NO_SYMBOL", """{"tokens":[{"mint":"$NO_SYMBOL","symbol":"","decimals":6}]}""")
        assertJson("?query=", """{"tokens":[]}""")
    }

    @Test
    fun `8_2 a missing query gives an empty list and not REQUEST_NOT_VALID`() {
        assertJson("", """{"tokens":[]}""")
    }

    @Test
    fun `8_1 query given twice is one text and gives neither 400 nor 500`() {
        // Spring joins the values with a comma: "USDC,USDC" is no symbol and no address.
        assertJson("?query=USDC&query=USDC", """{"tokens":[]}""")
        assertJson("?query=$SOL&query=$SOL", """{"tokens":[]}""")
    }

    @Test
    fun `8_2 a query longer than 64 characters gives an empty list`() {
        assertJson("?query=" + "a".repeat(65), """{"tokens":[]}""")
    }

    @Test
    fun `8_2 the query is trimmed`() {
        mockMvc
            .perform(get("/api/v1/tokens").param("query", " $SOL "))
            .andExpect(status().isOk)
            .andExpect(content().json("""{"tokens":[{"mint":"$SOL","symbol":"SOL","decimals":9}]}""", JsonCompareMode.STRICT))
    }

    @Test
    fun `FX-5 the answer has no price field`() {
        mockMvc
            .perform(get("/api/v1/tokens?query=SOL"))
            .andExpect(status().isOk)
            .andExpect(content().json("""{"tokens":[{"mint":"$SOL","symbol":"SOL","decimals":9}]}""", JsonCompareMode.STRICT))
    }

    @Test
    fun `the first start gives nothing`() {
        store.publish(MarketSnapshot.EMPTY)
        assertJson("?query=USDC", """{"tokens":[]}""")
        assertJson("?query=$SOL", """{"error":{"code":"TOKEN_NOT_FOUND","message":"Token not found."}}""", 404)
    }
}
