package dexagg.app.qa090

// QA acceptance tests for SOLANADEXA-90: the saved-data network guard at start (architecture.md 13.6, 7.10, 3.2;
// SOLANADEXA-17 AC 2 and AC 4; PD-10). The guard has no HTTP API of its own, so QA starts the whole service as the
// owner does: through `startService`, the same function `main` runs after the context is ready (technical-standards.md
// section 10), against a throwaway PostgreSQL (Testcontainers) and a fake RPC server. One scenario starts the real
// boot jar with `java -jar`, as production does, to see the process stop from the outside.
//
// The tests use only the product's outside contracts: the start of the service, its log lines as the owner sees them,
// the REST API (not needed here), and the saved data in PostgreSQL. They never call the guard, the store, or any other
// inner part. No mainnet. Every test name starts with its scenario ID.

import dexagg.app.startService
import dexagg.solana.dex.keys.Pubkey
import dexagg.testsupport.fakerpc.FakeRpcServer
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

@Testcontainers
class Qa090SavedDataNetworkGuardTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18")

        private const val SPL_TOKEN = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"

        /** The values the saved data uses in every test; they are only text in the tables. */
        private val anchor = pubkey(11)
        private val tokenMint = pubkey(12)
        private val poolAddress = pubkey(13)
        private val vaultA = pubkey(14)
        private val vaultB = pubkey(15)

        /** The time of the saved data: far in the past, so it is never "now". */
        private val readAt: Instant = Instant.parse("2026-11-20T08:00:00Z")

        private const val FIRST_INDEXING_ENDED = "2026-11-03T10:00:00Z"

        private fun pubkey(seed: Int): Pubkey {
            val bytes = ByteArray(Pubkey.LENGTH)
            Random(seed.toLong()).nextBytes(bytes)
            return Pubkey.fromBytes(bytes)
        }

        @JvmStatic
        @BeforeAll
        fun createSchema() {
            // Flyway makes the real schema and tables of architecture.md 7.10, so the tests seed data the same way
            // the product reads it. The service runs the same migrations again on each start; they change nothing.
            Flyway
                .configure()
                .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
                .schemas("dexagg")
                .defaultSchema("dexagg")
                .locations("classpath:db/migration")
                .load()
                .migrate()
        }
    }

    private lateinit var server: FakeRpcServer

    @BeforeEach
    fun setUp() {
        connection().use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("TRUNCATE dexagg.pool, dexagg.token, dexagg.index_state")
            }
        }
        server = FakeRpcServer.start()
    }

    @AfterEach
    fun tearDown() {
        server.stop()
    }

    // ---- Q-090-1: SOLANADEXA-17 AC 2, 13.6 "no key, but saved data exists", mainnet start ----

    @Test
    fun `Q-090-1 SOLANADEXA-17 AC 2 no network key with step 1 data and a mainnet start is a normal restart`() {
        seedStepOneData()
        val poolsBefore = rows("pool").map { it[0] }
        val tokensBefore = rows("token").map { it[0] }

        withCapturedOutput { output ->
            val context = startService(args("mainnet"))
            try {
                await("the indexer takes the restart path") {
                    output.text().contains("The restart loaded")
                }
                assertFalse(
                    output.text().contains("The first indexing started"),
                    "no first indexing runs: ${tail(output.text())}",
                )
            } finally {
                context.close()
            }
        }

        assertEquals(poolsBefore, rows("pool").map { it[0] }, "the saved pools stay")
        assertEquals(tokensBefore, rows("token").map { it[0] }, "the saved tokens stay")
        assertEquals(FIRST_INDEXING_ENDED, stateValue("first_indexing_ended_at"), "no first indexing ran")
        assertEquals("mainnet", stateValue("network"), "the network key is written as mainnet")
    }

    // ---- Q-090-2: SOLANADEXA-17 AC 4, 13.6 "no key, but saved data exists", devnet start ----

    @Test
    fun `Q-090-2 SOLANADEXA-17 AC 4 no network key with step 1 data and a devnet start stops and changes no table`() {
        seedStepOneData()
        val before = snapshot()

        val message = startExpectingStop("devnet")

        assertPlainStopMessage(message, saved = "mainnet", chosen = "devnet")
        assertEquals(before, snapshot(), "every table is unchanged, including the missing network key")
    }

    // ---- Q-090-3: SOLANADEXA-17 AC 4, 13.6 "other value", mainnet saved data, devnet start ----

    @Test
    fun `Q-090-3 SOLANADEXA-17 AC 4 mainnet saved data and a devnet start stops with the plain message`() {
        seedStepOneData()
        seedState("network", "mainnet")
        val before = snapshot()

        val message = startExpectingStop("devnet")

        assertPlainStopMessage(message, saved = "mainnet", chosen = "devnet")
        assertEquals(before, snapshot(), "every table is unchanged")
    }

    // ---- Q-090-4: SOLANADEXA-17 AC 4, 13.6 "other value", the other direction ----

    @Test
    fun `Q-090-4 SOLANADEXA-17 AC 4 devnet saved data and a mainnet start stops with the plain message`() {
        seedStepOneData()
        seedState("network", "devnet")
        val before = snapshot()

        val message = startExpectingStop("mainnet")

        assertPlainStopMessage(message, saved = "devnet", chosen = "mainnet")
        assertEquals(before, snapshot(), "every table is unchanged")
    }

    // ---- Q-090-5: 13.6 "same value", the start goes on ----

    @Test
    fun `Q-090-5 architecture 13_6 the same value lets the start go on`() {
        seedStepOneData()
        seedState("network", "devnet")

        withCapturedOutput { output ->
            val context = startService(args("devnet"))
            try {
                await("the indexer takes the restart path") {
                    output.text().contains("The restart loaded")
                }
            } finally {
                context.close()
            }
        }

        assertEquals("devnet", stateValue("network"), "the key keeps its value")
    }

    // ---- Q-090-6 and Q-090-7: 13.6 "no key and no saved data" ----

    @Test
    fun `Q-090-6 architecture 13_6 no key and no saved data writes the chosen devnet network`() {
        val context = startService(args("devnet"))
        try {
            assertEquals("devnet", stateValue("network"), "the guard writes the chosen network")
        } finally {
            context.close()
        }
    }

    @Test
    fun `Q-090-7 architecture 13_6 no key and no saved data writes the chosen mainnet network`() {
        val context = startService(args("mainnet"))
        try {
            assertEquals("mainnet", stateValue("network"), "the guard writes the chosen network")
        } finally {
            context.close()
        }
    }

    // ---- Q-090-8 and Q-090-9: 7.10 isEmpty, only a token row or only a state key ----

    @Test
    fun `Q-090-8 architecture 7_10 and 13_6 a token row alone is saved data, so a devnet start stops`() {
        seedToken()
        val before = snapshot()

        val message = startExpectingStop("devnet")

        assertPlainStopMessage(message, saved = "mainnet", chosen = "devnet")
        assertEquals(before, snapshot(), "the token row stays and no network key is written")
    }

    @Test
    fun `Q-090-9 architecture 7_10 and 13_6 a state key alone is saved data, so a devnet start stops`() {
        seedState("last_discovery_at", Instant.now().toString())
        val before = snapshot()

        val message = startExpectingStop("devnet")

        assertPlainStopMessage(message, saved = "mainnet", chosen = "devnet")
        assertEquals(before, snapshot(), "the state key stays and no network key is written")
    }

    // ---- Q-090-10: SOLANADEXA-17 AC 4 from the outside, the whole service process ----

    @Test
    fun `Q-090-10 SOLANADEXA-17 AC 4 the whole service stops with code 1 and a plain message`() {
        seedStepOneData()
        seedState("network", "mainnet")
        val before = snapshot()
        val jar = serviceJar()

        val process =
            ProcessBuilder(listOf("java", "-Xmx512m", "-jar", jar.path) + args("devnet"))
                .redirectErrorStream(true)
                .start()
        val finished = process.waitFor(180, TimeUnit.SECONDS)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!finished) {
            process.destroyForcibly()
            fail("the service did not stop:\n${tail(output)}")
        }

        assertEquals(1, process.exitValue(), "the service stops with code 1:\n${tail(output)}")
        val at = output.indexOf("APPLICATION FAILED TO START")
        assertTrue(at >= 0, "the output holds the plain start failure message:\n${tail(output)}")
        assertPlainStopMessage(output.substring(at), saved = "mainnet", chosen = "devnet")
        assertEquals(before, snapshot(), "every table is unchanged after the stop")
    }

    // ---- Helpers ----

    /** The arguments of a start: a throwaway database, the chosen network, and one fake RPC provider. */
    private fun args(network: String): Array<String> =
        buildList {
            add("--server.port=0")
            add("--spring.datasource.url=${postgres.jdbcUrl}")
            add("--spring.datasource.username=${postgres.username}")
            add("--spring.datasource.password=${postgres.password}")
            add("--dexagg.network=$network")
            add("--dexagg.rpc.providers[0].name=qa-fake")
            add("--dexagg.rpc.providers[0].kind=FREE")
            add("--dexagg.rpc.providers[0].url=${server.url}")
            add("--dexagg.rpc.providers[0].ws-url=${server.wsUrl}")
            add("--dexagg.pricing.usd-anchor-mints[0]=${anchor.toBase58()}")
            add("--dexagg.indexing.freshness-limit=60s")
            add("--dexagg.indexing.full-read-time=1m")
            add("--dexagg.indexing.publish-interval=100ms")
            add("--dexagg.indexing.discovery-interval=6h")
            add("--dexagg.rpc.probe-interval=200ms")
            add("--dexagg.rpc.stream-silence-limit=2s")
        }.toTypedArray()

    /** Starts the service with [network] and expects it to stop; returns the owner-visible stop message. */
    private fun startExpectingStop(network: String): String =
        withCapturedOutput { output ->
            val failure =
                try {
                    startService(args(network)).close()
                    null
                } catch (e: Exception) {
                    e
                }
            assertNotNull(failure, "the start must stop when the saved data belongs to the other network")
            val text = output.text()
            assertFalse(
                text.contains("The restart loaded") || text.contains("The first indexing started"),
                "the indexer never starts: ${tail(text)}",
            )
            val at = text.indexOf("APPLICATION FAILED TO START")
            assertTrue(at >= 0, "one plain stop message after $failure: ${tail(text)}")
            text.substring(at)
        }

    /** A place for the console output written while the block runs; the product logs there, as it does for the owner. */
    private class CapturedOutput {
        private val builder = StringBuilder()

        @Synchronized
        fun append(text: String) {
            builder.append(text)
        }

        @Synchronized
        fun text(): String = builder.toString()
    }

    /**
     * Sends `System.out` and `System.err` to a buffer for the block, then puts the real streams back. The service
     * writes its log lines there, including the plain start failure of architecture.md 3.2.
     */
    private fun <T> withCapturedOutput(block: (CapturedOutput) -> T): T {
        val originalOut = System.out
        val originalErr = System.err
        val captured = CapturedOutput()
        val stream =
            object : java.io.OutputStream() {
                override fun write(b: Int) = captured.append(b.toChar().toString())

                override fun write(b: ByteArray, off: Int, len: Int) = captured.append(String(b, off, len))
            }
        val print = java.io.PrintStream(stream, true)
        System.setOut(print)
        System.setErr(print)
        try {
            return block(captured)
        } finally {
            print.flush()
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
    }

    /** Checks the plain stop message of architecture.md 3.2 and 13.6. */
    private fun assertPlainStopMessage(message: String, saved: String, chosen: String) {
        val text = message.replace("\r\n", "\n")
        assertTrue(text.contains("The saved data belongs to $saved"), "the message names the saved network $saved: $text")
        assertTrue(text.contains("dexagg.network is $chosen"), "the message names the chosen network $chosen: $text")
        assertTrue(
            text.contains("Each network needs its own database"),
            "the message says each network needs its own database: $text",
        )
        assertTrue(text.contains("dexagg.network"), "the message names dexagg.network: $text")
        assertTrue(text.contains("spring.datasource.url"), "the message names spring.datasource.url: $text")
        assertFalse(text.contains(postgres.jdbcUrl), "no database address: $text")
        assertFalse(text.contains("jdbc:"), "no database address: $text")
        assertFalse(text.contains(postgres.password), "no database password: $text")
        if (postgres.username.length >= 4) assertFalse(text.contains(postgres.username), "no database user: $text")
        assertFalse(
            Regex("""^\s+at [\w.$]+\(.*\)$""", RegexOption.MULTILINE).containsMatchIn(text),
            "no stack trace: $text",
        )
        assertFalse(
            Regex("""\b(?:dexagg|java|kotlin|org\.springframework|org\.postgresql)\.[\w.$]*Exception""")
                .containsMatchIn(text),
            "no exception class name: $text",
        )
    }

    private fun await(what: String, timeoutSeconds: Long = 30, condition: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!condition()) {
            check(System.nanoTime() < limit) { "Waited too long for: $what" }
            Thread.sleep(20)
        }
    }

    private fun connection(): Connection =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    /** The whole saved data, as sorted text rows, to compare every table before and after a start. */
    private fun snapshot(): Map<String, List<List<String>>> =
        mapOf(
            "pool" to rows("pool"),
            "token" to rows("token"),
            "index_state" to rows("index_state"),
        )

    private fun rows(table: String): List<List<String>> =
        connection().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM dexagg.$table").use { result ->
                    val columns = result.metaData.columnCount
                    val rows = mutableListOf<List<String>>()
                    while (result.next()) {
                        rows += (1..columns).map { result.getString(it) ?: "NULL" }
                    }
                    rows.sortedBy { it.joinToString("|") }
                }
            }
        }

    private fun stateValue(key: String): String? =
        connection().use { connection ->
            connection.prepareStatement("SELECT value FROM dexagg.index_state WHERE key = ?").use { statement ->
                statement.setString(1, key)
                statement.executeQuery().use { result -> if (result.next()) result.getString(1) else null }
            }
        }

    private fun seedStepOneData() {
        seedPool()
        seedToken()
        seedState("first_indexing_ended_at", FIRST_INDEXING_ENDED)
        seedState("last_discovery_at", Instant.now().toString())
    }

    private fun seedPool() {
        connection().use { connection ->
            connection
                .prepareStatement(
                    "INSERT INTO dexagg.pool (address, dex, mint_a, mint_b, vault_a, vault_b, amount_a, amount_b, " +
                        "amounts_read_at, spot_price_num, spot_price_den, indexed) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                ).use { statement ->
                    statement.setString(1, poolAddress.toBase58())
                    statement.setString(2, "Orca")
                    statement.setString(3, anchor.toBase58())
                    statement.setString(4, tokenMint.toBase58())
                    statement.setString(5, vaultA.toBase58())
                    statement.setString(6, vaultB.toBase58())
                    statement.setBigDecimal(7, BigDecimal("20000000000"))
                    statement.setBigDecimal(8, BigDecimal("20000000000"))
                    statement.setTimestamp(9, Timestamp.from(readAt))
                    statement.setBigDecimal(10, BigDecimal.ONE)
                    statement.setBigDecimal(11, BigDecimal.ONE)
                    statement.setBoolean(12, true)
                    statement.executeUpdate()
                }
        }
    }

    private fun seedToken() {
        connection().use { connection ->
            connection
                .prepareStatement(
                    "INSERT INTO dexagg.token (mint, token_program, decimals, symbol, read_at) VALUES (?,?,?,?,?)",
                ).use { statement ->
                    statement.setString(1, tokenMint.toBase58())
                    statement.setString(2, SPL_TOKEN)
                    statement.setInt(3, 9)
                    statement.setString(4, "TKN")
                    statement.setTimestamp(5, Timestamp.from(readAt))
                    statement.executeUpdate()
                }
        }
    }

    private fun seedState(key: String, value: String) {
        connection().use { connection ->
            connection
                .prepareStatement("INSERT INTO dexagg.index_state (key, value) VALUES (?,?)")
                .use { statement ->
                    statement.setString(1, key)
                    statement.setString(2, value)
                    statement.executeUpdate()
                }
        }
    }

    /** The service jar of the commit under test; the spec builds it with `:app:bootJar` before the tests. */
    private fun serviceJar(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (dir.parentFile != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        val libs = File(dir, "app/build/libs")
        val jar = libs.listFiles()?.firstOrNull { it.name.endsWith(".jar") && !it.name.endsWith("-plain.jar") }
        assertNotNull(jar, "the service jar is missing; the spec builds it with :app:bootJar. Looked in $libs")
        return jar
    }

    private fun tail(output: String, lines: Int = 60): String = output.split("\n").takeLast(lines).joinToString("\n")
}
