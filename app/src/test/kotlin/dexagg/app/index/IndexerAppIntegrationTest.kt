package dexagg.app.index

import dexagg.app.DexAggApplication
import dexagg.solana.dex.keys.Pubkey
import dexagg.solana.dex.pool.BuildContext
import dexagg.solana.dex.pool.BuildResult
import dexagg.solana.dex.pool.DexAdapter
import dexagg.solana.dex.pool.PoolStatic
import dexagg.solana.dex.pool.SolanaAccount
import dexagg.solana.dex.token.MetaplexMetadata
import dexagg.solana.indexer.Indexer
import dexagg.solana.indexer.indexed.FakeDexAdapter
import dexagg.solana.indexer.read.CLOCK_SYSVAR_ADDRESS
import dexagg.testsupport.fakerpc.FakeAccount
import dexagg.testsupport.fakerpc.FakeRpcMode
import dexagg.testsupport.fakerpc.FakeRpcServer
import dexagg.testsupport.fakerpc.StreamMode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The adapter the test gives the application. Set it before a context starts. */
private var adapterForContext: DexAdapter = FakeDexAdapter()

/** Gives the application the fake adapter set of the test (SOLANADEXA-71, "a fake adapter set"). */
@TestConfiguration(proxyBeanMethods = false)
class TestAdapterConfiguration {
    @Bean
    @Primary
    fun testAdapterRegistry(): AdapterRegistry = AdapterRegistry(listOf(adapterForContext))
}

/** A fake adapter whose `buildPool` waits for the test, so an indexing can be held open. */
private class BlockingAdapter(
    private val delegate: DexAdapter,
) : DexAdapter by delegate {
    val buildStarted = CountDownLatch(1)
    private val release = CountDownLatch(1)

    override fun buildPool(
        static: PoolStatic,
        poolAccount: SolanaAccount,
        accounts: Map<Pubkey, SolanaAccount?>,
        context: BuildContext,
    ): BuildResult {
        buildStarted.countDown()
        release.await(30, TimeUnit.SECONDS)
        return delegate.buildPool(static, poolAccount, accounts, context)
    }

    fun releaseBuilds() {
        release.countDown()
    }
}

/**
 * SOLANADEXA-71: the running service (architecture.md 7.8) with the whole Spring application, a throwaway PostgreSQL,
 * fake RPC providers, and a fake adapter set. The checks go through the REST API (`/api/v1/tokens`, `/api/v1/quote`,
 * `/api/v1/rpc-providers/stats`). No mainnet.
 */
class IndexerAppIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18")

        @JvmStatic
        @BeforeAll
        fun startDatabase() {
            postgres.start()
        }

        private val mapper = JsonMapper.builder().build()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private const val SPL_TOKEN = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
        private const val METAPLEX = "metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s"
    }

    private lateinit var server: FakeRpcServer
    private lateinit var fakeAdapter: FakeDexAdapter
    private var app: ConfigurableApplicationContext? = null
    private var port = 0
    private var next = 1L

    @BeforeEach
    fun setUp() {
        fakeAdapter = FakeDexAdapter()
        adapterForContext = fakeAdapter
        server = FakeRpcServer.start()
        server.slot = 1_000
        putClock()
        clearDatabase()
    }

    @AfterEach
    fun tearDown() {
        app?.close()
        app = null
        server.stop()
    }

    // ---- Product acceptance criteria, through the REST API ----

    @Test
    fun `SOLANADEXA-11 AC 11 and PD-10 the service finds no token until the first indexing ends, then finds and quotes the indexed pool`() {
        val anchor = mint(6, "ANC")
        val token = mint(9, "TKN")
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 5_000_000)
        val blocking = BlockingAdapter(fakeAdapter)
        adapterForContext = blocking

        start(anchor, provider("free-1", "FREE", server))
        // The first indexing is held at the catch-up build: the snapshot is still empty (PD-10).
        assertTrue(blocking.buildStarted.await(20, TimeUnit.SECONDS), "the catch-up build started")
        assertTrue(tokens("ANC").isEmpty(), "no token is found until the first indexing ends")
        assertEquals("TOKEN_NOT_FOUND", quoteError(anchor, token), "no quote until the first indexing ends")

        blocking.releaseBuilds()
        await("the indexed token is found") { tokens("ANC").size == 1 }
        val quoted = quote(anchor, token)
        assertEquals(200, quoted.status, "the quote works: ${quoted.body}")
        assertEquals("5000000", mapper.readTree(quoted.body).get("outAmount").stringValue())
    }

    @Test
    fun `SOLANADEXA-16 AC 1 to 3 the statistics count the indexer's own calls and show the data delay`() {
        val anchor = mint(6, "ANC")
        val token = mint(9, "TKN")
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 5_000_000)

        start(anchor, provider("free-1", "FREE", server))
        await("the token is found") { tokens("ANC").size == 1 }
        val stats = mapper.readTree(get("/api/v1/rpc-providers/stats").body)
        val free = stats.get("providers").values().single()
        assertTrue(free.get("requests").longValue() > 0, "the indexer's calls are counted: $stats")
        val delay = free.get("dataDelaySeconds")
        assertTrue(!delay.isNull, "the provider gave its first slot")
        assertEquals(0.0, delay.doubleValue(), "the only provider has the newest data")
    }

    @Test
    fun `SOLANADEXA-10 AC 3 one free provider is down and quotes keep working with fresh data`() {
        val down = FakeRpcServer.start()
        try {
            // The free provider is down on HTTP and on its stream (the criterion says "HTTP and stream").
            down.mode = FakeRpcMode.DOWN
            down.streamMode = StreamMode.CLOSED
            down.slot = 1_000
            val anchor = mint(6, "ANC")
            val token = mint(9, "TKN")
            val pool = newPool(anchor, token)
            putVaultAmount(pool.vaultA, 20_000_000_000L)
            putVaultAmount(pool.vaultB, 0)
            putPoolAccount(pool, marker = 5_000_000)
            // The stream of the free provider that works keeps the pool fresh after its read time is older than the
            // freshness limit.
            server.setSlotTicks(50)

            start(
                anchor,
                provider("free-a", "FREE", down),
                provider("free-b", "FREE", server),
                freshnessLimit = "1s",
                publishInterval = "100ms",
                streamSilenceLimit = "1s",
            )
            await("the token is found") { tokens("ANC").size == 1 }
            await("the first quote works") { quote(anchor, token).status == 200 }
            keepQuoting(anchor, token, Duration.ofSeconds(3))

            val stats = mapper.readTree(get("/api/v1/rpc-providers/stats").body)
            val byName = stats.get("providers").values().associateBy { it.get("name").stringValue() }
            assertTrue(byName.getValue("free-a").get("errors").longValue() > 0, "the down provider has errors")
            assertTrue(byName.getValue("free-b").get("requests").longValue() > 0)
        } finally {
            down.stop()
        }
    }

    @Test
    fun `SOLANADEXA-10 AC 4 all free providers are down and quotes work through the paid one`() {
        val freeA = FakeRpcServer.start()
        val freeB = FakeRpcServer.start()
        try {
            for (free in listOf(freeA, freeB)) {
                free.mode = FakeRpcMode.DOWN
                free.streamMode = StreamMode.CLOSED
                free.slot = 1_000
            }
            val anchor = mint(6, "ANC")
            val token = mint(9, "TKN")
            val pool = newPool(anchor, token)
            putVaultAmount(pool.vaultA, 20_000_000_000L)
            putVaultAmount(pool.vaultB, 0)
            putPoolAccount(pool, marker = 5_000_000)
            // The paid provider's stream keeps the pool fresh (ADR-010, 4.7 rule 3).
            server.setSlotTicks(50)

            start(
                anchor,
                provider("free-a", "FREE", freeA),
                provider("free-b", "FREE", freeB),
                provider("paid", "PAID", server),
                freshnessLimit = "1s",
                publishInterval = "100ms",
                streamSilenceLimit = "1s",
            )
            await("the token is found") { tokens("ANC").size == 1 }
            await("the first quote works") { quote(anchor, token).status == 200 }
            keepQuoting(anchor, token, Duration.ofSeconds(3))
            val stats = mapper.readTree(get("/api/v1/rpc-providers/stats").body)
            val paid = stats.get("providers").values().first { it.get("name").stringValue() == "paid" }
            assertTrue(paid.get("requests").longValue() > 0)
        } finally {
            freeA.stop()
            freeB.stop()
        }
    }

    @Test
    fun `SOLANADEXA-12 AC 8 and SOLANADEXA-10 AC 6 a restart finds the tokens at once and quotes work after the catch-up`() {
        val anchor = mint(6, "ANC")
        val token = mint(9, "TKN")
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 5_000_000)

        val first = start(anchor, provider("free-1", "FREE", server))
        await("the first indexing ended") { tokens("ANC").size == 1 }
        assertEquals(200, quote(anchor, token).status)
        first.close()
        app = null

        // Restart with every provider down: the saved pools are published at once, and their data is old.
        server.mode = FakeRpcMode.DOWN
        start(anchor, provider("free-1", "FREE", server))
        await("the saved token is found at once") { tokens("ANC").size == 1 }
        assertEquals("DATA_TOO_OLD", quoteError(anchor, token), "the saved data is old until the catch-up")

        // One provider works again: the catch-up makes the pools fresh, with no restart.
        server.mode = FakeRpcMode.UP
        await("the quote works again") { quote(anchor, token).status == 200 }
    }

    @Test
    fun `SOLANADEXA-11 AC 3 a restart applies a new liquidity limit from the settings`() {
        val anchor = mint(6, "ANC")
        val token = mint(9, "TKN")
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 5_000_000)

        val first = start(anchor, provider("free-1", "FREE", server))
        await("the first indexing ended") { tokens("ANC").size == 1 }
        first.close()
        app = null

        // The new limit is above the pool's 20,000 USD, so the restart leaves it out of the indexed set.
        start(anchor, provider("free-1", "FREE", server), extra = "--dexagg.indexing.liquidity-limit-usd=1000000")
        await("the pool leaves the snapshot") { tokens("ANC").isEmpty() }
    }

    @Test
    fun `SOLANADEXA-11 AC 3 a restart applies a new freshness limit`() {
        val anchor = mint(6, "ANC")
        val token = mint(9, "TKN")
        val pool = newPool(anchor, token)
        putVaultAmount(pool.vaultA, 20_000_000_000L)
        putVaultAmount(pool.vaultB, 0)
        putPoolAccount(pool, marker = 5_000_000)

        val first = start(anchor, provider("free-1", "FREE", server))
        await("the first indexing ended") { tokens("ANC").size == 1 }
        assertEquals(200, quote(anchor, token).status)
        first.close()
        app = null

        // The new limit is 1 s where the first start used 60 s. No slot message arrives (no slot ticks), so the data of
        // the pool gets older than the new limit after its catch-up.
        start(anchor, provider("free-1", "FREE", server), freshnessLimit = "1s")
        await("the saved token is found at once") { tokens("ANC").size == 1 }
        await("the catch-up builds the pool") { quote(anchor, token).status == 200 }
        await("the quote follows the new freshness limit") { quoteError(anchor, token) == "DATA_TOO_OLD" }
    }

    // ---- Helpers ----

    private class Provider(
        val name: String,
        val kind: String,
        val server: FakeRpcServer,
    )

    private fun provider(
        name: String,
        kind: String,
        server: FakeRpcServer,
    ) = Provider(name, kind, server)

    /** Starts the application, then the indexer (as `main` does), and returns the context. */
    private fun start(
        anchor: Pubkey,
        vararg providers: Provider,
        freshnessLimit: String = "60s",
        publishInterval: String = "1s",
        streamSilenceLimit: String = "2s",
        extra: String? = null,
    ): ConfigurableApplicationContext {
        val args =
            buildList {
                add("--server.port=0")
                add("--spring.datasource.url=${postgres.jdbcUrl}")
                add("--spring.datasource.username=${postgres.username}")
                add("--spring.datasource.password=${postgres.password}")
                add("--dexagg.indexing.freshness-limit=$freshnessLimit")
                add("--dexagg.indexing.publish-interval=$publishInterval")
                add("--dexagg.rpc.stream-silence-limit=$streamSilenceLimit")
                add("--dexagg.indexing.discovery-interval=6h")
                add("--dexagg.rpc.probe-interval=200ms")
                add("--dexagg.pricing.usd-anchor-mints[0]=${anchor.toBase58()}")
                providers.forEachIndexed { index, provider ->
                    add("--dexagg.rpc.providers[$index].name=${provider.name}")
                    add("--dexagg.rpc.providers[$index].kind=${provider.kind}")
                    add("--dexagg.rpc.providers[$index].url=${provider.server.url}")
                    add("--dexagg.rpc.providers[$index].ws-url=${provider.server.wsUrl}")
                }
                extra?.let { add(it) }
            }.toTypedArray()
        val context =
            SpringApplicationBuilder(DexAggApplication::class.java)
                .sources(TestAdapterConfiguration::class.java)
                .run(*args)
        context.getBean(Indexer::class.java).start()
        app = context
        port = context.environment.getProperty("local.server.port")!!.toInt()
        return context
    }

    private fun tokens(query: String): List<JsonNode> {
        val response = get("/api/v1/tokens?query=$query")
        if (response.status != 200) return emptyList()
        return mapper
            .readTree(response.body)
            .get("tokens")
            .values()
            .toList()
    }

    private class Response(
        val status: Int,
        val body: String,
    )

    private fun get(path: String): Response {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Response(response.statusCode(), response.body())
    }

    private fun quote(
        input: Pubkey,
        output: Pubkey,
    ): Response = get("/api/v1/quote?inputMint=${input.toBase58()}&outputMint=${output.toBase58()}&amount=1000000")

    private fun quoteError(
        input: Pubkey,
        output: Pubkey,
    ): String? {
        val response = quote(input, output)
        if (response.status == 200) return null
        return mapper
            .readTree(response.body)
            .get("error")
            .get("code")
            .stringValue()
    }

    /**
     * Quotes every 50 ms for [time], and requires every quote to work: the data stays fresh for longer than the
     * freshness limit of the test.
     */
    private fun keepQuoting(
        input: Pubkey,
        output: Pubkey,
        time: Duration,
    ) {
        val until = System.nanoTime() + time.toNanos()
        while (System.nanoTime() < until) {
            val response = quote(input, output)
            assertEquals(200, response.status, "quotes keep working with fresh data: ${response.body}")
            Thread.sleep(50)
        }
    }

    private class Fixture(
        val address: Pubkey,
        val mintA: Pubkey,
        val mintB: Pubkey,
        val vaultA: Pubkey,
        val vaultB: Pubkey,
    ) {
        val live: List<Pubkey> get() = listOf(vaultA, vaultB)
    }

    private fun newPool(
        mintA: Pubkey,
        mintB: Pubkey,
    ): Fixture {
        val vaultA = key()
        val vaultB = key()
        return Fixture(key(), mintA, mintB, vaultA, vaultB)
    }

    private fun putPoolAccount(
        pool: Fixture,
        marker: Long,
    ) {
        server.putAccount(
            FakeAccount(
                pool.address.toBase58(),
                fakeAdapter.programId.toBase58(),
                1,
                false,
                FakeDexAdapter.poolAccountData(pool.mintA, pool.mintB, pool.vaultA, pool.vaultB, marker, pool.live),
            ),
        )
    }

    private fun putVaultAmount(
        vault: Pubkey,
        amount: Long,
    ) {
        val data = ByteArray(72)
        putU64(data, 64, amount)
        server.putAccount(FakeAccount(vault.toBase58(), fakeAdapter.programId.toBase58(), 1, false, data))
    }

    private fun putClock() {
        val data = ByteArray(40)
        putU64(data, 0, server.slot)
        putU64(data, 16, 7)
        putU64(data, 32, 1_700_000_000L)
        server.putAccount(FakeAccount(CLOCK_SYSVAR_ADDRESS, CLOCK_SYSVAR_ADDRESS, 1, false, data))
    }

    private fun mint(
        decimals: Int,
        symbol: String,
    ): Pubkey {
        val mint = key()
        val data = ByteArray(82)
        data[44] = decimals.toByte()
        data[45] = 1
        server.putAccount(FakeAccount(mint.toBase58(), SPL_TOKEN, 1, false, data))
        val metadata = MetaplexMetadata.metadataAddress(mint)
        server.putAccount(FakeAccount(metadata.toBase58(), METAPLEX, 1, false, metadataData(mint, symbol)))
        return mint
    }

    private fun metadataData(
        mint: Pubkey,
        symbol: String,
    ): ByteArray {
        val name = "Name".toByteArray(Charsets.UTF_8)
        val symbolBytes = symbol.toByteArray(Charsets.UTF_8)
        val data = ByteArray(1 + 32 + 32 + 4 + name.size + 4 + symbolBytes.size)
        data[0] = 4
        mint.toBytes().copyInto(data, 1 + 32)
        var at = 1 + 32 + 32
        putU32(data, at, name.size)
        at += 4
        name.copyInto(data, at)
        at += name.size
        putU32(data, at, symbolBytes.size)
        at += 4
        symbolBytes.copyInto(data, at)
        return data
    }

    private fun putU64(
        data: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun putU32(
        data: ByteArray,
        offset: Int,
        value: Int,
    ) {
        for (i in 0 until 4) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    private fun key(): Pubkey {
        val bytes = ByteArray(Pubkey.LENGTH)
        Random(next++).nextBytes(bytes)
        return Pubkey.fromBytes(bytes)
    }

    private fun clearDatabase() {
        try {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DELETE FROM dexagg.pool")
                    statement.execute("DELETE FROM dexagg.token")
                    statement.execute("DELETE FROM dexagg.index_state")
                }
            }
        } catch (e: java.sql.SQLException) {
            // Before the first Flyway run the schema does not exist yet; there is nothing to clear then.
        }
    }

    private fun await(
        what: String,
        timeoutSeconds: Long = 30,
        condition: () -> Boolean,
    ) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(20)
        }
    }
}
