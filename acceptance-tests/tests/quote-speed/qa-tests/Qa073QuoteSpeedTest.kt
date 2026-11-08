package dexagg.app.web.qa073

// QA acceptance tests for SOLANADEXA-73: quote speed test on a 10,000-pool market
// (SOLANADEXA-13 AC 10, NFR-1, architecture.md 5.6 point 5).
// Written by QA from the task and its criteria. The test publishes the market with the developer's
// builder, checks it against the task's stated shape, and measures the quote speed over the real
// HTTP endpoint with QA's own HTTP client and percentile arithmetic.
// The spec `acceptance-tests/tests/quote-speed/solanadexa-73-quote-speed.spec.ts` copies this file
// into a clean clone of the commit under test and runs it there. Every test name starts with its
// scenario ID.

import dexagg.app.web.QuoteSpeedTestMarket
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
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("speed")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "dexagg.rpc.providers[0].name=test-provider",
        "dexagg.rpc.providers[0].kind=FREE",
        "dexagg.rpc.providers[0].url=http://localhost:1",
        "dexagg.routing.hop-limit=3",
        "dexagg.indexing.freshness-limit=1h",
    ],
)
@Testcontainers
class Qa073QuoteSpeedTest {
    companion object {
        private const val WARM_UP_REQUESTS = 20
        private const val MEASURED_REQUESTS = 1_000
        private const val BUDGET_MS = 500.0
        private const val HOP_LIMIT = 3
        private const val POOL_COUNT = 10_000
        private const val TOKEN_COUNT = 3_000
        private const val HUB_SHARE = 3_000

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")
    }

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    lateinit var store: MarketStore

    private val mapper = JsonMapper.builder().build()

    /** Q-073-1: the market has the shape the task states. */
    @Test
    fun `Q-073-1 the market has 10000 pools, 3000 tokens and two hubs in 30 percent of the pools`() {
        val dataTime = Instant.now()
        val snapshot = QuoteSpeedTestMarket.build(dataTime)

        assertEquals(POOL_COUNT, snapshot.pools.size, "the market must have 10,000 pools")
        assertEquals(TOKEN_COUNT, snapshot.tokens.size, "the market must have 3,000 tokens")
        assertEquals(
            HUB_SHARE,
            snapshot.poolsOf(QuoteSpeedTestMarket.hubA).size,
            "hub A must be in 30 % of the pools",
        )
        assertEquals(
            HUB_SHARE,
            snapshot.poolsOf(QuoteSpeedTestMarket.hubB).size,
            "hub B must be in 30 % of the pools",
        )
        for (pool in snapshot.pools) {
            assertEquals(dataTime, pool.dataTime, "every pool must be fresh with the same data time")
        }
        for (token in snapshot.tokens) {
            assertTrue(snapshot.poolsOf(token.id).isNotEmpty(), "every token of the market must have a pool")
        }
    }

    /** Q-073-2: the fixed seed makes two runs the same. */
    @Test
    fun `Q-073-2 two builds with the same fixed seed and data time give the same market`() {
        val dataTime = Instant.parse("2026-11-08T12:00:00Z")
        val first: MarketSnapshot = QuoteSpeedTestMarket.build(dataTime)
        val second: MarketSnapshot = QuoteSpeedTestMarket.build(dataTime)

        assertEquals(first.pools, second.pools, "the same seed must give the same pools and reserves")
        assertEquals(
            first.tokens.map { it.id }.sortedBy { it.address },
            second.tokens.map { it.id }.sortedBy { it.address },
            "the same seed must give the same tokens",
        )
    }

    /** Q-073-3: the 10 pairs have the composition the task states. */
    @Test
    fun `Q-073-3 the pairs are 4 hub-hub-like, 3 hub to small and 3 small to small without a direct pool`() {
        val snapshot = QuoteSpeedTestMarket.build(Instant.now())
        val pairs = QuoteSpeedTestMarket.pairs
        assertEquals(10, pairs.size, "the speed test must cycle through 10 pairs")
        assertEquals(3, QuoteSpeedTestMarket.amounts.size, "each pair must use 3 amounts")

        val hubs = setOf(QuoteSpeedTestMarket.hubA, QuoteSpeedTestMarket.hubB)
        val hubHubLike = setOf(QuoteSpeedTestMarket.hubA, QuoteSpeedTestMarket.hubB, QuoteSpeedTestMarket.big)

        val hubHubPairs = pairs.filter { it.first in hubHubLike && it.second in hubHubLike }
        val hubSmallPairs = pairs.filter { it !in hubHubPairs && ((it.first in hubs) != (it.second in hubs)) }
        val smallSmallPairs = pairs.filter { it !in hubHubPairs && it !in hubSmallPairs }

        assertEquals(4, hubHubPairs.size, "4 pairs must be hub-hub-like")
        assertEquals(
            setOf(setOf(QuoteSpeedTestMarket.hubA, QuoteSpeedTestMarket.hubB), setOf(QuoteSpeedTestMarket.hubA, QuoteSpeedTestMarket.big)),
            hubHubPairs.map { setOf(it.first, it.second) }.toSet(),
            "the hub-hub-like pairs must be both directions of hub to hub and hub to big",
        )
        for (pair in hubHubPairs) {
            assertTrue(
                snapshot.poolsBetween(pair.first, pair.second).isEmpty(),
                "a hub-hub-like pair must be more than one hop (no direct pool): $pair",
            )
        }

        assertEquals(3, hubSmallPairs.size, "3 pairs must be hub to small")
        for (pair in hubSmallPairs) {
            assertTrue(
                snapshot.poolsBetween(pair.first, pair.second).isNotEmpty(),
                "a hub to small pair must have a direct pool: $pair",
            )
        }

        assertEquals(3, smallSmallPairs.size, "3 pairs must be small to small")
        for (pair in smallSmallPairs) {
            assertTrue(
                snapshot.poolsBetween(pair.first, pair.second).isEmpty(),
                "a small to small pair must have no direct pool: $pair",
            )
        }
    }

    /** Q-073-4: SOLANADEXA-13 AC 10 over the real HTTP endpoint, measured by QA. */
    @Test
    fun `Q-073-4 SOLANADEXA-13 AC 10 p95 of 1000 HTTP quotes is below 500 ms`() {
        val snapshot = QuoteSpeedTestMarket.build(Instant.now())
        store.publish(snapshot)

        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        val requests: List<Triple<BigInteger, String, String>> =
            QuoteSpeedTestMarket.pairs.flatMap { pair ->
                QuoteSpeedTestMarket.amounts.map { amount -> Triple(amount, pair.first.address, pair.second.address) }
            }
        assertEquals(30, requests.size, "the workload must be 10 pairs x 3 amounts")

        repeat(WARM_UP_REQUESTS) { index ->
            val request = requests[index % requests.size]
            send(client, request.second, request.third, request.first.toString())
        }

        val timesMs = ArrayList<Double>(MEASURED_REQUESTS)
        repeat(MEASURED_REQUESTS) { index ->
            val request = requests[index % requests.size]
            val start = System.nanoTime()
            send(client, request.second, request.third, request.first.toString())
            timesMs += (System.nanoTime() - start) / 1_000_000.0
        }
        timesMs.sort()

        val p50 = percentile(timesMs, 50)
        val p95 = percentile(timesMs, 95)
        val p99 = percentile(timesMs, 99)
        println("SOLANADEXA-73 QA speed test: 10000 pools, 3000 tokens, $MEASURED_REQUESTS requests over HTTP")
        println("p50 = ${format(p50)} ms, p95 = ${format(p95)} ms, p99 = ${format(p99)} ms, max = ${format(timesMs.last())} ms")
        println("requests at or above $BUDGET_MS ms: ${timesMs.count { it >= BUDGET_MS }} of $MEASURED_REQUESTS")

        assertTrue(
            p95 < BUDGET_MS,
            "SOLANADEXA-13 AC 10: p95 must be below $BUDGET_MS ms, but it is ${format(p95)} ms.",
        )
    }

    /** Sends one quote over the real HTTP endpoint and checks the answer. */
    private fun send(
        client: HttpClient,
        input: String,
        output: String,
        amount: String,
    ) {
        val uri = URI.create("http://localhost:$port/api/v1/quote?inputMint=$input&outputMint=$output&amount=$amount")
        val request = HttpRequest.newBuilder(uri).GET().timeout(Duration.ofSeconds(30)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), "the quote must be found, but the answer was: ${response.body()}")
        val route = mapper.readTree(response.body()).path("route")
        assertTrue(route.isArray && route.size() in 1..HOP_LIMIT, "the answer must have 1 to $HOP_LIMIT hops: ${response.body()}")
    }

    /** The p-th percentile (nearest rank) of the sorted [times]. */
    private fun percentile(
        times: List<Double>,
        p: Int,
    ): Double = times[((times.size * p + 99) / 100 - 1).coerceIn(0, times.size - 1)]

    private fun format(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
}
