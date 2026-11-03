package dexagg.jupiter.qa074

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import dexagg.jupiter.JupiterClient
import dexagg.jupiter.JupiterResult
import dexagg.jupiter.NotAvailable
import dexagg.jupiter.Quote
import dexagg.jupiter.fr1DexesOnlyApplied
import dexagg.jupiter.noSplitRoutesApplied
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA acceptance tests of SOLANADEXA-74. Scenario IDs Q-074-n are the first word of each test name.
 * Only the public JupiterClient, the two route checks, and WireMock as Jupiter are used.
 */
class Qa074JupiterClientTest {
    private val mapper = JsonMapper.builder().build()
    private val server = WireMockServer(options().dynamicPort())
    private val taker = "TakerQaPublicAddress1111111111111111111111111"
    private val key = "qa-secret-key-9f8e7d6c"
    private val path = "/swap/v2/build"

    @BeforeEach fun start() = server.start()

    @AfterEach fun stop() = server.stop()

    private fun client(
        apiKey: String = "",
        limit: Duration = Duration.ofSeconds(5),
        base: String = "http://localhost:${server.port()}",
    ) = JupiterClient(base, apiKey, taker, limit, HttpClient.newHttpClient())

    private fun sampleFile(name: String): JsonNode {
        val dir = Path.of("src/test/resources/samples")
        return mapper.readTree(Files.readString(dir.resolve("$name.json")))
    }

    private fun sampleBody(name: String): ObjectNode = sampleFile(name).get("response").get("body") as ObjectNode

    private fun sampleStatus(name: String): Int = sampleFile(name).get("response").get("status").asInt()

    private fun stubBody(
        body: String,
        status: Int = 200,
    ) = server.stubFor(
        get(urlPathEqualTo(path)).willReturn(
            aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
        ),
    )

    private fun ask(
        body: ObjectNode,
        c: JupiterClient = client(),
    ): JupiterResult =
        c.quote(body.get("inputMint").asString(), body.get("outputMint").asString(), BigInteger(body.get("inAmount").asString()))

    private fun serve(name: String): Pair<ObjectNode, JupiterResult> {
        val body = sampleBody(name)
        stubBody(body.toString())
        return body to ask(body)
    }

    private fun steps(body: ObjectNode) = body.get("routePlan") as ArrayNode

    private fun mutated(
        name: String = "ok-v2-build-fast-sol-usdc-large-1-hop",
        change: (ObjectNode) -> Unit,
    ): JupiterResult {
        val body = sampleBody(name).deepCopy()
        change(body)
        // Ask with the original request values: take them from the sample, not from the changed body.
        val original = sampleBody(name)
        stubBody(body.toString())
        return ask(original)
    }

    // ---- F-15 AC 3 ----

    @Test fun `Q-074-1 F-15 AC 3 one hop route applies both limits`() {
        val (_, result) = serve("ok-v2-build-fast-sol-usdc-large-1-hop")
        val quote = assertIs<Quote>(result)
        assertEquals(1, quote.steps.size)
        assertTrue(quote.fr1DexesOnlyApplied())
        assertTrue(quote.noSplitRoutesApplied())
    }

    @Test fun `Q-074-2 F-15 AC 3 two hop route applies both limits`() {
        val (body, result) = serve("ok-v2-build-fast-wif-jto-small-2-hops")
        val quote = assertIs<Quote>(result)
        assertEquals(2, quote.steps.size)
        assertEquals(BigInteger(body.get("outAmount").asString()), quote.outAmount)
        assertTrue(quote.fr1DexesOnlyApplied())
        assertTrue(quote.noSplitRoutesApplied())
    }

    @Test fun `Q-074-3 F-15 AC 3 split route is returned and no split routes is not applied`() {
        val (_, result) = serve("ok-v2-build-default-sol-usdc-large-split")
        val quote = assertIs<Quote>(result)
        assertTrue(quote.steps.size >= 2)
        assertFalse(quote.noSplitRoutesApplied())
        assertTrue(quote.fr1DexesOnlyApplied())
    }

    @Test fun `Q-074-4 F-15 AC 3 label outside FR1 labels is not applied and the quote is returned`() {
        val result =
            mutated {
                (steps(it).get(0).get("swapInfo") as ObjectNode).put("label", "GoonFi V2")
            }
        val quote = assertIs<Quote>(result)
        assertEquals("GoonFi V2", quote.steps[0].label)
        assertFalse(quote.fr1DexesOnlyApplied())
        assertTrue(quote.noSplitRoutesApplied())
    }

    @Test fun `Q-074-5 F-15 AC 3 each of the five labels alone is applied`() {
        for (label in listOf("Raydium", "Raydium CP", "Raydium CLMM", "Whirlpool", "Meteora DLMM")) {
            server.resetAll()
            val result = mutated { (steps(it).get(0).get("swapInfo") as ObjectNode).put("label", label) }
            assertTrue(assertIs<Quote>(result).fr1DexesOnlyApplied(), label)
        }
    }

    @Test fun `Q-074-6 F-15 AC 3 one step with bps below 10000 is not no split`() {
        val result = mutated { (steps(it).get(0) as ObjectNode).put("bps", 9999) }
        assertFalse(assertIs<Quote>(result).noSplitRoutesApplied())
    }

    // ---- F-15 AC 5 ----

    @Test fun `Q-074-7 F-15 AC 5 every 400 sample is NotAvailable`() {
        val samples = Files.list(Path.of("src/test/resources/samples")).use { s -> s.map { it.fileName.toString().removeSuffix(".json") }.toList() }
        val errors = samples.filter { it.startsWith("err-") && sampleStatus(it) == 400 }
        assertTrue(errors.size >= 4, "found $errors")
        val request = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        for (name in errors) {
            server.resetAll()
            stubBody(sampleFile(name).get("response").get("body").toString(), 400)
            assertEquals(NotAvailable, ask(request), name)
        }
    }

    @Test fun `Q-074-8 F-15 AC 5 the 429 sample is NotAvailable`() {
        stubBody(sampleFile("err-429-too-many-requests").get("response").get("body").toString(), 429)
        assertEquals(NotAvailable, ask(sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")))
    }

    @Test fun `Q-074-9 F-15 AC 5 429 500 and 502 with empty or HTML body are NotAvailable`() {
        val request = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        for (status in listOf(429, 500, 502)) {
            for (body in listOf("", "<html><body><h1>Bad Gateway</h1></body></html>")) {
                server.resetAll()
                stubBody(body, status)
                assertEquals(NotAvailable, ask(request), "status $status body '$body'")
            }
        }
    }

    @Test fun `Q-074-10 F-15 AC 5 no answer within the time limit is NotAvailable`() {
        val body = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(200).withFixedDelay(1000).withBody(body.toString())))
        val start = System.nanoTime()
        val result = ask(body, client(limit = Duration.ofMillis(300)))
        val ms = (System.nanoTime() - start) / 1_000_000
        assertEquals(NotAvailable, result)
        assertTrue(ms < 900, "took $ms ms; the limit was 300 ms")
    }

    @Test fun `Q-074-11 F-15 AC 5 a body that arrives too slowly is NotAvailable within the limit`() {
        val body = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(200).withChunkedDribbleDelay(5, 2000).withBody(body.toString())))
        val start = System.nanoTime()
        val result = ask(body, client(limit = Duration.ofMillis(500)))
        val ms = (System.nanoTime() - start) / 1_000_000
        assertEquals(NotAvailable, result)
        assertTrue(ms < 1500, "took $ms ms; the limit was 500 ms")
    }

    @Test fun `Q-074-12 F-15 AC 5 a fast answer within the limit is a Quote`() {
        val body = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(200).withFixedDelay(100).withBody(body.toString())))
        assertIs<Quote>(ask(body, client(limit = Duration.ofSeconds(2))))
    }

    @Test fun `Q-074-13 F-15 AC 5 connection refused is NotAvailable`() {
        val port = ServerSocket(0).use { it.localPort }
        val body = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        assertEquals(NotAvailable, ask(body, client(base = "http://localhost:$port")))
    }

    @Test fun `Q-074-14 F-15 AC 5 a body that is not JSON is NotAvailable`() {
        val request = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        for (text in listOf("not json at all", "{\"inputMint\":", "<html></html>", "[1,2,3]", "\"text\"", "null")) {
            server.resetAll()
            stubBody(text)
            assertEquals(NotAvailable, ask(request), text)
        }
    }

    @Test fun `Q-074-15 F-15 AC 5 a 200 body that breaks rule 3 is NotAvailable`() {
        assertEquals(NotAvailable, mutated { it.put("inputMint", "OtherMint11111111111111111111111111111111111") })
        server.resetAll()
        assertEquals(NotAvailable, mutated { it.put("outputMint", "OtherMint11111111111111111111111111111111111") })
        server.resetAll()
        assertEquals(NotAvailable, mutated { it.put("inAmount", "1") })
        server.resetAll()
        assertEquals(NotAvailable, mutated { it.remove("inAmount") })
        server.resetAll()
        assertEquals(NotAvailable, mutated { it.remove("inputMint") })
    }

    @Test fun `Q-074-16 F-15 AC 5 a 200 body that breaks rule 4 is NotAvailable`() {
        val bad = listOf("abc", "-1", "1.5", "", "18446744073709551616", "1e5", " 7")
        for (value in bad) {
            server.resetAll()
            assertEquals(NotAvailable, mutated { it.put("outAmount", value) }, "outAmount '$value'")
        }
        server.resetAll()
        assertEquals(NotAvailable, mutated { it.put("outAmount", 123456) }, "number instead of string")
        server.resetAll()
        assertEquals(NotAvailable, mutated { it.remove("outAmount") }, "missing")
        server.resetAll()
        assertEquals(NotAvailable, mutated { it.putNull("outAmount") }, "null")
    }

    @Test fun `Q-074-17 F-15 AC 5 outAmount at the edges 0 and the 64 bit maximum is a Quote`() {
        val zero = assertIs<Quote>(mutated { it.put("outAmount", "0") })
        assertEquals(BigInteger.ZERO, zero.outAmount)
        server.resetAll()
        val max = "18446744073709551615"
        val quote = assertIs<Quote>(mutated { it.put("outAmount", max) })
        assertEquals(BigInteger(max), quote.outAmount)
    }

    @Test fun `Q-074-18 F-15 AC 5 a 200 body that breaks rule 5 is NotAvailable`() {
        fun step(it: ObjectNode) = steps(it).get(0) as ObjectNode

        fun info(it: ObjectNode) = step(it).get("swapInfo") as ObjectNode
        val cases: Map<String, (ObjectNode) -> Unit> =
            mapOf(
                "routePlan missing" to { it.remove("routePlan") },
                "routePlan empty" to { it.set("routePlan", mapper.createArrayNode()) },
                "routePlan object" to { it.set("routePlan", mapper.createObjectNode()) },
                "routePlan string" to { it.put("routePlan", "x") },
                "swapInfo missing" to { step(it).remove("swapInfo") },
                "label missing" to { info(it).remove("label") },
                "label number" to { info(it).put("label", 5) },
                "ammKey missing" to { info(it).remove("ammKey") },
                "ammKey null" to { info(it).putNull("ammKey") },
                "step inputMint missing" to { info(it).remove("inputMint") },
                "step outputMint missing" to { info(it).remove("outputMint") },
                "step inAmount not digits" to { info(it).put("inAmount", "12x") },
                "step inAmount missing" to { info(it).remove("inAmount") },
                "step outAmount negative" to { info(it).put("outAmount", "-5") },
                "step outAmount number" to { info(it).put("outAmount", 5) },
                "step outAmount missing" to { info(it).remove("outAmount") },
            )
        for ((name, change) in cases) {
            server.resetAll()
            assertEquals(NotAvailable, mutated(change = change), name)
        }
    }

    @Test fun `Q-074-19 F-15 AC 5 a 200 body that breaks rule 6 is NotAvailable`() {
        fun step(it: ObjectNode) = steps(it).get(0) as ObjectNode
        val cases: Map<String, (ObjectNode) -> Unit> =
            mapOf(
                "neither bps nor percent" to { step(it = it).also { s -> s.remove("bps"); s.remove("percent") } },
                "bps null and no percent" to { step(it).also { s -> s.putNull("bps"); s.remove("percent") } },
                "bps 10001" to { step(it).put("bps", 10001) },
                "bps negative" to { step(it).put("bps", -1) },
                "bps decimal" to { step(it).put("bps", BigDecimal("5000.5")) },
                "bps string" to { step(it).put("bps", "10000") },
                "bps null percent 100.01" to { step(it).also { s -> s.putNull("bps"); s.put("percent", BigDecimal("100.01")) } },
                "bps null percent negative" to { step(it).also { s -> s.putNull("bps"); s.put("percent", -1) } },
                "bps null percent string" to { step(it).also { s -> s.putNull("bps"); s.put("percent", "100") } },
            )
        for ((name, change) in cases) {
            server.resetAll()
            assertEquals(NotAvailable, mutated(change = change), name)
        }
    }

    // ---- Technical ----

    @Test fun `Q-074-20 Technical request has exactly the parameters of 8 5 1 and no key header when the key is empty`() {
        val body = sampleBody("ok-v2-build-fast-wif-jto-small-2-hops")
        stubBody(body.toString())
        ask(body, client(apiKey = ""))
        assertEquals(1, server.allServeEvents.size)
        val request = server.allServeEvents[0].request
        assertEquals("GET", request.method.value())
        assertEquals(path, request.url.substringBefore('?'))
        val params =
            request.url.substringAfter('?').split('&').associate {
                val (k, v) = it.split('=', limit = 2)
                k to URLDecoder.decode(v, StandardCharsets.UTF_8)
            }
        assertEquals(setOf("inputMint", "outputMint", "amount", "taker", "mode", "dexes"), params.keys)
        assertEquals(body.get("inputMint").asString(), params["inputMint"])
        assertEquals(body.get("outputMint").asString(), params["outputMint"])
        assertEquals(body.get("inAmount").asString(), params["amount"])
        assertEquals(taker, params["taker"])
        assertEquals("fast", params["mode"])
        assertEquals("Raydium,Raydium CP,Raydium CLMM,Whirlpool,Meteora DLMM", params["dexes"])
        assertFalse(request.containsHeader("x-api-key"))
    }

    @Test fun `Q-074-21 Technical a key is sent in the x-api-key header`() {
        val body = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        stubBody(body.toString())
        ask(body, client(apiKey = key))
        val request = server.allServeEvents[0].request
        assertEquals(key, request.getHeader("x-api-key"))
    }

    @Test fun `Q-074-22 Technical a V1 style step with bps null and percent 100 is read as 10000 bps`() {
        val result =
            mutated { root ->
                steps(root).forEach { s ->
                    (s as ObjectNode).putNull("bps")
                    s.put("percent", 100)
                }
            }
        val quote = assertIs<Quote>(result)
        assertTrue(quote.steps.all { it.bps == 10000 })
        assertTrue(quote.noSplitRoutesApplied())
    }

    @Test fun `Q-074-23 Technical percent 55 point 69 is read as 5569 bps`() {
        val result =
            mutated { root ->
                (steps(root).get(0) as ObjectNode).also {
                    it.remove("bps")
                    it.put("percent", BigDecimal("55.69"))
                }
            }
        val quote = assertIs<Quote>(result)
        assertEquals(5569, quote.steps[0].bps)
        assertFalse(quote.noSplitRoutesApplied())
    }

    @Test fun `Q-074-24 Technical the V1 split sample with percent steps is read in order with percent as bps`() {
        val raw = sampleBody("ok-v1-quote-sol-bonk-large-split")
        val expected = steps(raw).values().map { BigDecimal(it.get("percent").asString()).multiply(BigDecimal(100)).setScale(0, java.math.RoundingMode.HALF_UP).toInt() }
        stubBody(raw.toString())
        val quote = assertIs<Quote>(ask(raw))
        assertEquals<List<Int>>(expected, quote.steps.map { it.bps })
        assertEquals<List<String>>(steps(raw).values().map { it.get("swapInfo").get("label").asString() }, quote.steps.map { it.label })
        assertEquals<List<String>>(steps(raw).values().map { it.get("swapInfo").get("ammKey").asString() }, quote.steps.map { it.pool })
    }

    @Test fun `Q-074-25 Technical quote fields are read as given and unknown fields are ignored`() {
        val body = sampleBody("ok-v2-build-fast-wif-jto-small-2-hops")
        body.put("transaction", "AAAA").put("somethingNew", 1)
        stubBody(body.toString())
        val quote = assertIs<Quote>(ask(body))
        assertEquals(BigInteger(body.get("inAmount").asString()), quote.inAmount)
        assertEquals(BigInteger(body.get("outAmount").asString()), quote.outAmount)
        val first = steps(body).get(0).get("swapInfo")
        assertEquals(first.get("ammKey").asString(), quote.steps[0].pool)
        assertEquals(BigInteger(first.get("inAmount").asString()), quote.steps[0].inAmount)
        assertEquals(BigInteger(first.get("outAmount").asString()), quote.steps[0].outAmount)
        assertEquals(first.get("inputMint").asString(), quote.steps[0].inputMint)
        assertEquals(first.get("outputMint").asString(), quote.steps[0].outputMint)
    }

    @Test fun `Q-074-26 Technical no retry a failed call makes exactly one request`() {
        val request = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        for (status in listOf(400, 429, 500, 502, 200)) {
            server.resetAll()
            stubBody(if (status == 200) "garbage" else "", status)
            assertEquals(NotAvailable, ask(request))
            assertEquals(1, server.allServeEvents.size, "status $status")
        }
    }

    @Test fun `Q-074-27 Technical no retry after a time limit`() {
        val body = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
        server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(200).withFixedDelay(800).withBody(body.toString())))
        assertEquals(NotAvailable, ask(body, client(limit = Duration.ofMillis(200))))
        Thread.sleep(1200)
        assertEquals(1, server.allServeEvents.size)
    }

    @Test fun `Q-074-28 Technical the key never appears in a log line`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val oldLevel = root.level
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        root.level = Level.TRACE
        root.addAppender(appender)
        try {
            val good = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
            stubBody(good.toString())
            ask(good, client(apiKey = key))
            for (status in listOf(400, 429, 500, 502)) {
                server.resetAll()
                stubBody("<html>$status</html>", status)
                ask(good, client(apiKey = key))
            }
            server.resetAll()
            stubBody("not json")
            ask(good, client(apiKey = key))
            server.resetAll()
            server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withFixedDelay(800).withBody("{}")))
            ask(good, client(apiKey = key, limit = Duration.ofMillis(200)))
            val port = ServerSocket(0).use { it.localPort }
            ask(good, client(apiKey = key, base = "http://localhost:$port"))
        } finally {
            root.detachAppender(appender)
            root.level = oldLevel
        }
        val ours = appender.list.filter { it.loggerName.startsWith("dexagg.jupiter") }
        for (event in ours) {
            val text = event.formattedMessage + " " + event.throwableProxy?.message + " " + event.argumentArray?.joinToString()
            assertFalse(text.contains(key), "key in log: $text")
            assertTrue(event.level.levelInt <= Level.DEBUG.levelInt, "level above DEBUG: ${event.level} $text")
        }
        assertTrue(appender.list.none { it.formattedMessage.contains(key) }, "key in some log line")
        assertTrue(ours.isNotEmpty(), "expected DEBUG lines for the reason")
    }

    @Test fun `Q-074-29 Technical a good quote is not logged above DEBUG and shows no time`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val oldLevel = root.level
        root.level = Level.TRACE
        root.addAppender(appender)
        try {
            val good = sampleBody("ok-v2-build-fast-sol-usdc-large-1-hop")
            stubBody(good.toString())
            assertIs<Quote>(ask(good))
            server.resetAll()
            stubBody("", 500)
            ask(good)
        } finally {
            root.detachAppender(appender)
            root.level = oldLevel
        }
        val ours = appender.list.filter { it.loggerName.startsWith("dexagg.jupiter") }
        for (event in ours) {
            assertTrue(event.level.levelInt <= Level.DEBUG.levelInt, "${event.level} ${event.formattedMessage}")
            assertFalse(Regex("\\b\\d+\\s*(ms|millis|milliseconds|seconds)\\b", RegexOption.IGNORE_CASE).containsMatchIn(event.formattedMessage), event.formattedMessage)
        }
        assertNull(null)
    }
}
