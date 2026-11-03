package dexagg.jupiter

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.github.tomakehurst.wiremock.http.Fault
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.ServerSocket
import java.net.http.HttpClient
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JupiterClientTest {
    private lateinit var server: WireMockServer
    private val mapper = JsonMapper.builder().build()
    private val logger = LoggerFactory.getLogger(JupiterClient::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private var oldLevel: Level? = null

    @BeforeEach
    fun start() {
        server = WireMockServer(wireMockConfig().dynamicPort())
        server.start()
        oldLevel = logger.level
        logger.level = Level.DEBUG
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun stop() {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = oldLevel
        server.stop()
    }

    private fun client(
        apiKey: String = "",
        limit: Duration = Duration.ofSeconds(5),
        baseUrl: String = server.baseUrl(),
    ) = JupiterClient(baseUrl, apiKey, TAKER, limit, HttpClient.newHttpClient())

    private fun sample(name: String): Pair<Int, String> {
        val text = javaClass.getResource("/samples/$name.json")!!.readText()
        val response = mapper.readTree(text).get("response")
        return response.get("status").intValue() to mapper.writeValueAsString(response.get("body"))
    }

    private fun serve(name: String) {
        val (status, body) = sample(name)
        serveBody(status, body)
    }

    private fun serveBody(
        status: Int,
        body: String,
    ) {
        server.stubFor(
            get(urlPathEqualTo("/swap/v2/build")).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
            ),
        )
    }

    private val solUsdc = Triple(SOL, USDC, BigInteger("50000000000000"))

    private fun ask(
        client: JupiterClient = client(),
        pair: Triple<String, String, BigInteger> = solUsdc,
    ) = client.quote(pair.first, pair.second, pair.third)

    private fun requests() = server.allServeEvents.size

    // ---- Product: SOLANADEXA-15 AC 3 ----

    @Test
    fun `F-15 AC 3 one hop route applies both limits`() {
        serve("ok-v2-build-fast-sol-usdc-large-1-hop")
        val quote = assertIs<Quote>(ask())
        assertEquals(BigInteger("3234971572062"), quote.outAmount)
        assertEquals(1, quote.steps.size)
        assertEquals(
            RouteStep("Raydium", "58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2", SOL, USDC, quote.inAmount, quote.outAmount, 10000),
            quote.steps[0],
        )
        assertTrue(quote.fr1DexesOnlyApplied())
        assertTrue(quote.noSplitRoutesApplied())
    }

    @Test
    fun `F-15 AC 3 two hop route applies both limits`() {
        serve("ok-v2-build-fast-wif-jto-small-2-hops")
        val quote = assertIs<Quote>(ask(pair = Triple(WIF, JTO, BigInteger("10000000"))))
        assertEquals(listOf("Whirlpool", "Whirlpool"), quote.steps.map { it.label })
        assertTrue(quote.fr1DexesOnlyApplied())
        assertTrue(quote.noSplitRoutesApplied())
    }

    @Test
    fun `F-15 AC 3 split route does not apply no split routes`() {
        serve("ok-v2-build-default-sol-usdc-large-split")
        val quote = assertIs<Quote>(ask())
        assertEquals(listOf(5569, 4431), quote.steps.map { it.bps })
        assertTrue(quote.fr1DexesOnlyApplied())
        assertFalse(quote.noSplitRoutesApplied())
    }

    @Test
    fun `F-15 AC 3 label outside FR1 labels does not apply fr1 dexes only and the quote is returned`() {
        val body = sample("ok-v2-build-fast-sol-usdc-large-1-hop").second.replace("\"Raydium\"", "\"GoonFi V2\"")
        serveBody(200, body)
        val quote = assertIs<Quote>(ask())
        assertEquals("GoonFi V2", quote.steps[0].label)
        assertFalse(quote.fr1DexesOnlyApplied())
        assertTrue(quote.noSplitRoutesApplied())
    }

    // ---- Product: SOLANADEXA-15 AC 5 (client level) ----

    @Test
    fun `F-15 AC 5 every 400 sample is not available`() {
        listOf(
            "err-v1-quote-amount-not-parsed",
            "err-v1-quote-token-not-tradable",
            "err-v2-build-invalid-amount",
            "err-v2-build-missing-taker",
            "err-v2-build-no-route",
        ).forEach { name ->
            server.resetAll()
            serve(name)
            assertEquals(NotAvailable, ask(), name)
        }
    }

    @Test
    fun `F-15 AC 5 429 sample is not available`() {
        serve("err-429-too-many-requests")
        assertEquals(NotAvailable, ask())
    }

    @Test
    fun `F-15 AC 5 errors 429 500 and 502 with empty or HTML body are not available`() {
        listOf(429 to "", 500 to "", 502 to "", 429 to "<html>x</html>", 500 to "<html>x</html>", 502 to "<html>Bad Gateway</html>")
            .forEach { (status, body) ->
                server.resetAll()
                serveBody(status, body)
                assertEquals(NotAvailable, ask(), "$status $body")
            }
    }

    @Test
    fun `F-15 AC 5 no answer within the time limit is not available`() {
        val (status, body) = sample("ok-v2-build-fast-sol-usdc-large-1-hop")
        server.stubFor(
            get(urlPathEqualTo("/swap/v2/build")).willReturn(aResponse().withStatus(status).withBody(body).withFixedDelay(1000)),
        )
        val started = System.nanoTime()
        assertEquals(NotAvailable, ask(client(limit = Duration.ofMillis(300))))
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofMillis(900))
    }

    @Test
    fun `F-15 AC 5 a slow body is cut by the time limit`() {
        val (status, body) = sample("ok-v2-build-fast-sol-usdc-large-1-hop")
        server.stubFor(
            get(urlPathEqualTo("/swap/v2/build")).willReturn(
                aResponse().withStatus(status).withBody(body).withChunkedDribbleDelay(5, 2000),
            ),
        )
        assertEquals(NotAvailable, ask(client(limit = Duration.ofMillis(300))))
    }

    @Test
    fun `F-15 AC 5 connection refused is not available`() {
        val port = ServerSocket(0).use { it.localPort }
        assertEquals(NotAvailable, ask(client(baseUrl = "http://localhost:$port")))
    }

    @Test
    fun `F-15 AC 5 connection reset is not available`() {
        server.stubFor(get(urlPathEqualTo("/swap/v2/build")).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)))
        assertEquals(NotAvailable, ask())
    }

    @Test
    fun `F-15 AC 5 body that is not JSON is not available`() {
        serveBody(200, "this is not json")
        assertEquals(NotAvailable, ask())
    }

    @Test
    fun `F-15 AC 5 JSON that is not an object is not available`() {
        serveBody(200, "[1,2]")
        assertEquals(NotAvailable, ask())
    }

    private fun goodBody() = sample("ok-v2-build-fast-sol-usdc-large-1-hop").second

    private fun assertBroken(
        description: String,
        change: (String) -> String,
    ) {
        server.resetAll()
        serveBody(200, change(goodBody()))
        assertEquals(NotAvailable, ask(), description)
    }

    @Test
    fun `F-15 AC 5 a 200 body that breaks rule 3 is not available`() {
        assertBroken("other input mint") { it.replaceFirst(SOL, USDC) }
        assertBroken("other output mint") { it.replaceFirst("\"outputMint\":\"$USDC\"", "\"outputMint\":\"$SOL\"") }
        assertBroken("other inAmount") { it.replaceFirst("\"inAmount\":\"50000000000000\"", "\"inAmount\":\"49999999999999\"") }
        assertBroken("no inAmount") { it.replaceFirst("\"inAmount\":\"50000000000000\",", "") }
    }

    @Test
    fun `F-15 AC 5 a 200 body that breaks rule 4 is not available`() {
        assertBroken("outAmount number") { it.replace("\"outAmount\":\"3234971572062\",\"other", "\"outAmount\":3234971572062,\"other") }
        assertBroken("outAmount not digits") { it.replace("\"outAmount\":\"3234971572062\",\"other", "\"outAmount\":\"-5\",\"other") }
        assertBroken("outAmount too large") {
            it.replace("\"outAmount\":\"3234971572062\",\"other", "\"outAmount\":\"18446744073709551616\",\"other")
        }
        assertBroken("outAmount missing") { it.replace("\"outAmount\":\"3234971572062\",\"other", "\"other") }
    }

    @Test
    fun `F-15 AC 5 outAmount 0 and the 64-bit maximum are good`() {
        serveBody(200, goodBody().replace("\"outAmount\":\"3234971572062\",\"other", "\"outAmount\":\"0\",\"other"))
        assertEquals(BigInteger.ZERO, assertIs<Quote>(ask()).outAmount)
        server.resetAll()
        serveBody(200, goodBody().replace("\"outAmount\":\"3234971572062\",\"other", "\"outAmount\":\"18446744073709551615\",\"other"))
        assertEquals(BigInteger("18446744073709551615"), assertIs<Quote>(ask()).outAmount)
    }

    @Test
    fun `F-15 AC 5 a 200 body that breaks rule 5 is not available`() {
        assertBroken("routePlan missing") { it.replace("routePlan", "other") }
        assertBroken("routePlan empty") { Regex("\"routePlan\":\\[.*?\\}\\}\\]").replace(it, "\"routePlan\":[]") }
        assertBroken("routePlan not a list") { Regex("\"routePlan\":\\[.*?\\}\\}\\]").replace(it, "\"routePlan\":{}") }
        assertBroken("no swapInfo") { it.replace("swapInfo", "swapInf") }
        assertBroken("label number") { it.replace("\"label\":\"Raydium\"", "\"label\":5") }
        assertBroken("no label") { it.replace("\"label\":\"Raydium\",", "") }
        assertBroken("no ammKey") { it.replace("ammKey", "amm") }
        assertBroken("step inputMint missing") {
            it.replaceFirst(
                "\"inputMint\":\"$SOL\",\"outputMint\":\"$USDC\",\"inAmount\":\"50000000000000\",\"outAmount\":\"3234971572062\"}",
                "\"outputMint\":\"$USDC\",\"inAmount\":\"50000000000000\",\"outAmount\":\"3234971572062\"}",
            )
        }
        assertBroken("step inAmount not digits") {
            it.replace(
                "\"inAmount\":\"50000000000000\",\"outAmount\":\"3234971572062\"}",
                "\"inAmount\":\"5e3\",\"outAmount\":\"3234971572062\"}",
            )
        }
        assertBroken("step outAmount number") { it.replace("\"outAmount\":\"3234971572062\"}", "\"outAmount\":3}") }
    }

    @Test
    fun `F-15 AC 5 a 200 body that breaks rule 6 is not available`() {
        assertBroken("no share") { it.replace("\"percent\":100,\"bps\":10000,", "") }
        assertBroken("bps 10001") { it.replace("\"bps\":10000", "\"bps\":10001") }
        assertBroken("bps negative") { it.replace("\"bps\":10000", "\"bps\":-1") }
        assertBroken("bps decimal") { it.replace("\"bps\":10000", "\"bps\":9999.5") }
        assertBroken("bps text") { it.replace("\"bps\":10000", "\"bps\":\"10000\"") }
        assertBroken("percent over 100") { it.replace("\"percent\":100,\"bps\":10000", "\"percent\":100.5,\"bps\":null") }
        assertBroken("percent negative") { it.replace("\"percent\":100,\"bps\":10000", "\"percent\":-1,\"bps\":null") }
        assertBroken("percent text") { it.replace("\"percent\":100,\"bps\":10000", "\"percent\":\"100\",\"bps\":null") }
        assertBroken("bps null and no percent") { it.replace("\"percent\":100,\"bps\":10000", "\"bps\":null") }
    }

    // ---- Technical ----

    @Test
    fun `V1 style step with null bps and percent 100 is read as 10000 bps`() {
        serveBody(200, goodBody().replace("\"percent\":100,\"bps\":10000", "\"percent\":100,\"bps\":null"))
        assertEquals(10000, assertIs<Quote>(ask()).steps[0].bps)
    }

    @Test
    fun `percent 55 point 69 without bps is read as 5569 bps`() {
        serveBody(200, goodBody().replace("\"percent\":100,\"bps\":10000", "\"percent\":55.69"))
        assertEquals(5569, assertIs<Quote>(ask()).steps[0].bps)
    }

    @Test
    fun `percent is rounded half up to a whole number of bps`() {
        serveBody(200, goodBody().replace("\"percent\":100,\"bps\":10000", "\"percent\":33.335"))
        assertEquals(3334, assertIs<Quote>(ask()).steps[0].bps)
    }

    @Test
    fun `bps is used when present even if percent differs`() {
        serveBody(200, goodBody().replace("\"percent\":100,\"bps\":10000", "\"percent\":50,\"bps\":10000"))
        assertEquals(10000, assertIs<Quote>(ask()).steps[0].bps)
    }

    @Test
    fun `unknown fields are ignored`() {
        serveBody(
            200,
            goodBody().replace("\"tipInstruction\":null", "\"tipInstruction\":null,\"swapInstruction\":{\"x\":[1,2]},\"extra\":5"),
        )
        assertIs<Quote>(ask())
    }

    @Test
    fun `request has exactly the parameters of 8 5 1 and no key header when the key is empty`() {
        serve("ok-v2-build-fast-sol-usdc-large-1-hop")
        ask()
        val request = server.allServeEvents.single().request
        assertEquals("/swap/v2/build", request.url.substringBefore('?'))
        assertEquals(
            setOf("inputMint", "outputMint", "amount", "taker", "mode", "dexes"),
            request.queryParams.keys,
        )
        assertEquals(SOL, request.queryParams["inputMint"]!!.firstValue())
        assertEquals(USDC, request.queryParams["outputMint"]!!.firstValue())
        assertEquals("50000000000000", request.queryParams["amount"]!!.firstValue())
        assertEquals(TAKER, request.queryParams["taker"]!!.firstValue())
        assertEquals("fast", request.queryParams["mode"]!!.firstValue())
        assertEquals("Raydium,Raydium CP,Raydium CLMM,Whirlpool,Meteora DLMM", request.queryParams["dexes"]!!.firstValue())
        assertTrue(request.url.contains("dexes=Raydium%2CRaydium+CP%2CRaydium+CLMM%2CWhirlpool%2CMeteora+DLMM"))
        assertFalse(request.containsHeader("x-api-key"))
        assertEquals("GET", request.method.value())
    }

    @Test
    fun `request has the x-api-key header with its value when a key is given`() {
        serve("ok-v2-build-fast-sol-usdc-large-1-hop")
        ask(client(apiKey = "secret-key-123"))
        server.verify(1, getRequestedFor(urlPathEqualTo("/swap/v2/build")).withHeader("x-api-key", equalTo("secret-key-123")))
    }

    @Test
    fun `FR1 labels are the five labels of 8 5 1`() {
        assertEquals(listOf("Raydium", "Raydium CP", "Raydium CLMM", "Whirlpool", "Meteora DLMM"), FR1_LABELS)
    }

    @Test
    fun `no retry a failed call makes exactly one request`() {
        listOf(400, 429, 500, 502).forEach { status ->
            server.resetAll()
            serveBody(status, "")
            assertEquals(NotAvailable, ask())
            assertEquals(1, requests(), "status $status")
        }
        server.resetAll()
        serveBody(200, "not json")
        ask()
        assertEquals(1, requests())
    }

    @Test
    fun `the key never appears in a log line and the reason is logged at debug`() {
        val key = "secret-key-123"
        serveBody(500, "")
        ask(client(apiKey = key))
        server.resetAll()
        serveBody(200, "not json")
        ask(client(apiKey = key))
        val port = ServerSocket(0).use { it.localPort }
        ask(client(apiKey = key, baseUrl = "http://localhost:$port"))
        val events = appender.list.toList()
        assertEquals(3, events.size)
        assertTrue(events.all { it.level == Level.DEBUG })
        assertTrue(events.none { key in it.formattedMessage || key in (it.throwableProxy?.message ?: "") })
        assertTrue(events[0].formattedMessage.contains("500"))
    }

    @Test
    fun `a good quote writes no log line`() {
        serve("ok-v2-build-fast-sol-usdc-large-1-hop")
        ask()
        assertTrue(appender.list.isEmpty())
    }

    private companion object {
        const val SOL = "So11111111111111111111111111111111111111112"
        const val USDC = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        const val WIF = "EKpQGSJtjMFqKZ9KQanSqYXRcF8fBopzLHYxdM65zcjm"
        const val JTO = "jtojtomepa8beP8AuQc6eXt5FriJwfFMwQx2v2f9mCL"
        const val TAKER = "GkwFnmMDvn3HGMpJpWBg8tgJxr3NxNvg3AXxvXVPbRGJ"
    }
}
