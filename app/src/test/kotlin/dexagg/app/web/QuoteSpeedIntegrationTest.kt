package dexagg.app.web

import dexagg.core.market.MarketSnapshot
import dexagg.core.market.MarketStore
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SOLANADEXA-73: the speed of `GET /api/v1/quote` on a local machine (SOLANADEXA-13 AC 10, NFR-1).
 *
 * The market is the made-up one of architecture.md 5.6 point 5, built by [QuoteSpeedTestMarket]:
 * 10,000 constant-product pools and 3,000 tokens, with 2 hub tokens in 30 % of the pools, all fresh.
 * The test sends 20 warm-up requests and then 1,000 requests, one at a time, over HTTP, and reports
 * p50, p95, and p99. The product criterion is p95 below 500 ms.
 *
 * It runs by `./gradlew :app:speedTest` only (the `speed` tag is left out of `./gradlew build`).
 */
@Tag("speed")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
        "dexagg.routing.hop-limit=3",
        // The run must stay fresh while it lasts, so the snapshot is not refused as too old.
        "dexagg.indexing.freshness-limit=1h",
    ],
)
@Testcontainers
class QuoteSpeedIntegrationTest {
    companion object {
        private const val WARM_UP_REQUESTS = 20
        private const val MEASURED_REQUESTS = 1_000
        private const val BUDGET_MS = 500.0

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")
    }

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    lateinit var store: MarketStore

    @Test
    fun `SOLANADEXA-13 AC 10 p95 of 1000 quotes is below 500 ms on a market of 10000 pools`() {
        val dataTime = Instant.now()
        val snapshot = QuoteSpeedTestMarket.build(dataTime)
        assertMarketShape(snapshot)
        store.publish(snapshot)

        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        val requests =
            QuoteSpeedTestMarket.pairs.flatMap { pair ->
                QuoteSpeedTestMarket.amounts.map { amount -> Triple(pair.first, pair.second, amount) }
            }

        // Warm-up requests: not measured, so the JVM and the HTTP client are ready.
        repeat(WARM_UP_REQUESTS) { index ->
            val (input, output, amount) = requests[index % requests.size]
            send(client, input.address, output.address, amount.toString())
        }

        val timesMs = ArrayList<Double>(MEASURED_REQUESTS)
        repeat(MEASURED_REQUESTS) { index ->
            val (input, output, amount) = requests[index % requests.size]
            val start = System.nanoTime()
            send(client, input.address, output.address, amount.toString())
            timesMs += (System.nanoTime() - start) / 1_000_000.0
        }
        timesMs.sort()

        val p50 = percentile(timesMs, 50)
        val p95 = percentile(timesMs, 95)
        val p99 = percentile(timesMs, 99)
        println(
            "SOLANADEXA-73 quote speed test: ${QuoteSpeedTestMarket.POOL_COUNT} pools, " +
                "${QuoteSpeedTestMarket.TOKEN_COUNT} tokens, $MEASURED_REQUESTS requests over HTTP",
        )
        println("p50 = ${format(p50)} ms, p95 = ${format(p95)} ms, p99 = ${format(p99)} ms, max = ${format(timesMs.last())} ms")
        println("requests at or above $BUDGET_MS ms: ${timesMs.count { it >= BUDGET_MS }} of $MEASURED_REQUESTS")
        println()

        assertTrue(
            p95 < BUDGET_MS,
            "SOLANADEXA-13 AC 10: p95 must be below $BUDGET_MS ms, but it is ${format(p95)} ms (p50 ${format(p50)} ms).",
        )
    }

    /** The market must have the size and the hubs of architecture.md 5.6 point 5. */
    private fun assertMarketShape(snapshot: MarketSnapshot) {
        assertEquals(QuoteSpeedTestMarket.POOL_COUNT, snapshot.pools.size, "the market must have 10,000 pools")
        assertEquals(QuoteSpeedTestMarket.TOKEN_COUNT, snapshot.tokens.size, "the market must have 3,000 tokens")
        for (hub in listOf(QuoteSpeedTestMarket.hubA, QuoteSpeedTestMarket.hubB)) {
            assertEquals(
                QuoteSpeedTestMarket.POOL_COUNT * 30 / 100,
                snapshot.poolsOf(hub).size,
                "each hub token must be in 30 % of the pools",
            )
        }
        // The same seed and the same data time must give the same market (SOLANADEXA-73 technical criterion).
        assertEquals(snapshot.pools, QuoteSpeedTestMarket.build(snapshot.pools.first().dataTime!!).pools)
    }

    /** One HTTP quote; it must be a 200 answer with a route. */
    private fun send(
        client: HttpClient,
        input: String,
        output: String,
        amount: String,
    ) {
        val uri = URI.create("http://localhost:$port/api/v1/quote?inputMint=$input&outputMint=$output&amount=$amount")
        val request =
            HttpRequest
                .newBuilder(uri)
                .GET()
                .timeout(Duration.ofSeconds(30))
                .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), "the quote must be found, but the answer was: ${response.body()}")
        assertTrue(response.body().contains("\"route\":[{"), "the answer must hold a route, but it was: ${response.body()}")
    }

    /** The p-th percentile (nearest rank) of the sorted [times]. */
    private fun percentile(
        times: List<Double>,
        p: Int,
    ): Double = times[((times.size * p + 99) / 100 - 1).coerceIn(0, times.size - 1)]

    private fun format(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
}
