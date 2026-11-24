package dexagg.app.qa072

// QA acceptance tests for SOLANADEXA-72 (acceptance test setup for indexing): the `acceptance` profile, the fixture
// `acceptance-tests/fixtures/indexing.json`, and the start through `main` (technical-standards.md 10; architecture.md
// 4.4, 7.8; SOLANADEXA-11 AC 12 (QA part)).
//
// The test does what QA does from the outside:
//   1. starts the three fake RPC providers on the ports of the `acceptance` profile, with the fixture snapshot and
//      slot ticks on, so the streams look live;
//   2. starts the service as a separate process from its boot jar, so it goes through `main` (startService), with a
//      throwaway PostgreSQL (Testcontainers) and the `acceptance` profile;
//   3. checks the REST API: the pools above the limit are indexed, the pool below the limit is not, and a quote for
//      a fixture pair works.
//
// The spec `solanadexa-72-acceptance-setup.spec.ts` copies this file into a clean clone of the commit under test and
// runs it with Gradle. Every test name starts with its scenario ID.

import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Qa072AppTest {
    companion object {
        private val mapper = JsonMapper.builder().build()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

        private const val SOL = "So11111111111111111111111111111111111111112"
        private const val USDC = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        private const val USELESS = "Dz9mQ9NzkBcCsuGPFJ3r1bS4wgqKMHBPiVuniW8Mbonk"

        /** The ports of `application-acceptance.yaml`; the fixture fakes must answer there. */
        private val fixedPorts = listOf(18001 to 18101, 18002 to 18102, 18003 to 18103)
    }

    private val postgres = PostgreSQLContainer("postgres:18")
    private val servers = ArrayList<FakeRpcServer>()
    private var service: Process? = null
    private var serviceLog: Path? = null
    private var port = 0

    /** Seconds from the first HTTP answer of the service until every indexed fixture token was visible. */
    private var firstIndexingSeconds = Double.MAX_VALUE

    @BeforeAll
    fun startEverything() {
        val snapshot = Snapshot.load(repoRoot().resolve("acceptance-tests/fixtures/indexing.json"))
        for ((fakePort, wsPort) in fixedPorts) {
            servers += FakeRpcServer.start(snapshot, fakePort, wsPort)
        }
        // The acceptance profile's streams must be live: QA turns slot ticks on, as the README says.
        servers.forEach { it.setSlotTicks(400) }

        postgres.start()
        startService()

        val answeredAt = System.nanoTime()
        await("the service answers", 120) { tryGet("/api/v1/tokens?query=USDC") != null }
        await("the first token for the query USDC", 60) { tokens("USDC").isNotEmpty() }
        println("QA072: the first token came %.2f s after the service answered".format(secondsSince(answeredAt)))
        await("the two USDC tokens", 60) { tokens("USDC").size == 2 }
        println("QA072: the two USDC tokens came %.2f s after the service answered".format(secondsSince(answeredAt)))
        await("the other indexed fixture tokens", 60) {
            tokens("EGO").size == 1 && tokens("PYUSD").size == 1 && tokens("USELESS").isEmpty()
        }
        firstIndexingSeconds = secondsSince(answeredAt)
        println("QA072: every indexed fixture token is visible %.2f s after the service answered".format(firstIndexingSeconds))
    }

    private fun secondsSince(startNanos: Long): Double = (System.nanoTime() - startNanos) / 1_000_000_000.0

    @AfterAll
    fun stopEverything() {
        service?.let {
            it.destroy()
            if (!it.waitFor(10, TimeUnit.SECONDS)) {
                it.destroyForcibly()
                it.waitFor(10, TimeUnit.SECONDS)
            }
        }
        service = null
        servers.forEach { it.stop() }
        servers.clear()
        postgres.stop()
        serviceLog?.let { runCatching { Files.deleteIfExists(it) } }
    }

    // ---- Q-072-1: SOLANADEXA-11 AC 12 (QA part): the pools above the limit are indexed, the pool below is not ----

    @Test
    fun `Q-072-1 SOLANADEXA-11 AC 12 QA part the fixture pools above the limit are indexed and the pool below is not`() {
        assertTrue(
            firstIndexingSeconds <= 30.0,
            "the first indexing took %.1f s, more than the 30 s limit".format(firstIndexingSeconds),
        )

        // Two pools above the limit hold a token with the symbol USDC: the real one and the second one.
        val usdcTokens = tokens("USDC")
        assertEquals(2, usdcTokens.size, "query=USDC must find the two above-limit pools with the symbol USDC")
        assertEquals(setOf("USDC"), usdcTokens.map { it.get("symbol").stringValue() }.toSet())
        assertEquals(
            setOf(USDC, usdcTokens.first { it.get("mint").stringValue() != USDC }.get("mint").stringValue()),
            usdcTokens.map { it.get("mint").stringValue() }.toSet(),
            "the two USDC tokens must have different mints",
        )

        // Above-limit pools: EGO (Raydium CPMM) and PYUSD (the transfer-fee token) are indexed.
        assertEquals(1, tokens("EGO").size, "the above-limit Raydium CPMM pool must be indexed: EGO is not found")
        assertEquals("EGO", tokens("EGO").single().get("symbol").stringValue())
        assertEquals(1, tokens("PYUSD").size, "the above-limit PYUSD pool must be indexed: PYUSD is not found")
        assertEquals("PYUSD", tokens("PYUSD").single().get("symbol").stringValue())

        // Below-limit pool (SOL/USELESS): its token is never returned, by symbol or by address.
        assertTrue(tokens("USELESS").isEmpty(), "the below-limit pool is indexed: the symbol USELESS is found")
        val byAddress = get("/api/v1/tokens?query=$USELESS")
        assertEquals(404, byAddress.statusCode, "the token of the below-limit pool must not be found by address")
        val error = mapper.readTree(byAddress.body).get("error")
        assertNotNull(error, "the 404 answer must be in the 8.1 error form: ${byAddress.body}")
        assertEquals("TOKEN_NOT_FOUND", error.get("code").stringValue())
        assertEquals("Token not found.", error.get("message").stringValue())
    }

    // ---- Q-072-5: the indexed fixture pools give a quote for one fixture pair ----

    @Test
    fun `Q-072-5 the indexed fixture pools give a quote for one fixture pair`() {
        val answer = get("/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000000")
        assertEquals(200, answer.statusCode, "the quote SOL to USDC failed: ${answer.body}")
        val outAmount = mapper.readTree(answer.body).get("outAmount").stringValue().toBigInteger()
        assertTrue(outAmount.signum() > 0, "the quote has no output amount: ${answer.body}")
    }

    // ---- Helpers ----

    /**
     * Starts the service from its boot jar as a separate process, so that it goes through `main` and
     * `startService` starts the indexer (architecture.md 7.8, technical-standards.md 10). A plain Spring context
     * would not start the indexer.
     */
    private fun startService() {
        val jar =
            repoRoot().resolve("app/build/libs").toFile()
                .listFiles()
                ?.firstOrNull { it.name.endsWith(".jar") && !it.name.endsWith("-plain.jar") }
                ?: error("no boot jar in app/build/libs; the spec builds it with :app:bootJar")
        port = freePort()
        serviceLog = Files.createTempFile("qa072-service", ".log")
        val env: MutableMap<String, String> =
            System.getenv().filterKeys { !it.startsWith("DEXAGG_") && !it.startsWith("SPRING_") }.toMutableMap()
        service =
            ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar",
                jar.absolutePath,
                "--spring.profiles.active=acceptance",
                "--server.port=$port",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
            ).also { it.environment().clear(); it.environment().putAll(env) }
                .redirectErrorStream(true)
                .redirectOutput(serviceLog!!.toFile())
                .start()
    }

    /** The repository root of the clean clone: the folder that holds `acceptance-tests/fixtures/indexing.json`. */
    private fun repoRoot(): Path {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("acceptance-tests/fixtures/indexing.json"))) return dir
            dir = dir.parent
        }
        error("the test does not run inside the repository: acceptance-tests/fixtures/indexing.json is not above the working folder")
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private class Answer(
        val statusCode: Int,
        val body: String,
    )

    private fun get(path: String): Answer {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Answer(response.statusCode(), response.body())
    }

    private fun tryGet(path: String): Answer? {
        checkServiceAlive()
        return runCatching { get(path) }.getOrNull()
    }

    private fun tokens(query: String): List<JsonNode> {
        val answer = get("/api/v1/tokens?query=$query")
        if (answer.statusCode != 200) return emptyList()
        return mapper.readTree(answer.body).get("tokens").values().toList()
    }

    private fun await(
        what: String,
        timeoutSeconds: Long,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!condition()) {
            checkServiceAlive()
            check(System.nanoTime() < limit) {
                "waited too long for: $what. Service log:\n${logTail()}"
            }
            Thread.sleep(200)
        }
    }

    private fun checkServiceAlive() {
        val process = service ?: return
        check(process.isAlive) { "the service stopped before the check ended. Service log:\n${logTail()}" }
    }

    private fun logTail(): String =
        serviceLog?.let { runCatching { Files.readAllLines(it).takeLast(80).joinToString("\n") }.getOrElse { "no log" } }
            ?: "no log"
}
