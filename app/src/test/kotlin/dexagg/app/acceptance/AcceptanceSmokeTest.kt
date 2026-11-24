package dexagg.app.acceptance

import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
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
import kotlin.system.exitProcess

/**
 * SOLANADEXA-72: the acceptance smoke test. It starts the three fake RPC providers of the `acceptance` profile,
 * a throwaway PostgreSQL, and the service through `main` (the boot jar with the `acceptance` profile), then:
 *
 * 1. waits for `GET /api/v1/tokens?query=USDC` to return a token, within 30 seconds of the service answering,
 * 2. gets a quote for one fixture pair (SOL to USDC),
 * 3. checks that an above-limit pool is indexed and a below-limit pool is not.
 *
 * Run it with `./gradlew :app:acceptanceSmokeTest`. No mainnet and no real provider is used.
 */
private val mapper = JsonMapper.builder().build()
private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

private const val SOL = "So11111111111111111111111111111111111111112"
private const val USDC = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
private const val EGO = "egoS1kE1g4JuExTcvG6bB6cg5LWpACQ469uk6DTMuJq"
private const val USELESS = "Dz9mQ9NzkBcCsuGPFJ3r1bS4wgqKMHBPiVuniW8Mbonk"

private val fakePorts = listOf(18001 to 18101, 18002 to 18102, 18003 to 18103)

fun main() {
    val repo = Path.of("").toAbsolutePath()
    val snapshot = Snapshot.load(repo.resolve("acceptance-tests/fixtures/indexing.json"))
    val servers = ArrayList<FakeRpcServer>()
    var postgres: PostgreSQLContainer? = null
    var service: Process? = null
    val log = Files.createTempFile("acceptance-smoke", ".log")
    var failed = false
    try {
        for ((port, wsPort) in fakePorts) {
            servers += FakeRpcServer.start(snapshot, port, wsPort)
        }
        // Slot ticks keep the streams live, as the README says QA does with `POST /admin/slot-ticks`.
        servers.forEach { it.setSlotTicks(400) }
        println("The three fake providers are up on ports ${fakePorts.joinToString { "${it.first}/${it.second}" }}.")

        postgres = PostgreSQLContainer("postgres:18")
        postgres.start()
        println("The throwaway database is up at ${postgres.jdbcUrl}.")

        val jar = bootJar(repo)
        val port = freePort()
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        service =
            ProcessBuilder(
                java,
                "-jar",
                jar.toString(),
                "--spring.profiles.active=acceptance",
                "--server.port=$port",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
            ).redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        println("The service is starting on port $port (log: $log).")

        awaitService(port, service, log)
        val indexedAt = System.nanoTime()
        await("a token for the query USDC") { tokens(port, "USDC").isNotEmpty() }
        val indexingSeconds = (System.nanoTime() - indexedAt) / 1_000_000_000.0
        check(indexingSeconds <= 30.0) { "The first indexing took %.1f s, more than 30 s.".format(indexingSeconds) }
        println("The first indexing ended %.1f s after the service answered.".format(indexingSeconds))

        val quote = get(port, "/api/v1/quote?inputMint=$SOL&outputMint=$USDC&amount=1000000000")
        check(quote.status == 200) { "The quote SOL to USDC failed: HTTP ${quote.status} ${quote.body}" }
        val outAmount = mapper.readTree(quote.body).get("outAmount").stringValue()
        check(outAmount.toBigInteger().signum() > 0) { "The quote has no output amount: ${quote.body}" }
        println("The quote SOL to USDC gives $outAmount USDC units.")

        await("the second token with the symbol USDC") { tokens(port, "USDC").size == 2 }
        check(tokens(port, "EGO").isNotEmpty()) { "The above-limit CPMM pool is not indexed: EGO is not found." }
        check(tokens(port, "PYUSD").isNotEmpty()) { "The transfer-fee token PYUSD is not found." }
        check(tokens(port, USELESS).isEmpty()) { "The below-limit CPMM pool is indexed: USELESS is found." }

        // The fixture has 8 pools; the 7 above the limit are indexed and the one below it is not (SOLANADEXA-11 AC 12).
        val ended = awaitLog(log, Regex("The first indexing ended: (\\d+) pools in the registry, (\\d+) indexed pools"))
        check(ended.groupValues[1] == "8") { "The registry has ${ended.groupValues[1]} pools, not 8." }
        check(ended.groupValues[2] == "7") { "${ended.groupValues[2]} pools are indexed, not the 7 above the limit." }
        println("The pools above the limit are indexed and the pool below the limit is not.")
        println("ACCEPTANCE SMOKE TEST PASSED")
    } catch (e: Exception) {
        failed = true
        println("ACCEPTANCE SMOKE TEST FAILED: ${e.message}")
        e.printStackTrace()
        println("---- service log (last 80 lines) ----")
        runCatching { Files.readAllLines(log).takeLast(80).forEach(::println) }
    } finally {
        service?.let {
            it.destroy()
            if (!it.waitFor(10, TimeUnit.SECONDS)) {
                it.destroyForcibly()
                it.waitFor(10, TimeUnit.SECONDS)
            }
        }
        servers.forEach { it.stop() }
        postgres?.stop()
        Files.deleteIfExists(log)
    }
    // Leave the JVM only after the cleanup above ran: a failed test must not leave the service or the fakes behind.
    if (failed) exitProcess(1)
}

/** The boot jar of `app`, built by the Gradle task that runs this main. */
private fun bootJar(repo: Path): Path {
    val libs = repo.resolve("app/build/libs")
    Files.list(libs).use { files ->
        return files
            .filter { it.toString().endsWith(".jar") && !it.toString().endsWith("-plain.jar") }
            .findFirst()
            .orElseThrow { IllegalStateException("No boot jar in $libs; run `./gradlew :app:bootJar`.") }
    }
}

private fun freePort(): Int = ServerSocket(0).use { it.localPort }

private class Response(
    val status: Int,
    val body: String,
)

private fun get(
    port: Int,
    path: String,
): Response {
    val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    return Response(response.statusCode(), response.body())
}

private fun tokens(
    port: Int,
    query: String,
): List<JsonNode> {
    val response = get(port, "/api/v1/tokens?query=$query")
    if (response.status != 200) return emptyList()
    return mapper
        .readTree(response.body)
        .get("tokens")
        .values()
        .toList()
}

/** Waits until the service answers; a service that exits first fails the test. */
private fun awaitService(
    port: Int,
    service: Process,
    log: Path,
) {
    val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
    while (System.nanoTime() < limit) {
        check(service.isAlive) {
            "The service stopped before it answered. Log:\n${Files.readAllLines(log).takeLast(80).joinToString("\n")}"
        }
        try {
            get(port, "/api/v1/tokens?query=USDC")
            return
        } catch (e: java.io.IOException) {
            Thread.sleep(200)
        }
    }
    error("The service did not answer within 120 s. Log:\n${Files.readAllLines(log).takeLast(80).joinToString("\n")}")
}

private fun await(
    what: String,
    timeoutSeconds: Long = 30,
    condition: () -> Boolean,
) {
    val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    while (!condition()) {
        check(System.nanoTime() < limit) { "Waited too long for: $what" }
        Thread.sleep(200)
    }
}

/** Waits for a line of the service log that matches [pattern], and returns the match. */
private fun awaitLog(
    log: Path,
    pattern: Regex,
    timeoutSeconds: Long = 30,
): MatchResult {
    val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    while (true) {
        pattern.find(Files.readString(log))?.let { return it }
        check(System.nanoTime() < limit) { "Waited too long for the log line: ${pattern.pattern}" }
        Thread.sleep(200)
    }
}
