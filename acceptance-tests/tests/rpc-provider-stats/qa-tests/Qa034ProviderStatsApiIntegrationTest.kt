package dexagg.app.qa034

// QA acceptance tests for SOLANADEXA-34: GET /api/v1/rpc-providers/stats (architecture.md 8.4 and 4.3,
// SOLANADEXA-16 AC 1, 3, 4, 6, 7). The whole Spring Boot service (DexAggApplication) starts on a free port with a
// throwaway PostgreSQL (Testcontainers) and fake RPC servers as providers. The tests make RPC calls through the
// `SolanaRpc` bean, the way every other part of the service does (no HTTP API makes RPC calls yet), set the fake
// servers DOWN, HANG, or RPC_ERROR, and read the answer of the endpoint over real HTTP. The spec
// `acceptance-tests/tests/rpc-provider-stats/solanadexa-34-provider-stats.spec.ts` copies this file into a clean
// clone of the commit under test and runs it there. Every test name starts with its scenario ID.

import dexagg.app.DexAggApplication
import dexagg.solana.rpc.SolanaRpc
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.Snapshot
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Qa034ProviderStatsApiIntegrationTest {
    companion object {
        private val postgres: PostgreSQLContainer by lazy { PostgreSQLContainer("postgres:18").also { it.start() } }
        private val json = JsonMapper.builder().build()
        private val http = HttpClient.newHttpClient()
        private const val SECRET = "qa-secret-token-7f3a"
        private val PROVIDER_FIELDS = listOf("name", "kind", "requests", "errors", "responseTimeMs", "dataDelaySeconds")
        private val PERCENTILES = listOf("p80", "p90", "p95", "p99")
    }

    private val toClose = mutableListOf<AutoCloseable>()

    @AfterTest
    fun closeAll() {
        toClose.reversed().forEach { runCatching { it.close() } }
    }

    private class Answer(
        val status: Int,
        val contentType: String,
        val allow: String,
        val body: String,
    ) {
        val node: JsonNode by lazy { json.readTree(body) }
    }

    private class Service(
        val context: ConfigurableApplicationContext,
        val baseUrl: String,
    ) {
        val rpc: SolanaRpc get() = context.getBean(SolanaRpc::class.java)
    }

    /** The three fake providers, in settings order: a free one, the paid one, a free one (names not sorted). */
    private class Providers(
        val zulu: FakeRpcServer,
        val mike: FakeRpcServer,
        val alpha: FakeRpcServer,
    ) {
        val all = listOf(zulu, mike, alpha)
    }

    private fun server(slot: Long): FakeRpcServer = FakeRpcServer.start(Snapshot(slot = slot, epoch = 2)).also { toClose += AutoCloseable { it.stop() } }

    private fun providers(
        zuluSlot: Long = 7_000,
        mikeSlot: Long = 6_990,
        alphaSlot: Long = 6_998,
    ) = Providers(server(zuluSlot), server(mikeSlot), server(alphaSlot))

    private fun providerUrl(server: FakeRpcServer): String = "${server.url}?key=$SECRET"

    private fun start(providers: Providers): Service {
        val list = listOf(Triple("zulu-free", "FREE", providers.zulu), Triple("mike-paid", "PAID", providers.mike), Triple("alpha-free", "FREE", providers.alpha))
        val args =
            list.flatMapIndexed { index, (name, kind, server) ->
                listOf(
                    "--dexagg.rpc.providers[$index].name=$name",
                    "--dexagg.rpc.providers[$index].kind=$kind",
                    "--dexagg.rpc.providers[$index].url=${providerUrl(server)}",
                )
            } +
                listOf(
                    // Long probe interval: only the calls of the test are counted.
                    "--dexagg.rpc.probe-interval=1h",
                    "--dexagg.rpc.request-timeout=500ms",
                    "--server.port=0",
                    "--spring.datasource.url=${postgres.jdbcUrl}",
                    "--spring.datasource.username=${postgres.username}",
                    "--spring.datasource.password=${postgres.password}",
                )
        val context = SpringApplicationBuilder(DexAggApplication::class.java).run(*args.toTypedArray())
        toClose += AutoCloseable { context.close() }
        val port = context.environment.getProperty("local.server.port")
        return Service(context, "http://127.0.0.1:$port")
    }

    private fun Service.call(
        method: String = "GET",
        path: String = "/api/v1/rpc-providers/stats",
    ): Answer {
        val request =
            HttpRequest
                .newBuilder(URI.create(baseUrl + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Accept", "application/json")
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Answer(
            response.statusCode(),
            response.headers().firstValue("Content-Type").orElse(""),
            response.headers().allValues("Allow").joinToString(","),
            response.body(),
        )
    }

    private fun Service.stats(): Answer {
        val answer = call()
        assertEquals(200, answer.status, "HTTP status; body: ${answer.body}")
        assertTrue(answer.contentType.startsWith("application/json"), "Content-Type: ${answer.contentType}")
        return answer
    }

    private fun JsonNode.keys(): List<String> = properties().map { it.key }

    private fun Answer.provider(name: String): JsonNode =
        assertNotNull(node.get("providers").find { it.get("name").asString() == name }, "provider $name in $body")

    private fun JsonNode.long(field: String): Long {
        val value = assertNotNull(get(field), "field $field in $this")
        assertTrue(value.isIntegralNumber, "$field is a whole JSON number: $this")
        return value.asLong()
    }

    private fun JsonNode.percentiles(): List<Long> {
        val times = assertNotNull(get("responseTimeMs"), "responseTimeMs in $this")
        return PERCENTILES.map { times.long(it) }
    }

    private fun JsonNode.delay(): Double? {
        val value = assertNotNull(get("dataDelaySeconds"), "dataDelaySeconds is always written: $this")
        if (value.isNull) return null
        assertTrue(value.isNumber, "dataDelaySeconds is a JSON number or null: $this")
        return value.asDouble()
    }

    /** Every number of the provider is zero, and its data delay is null (SOLANADEXA-16 AC 7). */
    private fun assertEmpty(provider: JsonNode) {
        assertEquals(0L, provider.long("requests"), "requests: $provider")
        assertEquals(0L, provider.long("errors"), "errors: $provider")
        assertEquals(listOf(0L, 0L, 0L, 0L), provider.percentiles(), "percentiles: $provider")
        assertEquals(null, provider.delay(), "data delay: $provider")
    }

    private fun assertPercentilesInOrder(provider: JsonNode) {
        val values = provider.percentiles()
        assertTrue(values.all { it >= 0 }, "percentiles 0 or more: $provider")
        assertEquals(values.sorted(), values, "p80 <= p90 <= p95 <= p99: $provider")
    }

    private fun assertNoCreditField(node: JsonNode) {
        if (node.isObject) {
            for ((key, value) in node.properties()) {
                assertFalse(key.contains("credit", ignoreCase = true), "credit field $key in $node")
                assertNoCreditField(value)
            }
        } else if (node.isArray) {
            node.forEach { assertNoCreditField(it) }
        }
    }

    private fun assertNoUrl(
        answer: Answer,
        providers: Providers,
    ) {
        val forbidden =
            listOf(SECRET, "http:", "https:", "127.0.0.1", "localhost", "?key=") +
                providers.all.flatMap { listOf(it.url.toString(), providerUrl(it), ":${it.port}", "\"${it.port}\"") }
        val found = forbidden.filter { answer.body.contains(it) }
        assertEquals(emptyList(), found, "URL parts in the body: ${answer.body}")
        val ports = providers.all.map { it.port.toLong() }
        fun numbers(node: JsonNode): List<Long> =
            when {
                node.isObject -> node.properties().flatMap { numbers(it.value) }
                node.isArray -> node.flatMap { numbers(it) }
                node.isIntegralNumber -> listOf(node.asLong())
                else -> emptyList()
            }
        assertEquals(emptyList(), numbers(answer.node).filter { it in ports }, "a provider port as a number in ${answer.body}")
    }

    // ---------- SOLANADEXA-16 AC 1, technical: field names and order ----------

    @Test
    fun `Q-034-1 SOLANADEXA-16 AC 1 and technical - every set provider with every field, exact names and order, providers in settings order`() {
        val service = start(providers())
        service.rpc.getSlot()
        val answer = service.stats()
        assertEquals(listOf("startedAt", "providers"), answer.node.keys(), "top fields in order: ${answer.body}")
        val list = answer.node.get("providers")
        assertTrue(list.isArray, "providers is a list")
        assertEquals(listOf("zulu-free", "mike-paid", "alpha-free"), list.map { it.get("name").asString() }, "settings order")
        assertEquals(listOf("FREE", "PAID", "FREE"), list.map { it.get("kind").asString() }, "kinds")
        for (provider in list) {
            assertEquals(PROVIDER_FIELDS, provider.keys(), "provider fields in order: $provider")
            assertEquals(PERCENTILES, provider.get("responseTimeMs").keys(), "responseTimeMs fields in order: $provider")
            assertTrue(provider.get("name").isString && provider.get("kind").isString, "name and kind are text: $provider")
            provider.long("requests")
            provider.long("errors")
            provider.percentiles()
            provider.delay()
        }
    }

    // ---------- SOLANADEXA-16 AC 7 at start ----------

    @Test
    fun `Q-034-2 SOLANADEXA-16 AC 7 - right after the start every provider shows zeros and dataDelaySeconds null`() {
        val service = start(providers())
        val answer = service.stats()
        assertTrue(answer.body.contains("\"dataDelaySeconds\":null"), "null is written, not left out: ${answer.body}")
        answer.node.get("providers").forEach { assertEmpty(it) }
        assertEquals(3, answer.node.get("providers").size())
    }

    // ---------- startedAt ----------

    @Test
    fun `Q-034-3 architecture 8_4 and technical standards 13 - startedAt is ISO-8601 UTC text of the service start`() {
        val before = Instant.now().minusSeconds(1)
        val service = start(providers())
        val after = Instant.now().plusSeconds(1)
        val answer = service.stats()
        val text = answer.node.get("startedAt")
        assertTrue(text.isString, "startedAt is text: ${answer.body}")
        assertTrue(text.asString().endsWith("Z"), "UTC text ends with Z: ${text.asString()}")
        val startedAt = Instant.parse(text.asString())
        assertTrue(!startedAt.isBefore(before) && !startedAt.isAfter(after), "startedAt $startedAt between $before and $after")
        assertEquals(text.asString(), service.stats().node.get("startedAt").asString(), "startedAt does not move")
    }

    // ---------- SOLANADEXA-16 AC 1: counts and percentiles; AC 7 with traffic ----------

    @Test
    fun `Q-034-4 SOLANADEXA-16 AC 1 - requests count every call per provider, no errors, percentiles whole numbers in order`() {
        val p = providers()
        val service = start(p)
        repeat(6) { service.rpc.getSlot() }
        service.rpc.getEpochInfo()
        service.rpc.getAccountInfo("11111111111111111111111111111111")
        val answer = service.stats()
        val zulu = answer.provider("zulu-free")
        val alpha = answer.provider("alpha-free")
        assertEquals(8L, zulu.long("requests") + alpha.long("requests"), "8 calls in total: ${answer.body}")
        assertEquals(p.zulu.requestCounts().values.sum(), zulu.long("requests"), "zulu-free requests = calls seen by its server")
        assertEquals(p.alpha.requestCounts().values.sum(), alpha.long("requests"), "alpha-free requests = calls seen by its server")
        assertEquals(4L, zulu.long("requests"), "round robin: half of the calls")
        assertEquals(0L, zulu.long("errors"))
        assertEquals(0L, alpha.long("errors"))
        assertPercentilesInOrder(zulu)
        assertPercentilesInOrder(alpha)
    }

    @Test
    fun `Q-034-5 SOLANADEXA-16 AC 7 - the paid provider never used shows zeros and null while the free ones have data`() {
        val p = providers()
        val service = start(p)
        repeat(4) { service.rpc.getSlot() }
        val answer = service.stats()
        assertEquals(0L, p.mike.requestCounts().values.sum(), "the paid server got no call")
        assertEmpty(answer.provider("mike-paid"))
        assertEquals(0.0, answer.provider("zulu-free").delay(), "zulu-free has data")
    }

    // ---------- SOLANADEXA-16 AC 3 ----------

    @Test
    fun `Q-034-6 SOLANADEXA-16 AC 3 - a provider that answers HTTP 503 (DOWN) - its errors and requests go up, it stays in the answer`() {
        val p = providers()
        val service = start(p)
        repeat(2) { service.rpc.getSlot() }
        val before = service.stats()
        assertEquals(0L, before.provider("alpha-free").long("errors"))
        p.alpha.mode = FakeRpcMode.DOWN
        repeat(2) { assertEquals(7_000L, service.rpc.getSlot(), "the call goes on to zulu-free") }
        val after = service.stats()
        val alpha = after.provider("alpha-free")
        assertEquals(1L, alpha.long("errors"), "alpha-free errors after one failed call: ${after.body}")
        assertEquals(before.provider("alpha-free").long("requests") + 1, alpha.long("requests"), "the failed call is a request")
        assertEquals(0L, after.provider("zulu-free").long("errors"), "zulu-free has no error")
        assertEquals(PROVIDER_FIELDS, alpha.keys())
        assertPercentilesInOrder(alpha)
    }

    @Test
    fun `Q-034-7 SOLANADEXA-16 AC 3 - a provider that does not answer (HANG) - errors go up, and its slow call is in the percentiles`() {
        val p = providers()
        val service = start(p)
        p.zulu.mode = FakeRpcMode.HANG
        assertEquals(6_998L, service.rpc.getSlot(), "the call goes on to alpha-free")
        val answer = service.stats()
        val zulu = answer.provider("zulu-free")
        assertEquals(1L, zulu.long("requests"), answer.body)
        assertEquals(1L, zulu.long("errors"), answer.body)
        val times = zulu.percentiles()
        assertTrue(times.all { it >= 400 }, "the 500 ms timeout call is counted in the response time: ${answer.body}")
        assertPercentilesInOrder(zulu)
        assertEquals(0L, answer.provider("alpha-free").long("errors"))
    }

    @Test
    fun `Q-034-8 SOLANADEXA-16 AC 3 - a provider that answers a JSON-RPC error (RPC_ERROR) and the paid backup - errors go up`() {
        val p = providers()
        val service = start(p)
        p.zulu.mode = FakeRpcMode.RPC_ERROR
        p.alpha.mode = FakeRpcMode.RPC_ERROR
        assertEquals(6_990L, service.rpc.getSlot(), "the paid backup answers")
        p.mike.mode = FakeRpcMode.DOWN
        runCatching { service.rpc.getSlot() }
        val answer = service.stats()
        assertEquals(1L, answer.provider("zulu-free").long("errors"), answer.body)
        assertEquals(1L, answer.provider("alpha-free").long("errors"), answer.body)
        val mike = answer.provider("mike-paid")
        assertEquals(2L, mike.long("requests"), "the paid backup got 2 calls: ${answer.body}")
        assertEquals(1L, mike.long("errors"), "the paid backup failed once: ${answer.body}")
    }

    // ---------- Data delay (architecture.md 4.3, SOLANADEXA-16 AC 7 "as soon as it gives data") ----------

    @Test
    fun `Q-034-9 architecture 4_3 - data delay is (max slot - provider slot) x 0_4 to one decimal, newest is 0, unknown is null until first data`() {
        val p = providers(zuluSlot = 7_000, mikeSlot = 6_990, alphaSlot = 6_997)
        val service = start(p)
        repeat(2) { service.rpc.getSlot() }
        val first = service.stats()
        assertEquals(0.0, first.provider("zulu-free").delay(), first.body)
        assertEquals(1.2, first.provider("alpha-free").delay(), "3 slots behind: ${first.body}")
        assertEquals(null, first.provider("mike-paid").delay(), first.body)
        assertTrue(first.body.contains("\"dataDelaySeconds\":1.2"), "one decimal place: ${first.body}")

        p.zulu.mode = FakeRpcMode.DOWN
        p.alpha.mode = FakeRpcMode.DOWN
        assertEquals(6_990L, service.rpc.getSlot())
        val second = service.stats()
        assertEquals(4.0, second.provider("mike-paid").delay(), "10 slots behind, a number after its first data: ${second.body}")
        assertEquals(0.0, second.provider("zulu-free").delay(), second.body)
        assertEquals(1.2, second.provider("alpha-free").delay(), second.body)

        // The free providers stay marked down (probe interval 1 h), so the next call goes to mike-paid again.
        p.mike.slot = 7_005
        assertEquals(7_005L, service.rpc.getSlot())
        val third = service.stats()
        assertEquals(0.0, third.provider("mike-paid").delay(), "mike-paid now has the newest data: ${third.body}")
        assertEquals(2.0, third.provider("zulu-free").delay(), "zulu-free 5 slots behind: ${third.body}")
        assertEquals(3.2, third.provider("alpha-free").delay(), "alpha-free 8 slots behind: ${third.body}")
    }

    // ---------- SOLANADEXA-16 AC 4 ----------

    @Test
    fun `Q-034-10 SOLANADEXA-16 AC 4 - after a new start of the service all numbers are zero and delays null`() {
        val p = providers()
        val first = start(p)
        repeat(4) { first.rpc.getSlot() }
        p.zulu.mode = FakeRpcMode.DOWN
        p.alpha.mode = FakeRpcMode.DOWN
        first.rpc.getSlot()
        val used = first.stats()
        assertTrue(used.node.get("providers").all { it.long("requests") > 0 }, "every provider was used: ${used.body}")
        val firstStartedAt = Instant.parse(used.node.get("startedAt").asString())
        first.context.close()

        p.zulu.mode = FakeRpcMode.UP
        p.alpha.mode = FakeRpcMode.UP
        val second = start(p)
        val fresh = second.stats()
        assertEquals(listOf("zulu-free", "mike-paid", "alpha-free"), fresh.node.get("providers").map { it.get("name").asString() })
        fresh.node.get("providers").forEach { assertEmpty(it) }
        val secondStartedAt = Instant.parse(fresh.node.get("startedAt").asString())
        assertTrue(secondStartedAt.isAfter(firstStartedAt), "startedAt of the new start $secondStartedAt is after $firstStartedAt")
    }

    // ---------- SOLANADEXA-16 AC 6, technical: no URL ----------

    @Test
    fun `Q-034-11 SOLANADEXA-16 AC 6 - no credit field, at start and after use`() {
        val p = providers()
        val service = start(p)
        val atStart = service.stats()
        assertNoCreditField(atStart.node)
        assertFalse(atStart.body.contains("credit", ignoreCase = true), atStart.body)
        repeat(3) { service.rpc.getSlot() }
        p.zulu.mode = FakeRpcMode.DOWN
        p.alpha.mode = FakeRpcMode.DOWN
        service.rpc.getSlot()
        val used = service.stats()
        assertNoCreditField(used.node)
        assertFalse(used.body.contains("credit", ignoreCase = true), used.body)
    }

    @Test
    fun `Q-034-12 technical - no provider URL, host, port, or URL key appears in the body, at start and after every provider was used`() {
        val p = providers()
        val service = start(p)
        assertNoUrl(service.stats(), p)
        repeat(3) { service.rpc.getSlot() }
        p.zulu.mode = FakeRpcMode.DOWN
        p.alpha.mode = FakeRpcMode.HANG
        service.rpc.getSlot()
        service.rpc.getSlot()
        val used = service.stats()
        assertTrue(used.node.get("providers").all { it.long("requests") > 0 }, "every provider was used: ${used.body}")
        assertNoUrl(used, p)
    }

    // ---------- architecture.md 8.1 ----------

    @Test
    fun `Q-034-13 architecture 8_1 - another HTTP method on the path gives 405 METHOD_NOT_ALLOWED in the 8_1 form with Allow GET`() {
        val service = start(providers())
        for (method in listOf("POST", "DELETE")) {
            val answer = service.call(method = method)
            assertEquals(405, answer.status, "$method: ${answer.body}")
            assertEquals(
                json.readTree("""{"error":{"code":"METHOD_NOT_ALLOWED","message":"Method not allowed."}}"""),
                answer.node,
                "$method body",
            )
            assertTrue(answer.allow.contains("GET"), "$method Allow header: ${answer.allow}")
        }
        assertEquals(200, service.call().status, "GET still works")
    }
}
