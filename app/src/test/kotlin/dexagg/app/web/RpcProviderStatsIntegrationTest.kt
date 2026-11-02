package dexagg.app.web

import dexagg.app.DexAggApplication
import dexagg.solana.rpc.RpcProviderPool
import dexagg.solana.rpc.RpcStatistics
import dexagg.solana.rpc.RpcStatisticsSnapshot
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.json.JsonAssert
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SOLANADEXA-34: `GET /api/v1/rpc-providers/stats` (architecture.md 8.4) in the real service, started with
 * [SpringApplicationBuilder] on a free port, with fake RPC servers as providers and a throwaway PostgreSQL.
 * The service is started by each test itself, so a test can also start it a second time (restart, AC 4).
 */
@Testcontainers
class RpcProviderStatsIntegrationTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        const val PATH = "/api/v1/rpc-providers/stats"
    }

    private val mapper = JsonMapper.builder().build()
    private val http = HttpClient.newHttpClient()

    // free-1 has the newest data (slot 7000), free-2 is two slots behind, the paid backup is never used.
    private val free1 = FakeRpcServer.start(Snapshot(slot = 7_000, epoch = 3))
    private val free2 = FakeRpcServer.start(Snapshot(slot = 6_998, epoch = 3))
    private val paid = FakeRpcServer.start(Snapshot(slot = 7_005, epoch = 3))
    private val servers = listOf(free1, free2, paid)
    private val contexts = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun tearDown() {
        contexts.forEach { it.close() }
        servers.forEach { it.stop() }
    }

    /**
     * Starts the whole service, with the settings as command-line arguments (they win over `application.yaml`).
     * The providers are set in the order `zeta-free`, `alpha-free`, `backup`.
     */
    private fun startService(): ConfigurableApplicationContext =
        SpringApplicationBuilder(DexAggApplication::class.java)
            .run(
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
                "--dexagg.rpc.providers[0].name=zeta-free",
                "--dexagg.rpc.providers[0].kind=FREE",
                "--dexagg.rpc.providers[0].url=${free1.url}",
                "--dexagg.rpc.providers[1].name=alpha-free",
                "--dexagg.rpc.providers[1].kind=FREE",
                "--dexagg.rpc.providers[1].url=${free2.url}",
                "--dexagg.rpc.providers[2].name=backup",
                "--dexagg.rpc.providers[2].kind=PAID",
                "--dexagg.rpc.providers[2].url=${paid.url}",
                // No probe during a test: only the calls of the test are counted.
                "--dexagg.rpc.probe-interval=1h",
            ).also { contexts += it }

    private fun ConfigurableApplicationContext.port(): Int = (this as WebServerApplicationContext).webServer!!.port

    private fun ConfigurableApplicationContext.getStats(): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${port()}$PATH")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun ConfigurableApplicationContext.statsBody(): String {
        val response = getStats()
        assertEquals(200, response.statusCode())
        assertTrue(
            response
                .headers()
                .firstValue("Content-Type")
                .orElse("")
                .startsWith("application/json"),
        )
        return response.body()
    }

    private fun ConfigurableApplicationContext.pool(): RpcProviderPool = getBean(RpcProviderPool::class.java)

    private fun JsonNode.fieldNames(): List<String> = propertyNames().toList()

    private fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }

    private fun zeroProvider(
        name: String,
        kind: String,
    ) = """
        { "name": "$name", "kind": "$kind", "requests": 0, "errors": 0,
          "responseTimeMs": { "p80": 0, "p90": 0, "p95": 0, "p99": 0 },
          "dataDelaySeconds": null }
        """

    @Test
    fun `SOLANADEXA-16 AC 1, AC 6, AC 7 - every provider with every field, exact names, settings order, zeros and null at start`() {
        val before = Instant.now()
        val service = startService()
        val body = service.statsBody()
        val json = mapper.readTree(body)

        val startedAt = json.get("startedAt").asString()
        assertTrue(startedAt.endsWith("Z"), "ISO-8601 UTC: $startedAt")
        assertFalse(Instant.parse(startedAt).isBefore(before.minusSeconds(1)), "startedAt is the service start: $startedAt")

        // Exact field names, nothing more (no URL, no credit field): STRICT also fails on extra fields.
        JsonAssert
            .comparator(JsonCompareMode.STRICT)
            .assertIsMatch(
                """
                { "startedAt": "$startedAt",
                  "providers": [
                    ${zeroProvider("zeta-free", "FREE")},
                    ${zeroProvider("alpha-free", "FREE")},
                    ${zeroProvider("backup", "PAID")}
                  ] }
                """,
                body,
            )
        // Field order as in architecture.md 8.4, and providers in settings order (not sorted by name).
        assertEquals(listOf("startedAt", "providers"), json.fieldNames())
        assertEquals(listOf("zeta-free", "alpha-free", "backup"), json.get("providers").items().map { it.get("name").asString() })
        json.get("providers").items().forEach { provider ->
            assertEquals(listOf("name", "kind", "requests", "errors", "responseTimeMs", "dataDelaySeconds"), provider.fieldNames())
            assertEquals(listOf("p80", "p90", "p95", "p99"), provider.get("responseTimeMs").fieldNames())
            // AC 7: "not known" is a JSON null, not a missing field.
            assertTrue(provider.get("dataDelaySeconds").isNull)
        }
        // AC 6: no credit field anywhere.
        assertFalse(body.contains("credit", ignoreCase = true), "no credit field: $body")
    }

    @Test
    fun `SOLANADEXA-16 AC 1, AC 3, AC 7 - counts, errors, percentiles, and data delay after calls and a failed call`() {
        val service = startService()
        val pool = service.pool()
        // One call to each free provider: both give a slot.
        repeat(2) { pool.getSlot() }
        // zeta-free fails one call; the call goes on to alpha-free.
        free1.mode = FakeRpcMode.DOWN
        assertEquals(6_998, pool.getSlot())

        val json = mapper.readTree(service.statsBody())
        val (zeta, alpha, backup) = json.get("providers").items()

        // AC 3: the failed call counts as a request and as an error.
        assertEquals(2, zeta.get("requests").asLong())
        assertEquals(1, zeta.get("errors").asLong())
        assertEquals(2, alpha.get("requests").asLong())
        assertEquals(0, alpha.get("errors").asLong())

        // Data delay: zeta-free has the newest slot (0), alpha-free is 2 slots behind: 2 x 0.4 s = 0.8 s.
        assertEquals("0.0", zeta.get("dataDelaySeconds").decimalValue().toPlainString())
        assertEquals("0.8", alpha.get("dataDelaySeconds").decimalValue().toPlainString())

        // Percentiles are whole milliseconds, in order.
        listOf(zeta, alpha).forEach { provider ->
            val times = provider.get("responseTimeMs")
            val values = listOf("p80", "p90", "p95", "p99").map { times.get(it) }
            assertTrue(values.all { it.isIntegralNumber && it.asLong() >= 0 }, "whole milliseconds: $times")
            assertEquals(values.map { it.asLong() }.sorted(), values.map { it.asLong() }, "p80 <= p90 <= p95 <= p99: $times")
        }

        // AC 7: the paid backup was never used: zeros and "not known", even when the others have data.
        JsonAssert.comparator(JsonCompareMode.STRICT).assertIsMatch(zeroProvider("backup", "PAID"), backup.toString())
    }

    @Test
    fun `SOLANADEXA-16 AC 4 - after a new start of the Spring context all numbers are zero`() {
        val first = startService()
        val pool = first.pool()
        repeat(2) { pool.getSlot() }
        free1.mode = FakeRpcMode.DOWN
        pool.getSlot()
        val firstJson = mapper.readTree(first.statsBody())
        assertTrue(firstJson.get("providers").items().any { it.get("requests").asLong() > 0 })
        assertTrue(firstJson.get("providers").items().any { it.get("errors").asLong() > 0 })
        assertTrue(firstJson.get("providers").items().any { !it.get("dataDelaySeconds").isNull })
        first.close()

        free1.mode = FakeRpcMode.UP
        val second = startService()
        val secondBody = second.statsBody()
        val secondJson = mapper.readTree(secondBody)
        val startedAt = secondJson.get("startedAt").asString()
        assertFalse(
            Instant.parse(startedAt).isBefore(Instant.parse(firstJson.get("startedAt").asString())),
            "the statistics start again with the new start",
        )
        JsonAssert
            .comparator(JsonCompareMode.STRICT)
            .assertIsMatch(
                """
                { "startedAt": "$startedAt",
                  "providers": [
                    ${zeroProvider("zeta-free", "FREE")},
                    ${zeroProvider("alpha-free", "FREE")},
                    ${zeroProvider("backup", "PAID")}
                  ] }
                """,
                secondBody,
            )
    }

    @Test
    fun `no provider URL is in the body`() {
        val service = startService()
        val pool = service.pool()
        repeat(2) { pool.getSlot() }
        free1.mode = FakeRpcMode.DOWN
        free2.mode = FakeRpcMode.DOWN
        pool.getSlot() // both free providers fail; the paid backup answers.

        val body = service.statsBody()
        assertTrue(
            mapper
                .readTree(body)
                .get("providers")
                .items()
                .all { it.get("requests").asLong() > 0 },
            body,
        )
        assertFalse(body.contains("http", ignoreCase = true), "no URL: $body")
        assertFalse(body.contains("127.0.0.1"), "no host: $body")
        servers.forEach { server ->
            assertFalse(body.contains(server.url.toString()), "no URL: $body")
            assertFalse(body.contains(":${server.port}"), "no port: $body")
        }
    }

    @Test
    fun `a failure while reading the statistics gives 500 INTERNAL_ERROR`() {
        val failing =
            object : RpcStatistics {
                override fun snapshot(): RpcStatisticsSnapshot = throw IllegalStateException("test-only failure")
            }
        val mockMvc: MockMvc =
            MockMvcBuilders
                .standaloneSetup(RpcProviderStatsController(failing))
                .setControllerAdvice(UnexpectedErrorHandler())
                .build()
        mockMvc
            .perform(get(PATH))
            .andExpect(status().isInternalServerError)
            .andExpect(
                content().json("""{"error":{"code":"INTERNAL_ERROR","message":"Internal error."}}""", JsonCompareMode.STRICT),
            )
    }
}
