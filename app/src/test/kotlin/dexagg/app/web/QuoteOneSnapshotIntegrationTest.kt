package dexagg.app.web

import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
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
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A clock that publishes a later snapshot when `QuoteService` asks it for the time.
 *
 * `QuoteService.quote` reads the market store first and asks the clock only inside the route search,
 * so this makes another snapshot current after the store read, without mocking `MarketStore`.
 */
class PublishingTestClock(
    private val store: MarketStore,
) : Clock() {
    /** The snapshot to publish on the next time read; `null` publishes nothing. */
    @Volatile var later: MarketSnapshot? = null

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant {
        later?.let { store.publish(it) }
        return QUOTE_NOW
    }
}

/** Replaces the `Clock` bean with [PublishingTestClock]. */
@TestConfiguration(proxyBeanMethods = false)
class PublishingTestClockConfiguration {
    @Bean
    @Primary
    fun publishingTestClock(store: MarketStore): PublishingTestClock = PublishingTestClock(store)
}

/**
 * R1-1 of SOLANADEXA-43 and ADR-020: one quote answer comes from one market snapshot.
 *
 * A different snapshot becomes current after the quote read the store. A found quote stays a 200 answer
 * with the whole 8.3 body, and every token in it is the record of the snapshot the route came from.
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
class QuoteOneSnapshotIntegrationTest {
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

    @Autowired
    lateinit var clock: PublishingTestClock

    lateinit var mockMvc: MockMvc

    private val solJson = """{"mint":"$SOL","symbol":"SOL","decimals":9}"""
    private val usdcJson = """{"mint":"$USDC","symbol":"USDC","decimals":6}"""

    private val expectedBody =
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
        """.trimIndent()

    @BeforeEach
    fun setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
        store.publish(standardQuoteSnapshot())
    }

    @AfterEach
    fun tearDown() {
        clock.later = null
        store.publish(MarketSnapshot.EMPTY)
    }

    @Test
    fun `R1-1 a later snapshot without the route tokens never turns a found quote into an error`() {
        clock.later = MarketSnapshot.EMPTY

        mockMvc
            .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(expectedBody, JsonCompareMode.STRICT))

        assertSame(MarketSnapshot.EMPTY, store.current(), "the later snapshot must have been published during the quote")
    }

    @Test
    fun `R1-1 a later snapshot with other token records does not change the answer`() {
        val laterSol = quoteToken(SOL, "LATER-SOL", 4)
        val laterUsdc = quoteToken(USDC, "LATER-USDC", 2)
        clock.later =
            MarketSnapshot(
                listOf(quotePool("later-pool", laterSol, laterUsdc, reserveA = 5_000, reserveB = 5_000)),
                mapOf(laterSol.id to laterSol, laterUsdc.id to laterUsdc),
            )

        mockMvc
            .perform(get("/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(expectedBody, JsonCompareMode.STRICT))

        val current = store.current()
        assertSame(clock.later, current, "the later snapshot must have been published during the quote")
    }
}
